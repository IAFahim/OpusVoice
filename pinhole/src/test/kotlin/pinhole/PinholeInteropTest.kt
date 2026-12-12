package pinhole

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import java.io.File
import java.net.URI
import java.net.InetSocketAddress
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * End-to-end interop against a real Pinhole.Net node. Skipped unless the
 * `pinhole.ticket` system property (from the PINHOLE_TICKET env var or
 * -PpinholeTicket=…) points at a live echo peer:
 *
 *   dotnet run --project interop/EchoPeer -p:PinholeRoot=../Pinhole.Net   # prints TICKET=…
 *   PINHOLE_TICKET=<ticket> ./gradlew :pinhole:test --tests '*Interop*'
 */
class PinholeInteropTest {

    @TestFactory
    fun discoveryAndRelayConnectionMatrix(): List<DynamicTest> {
        val path = System.getProperty("pinhole.interop.cases").orEmpty()
        if (path.isEmpty()) return emptyList()
        return File(path).readLines().filter { it.isNotBlank() }.map { line ->
            val parts = line.split('|')
            require(parts.size in 5..6)
            DynamicTest.dynamicTest(parts[0]) {
                val gateway = parts.getOrNull(5)?.takeIf { it.isNotBlank() }?.let { value ->
                    InetSocketAddress(value.substringBeforeLast(':'), value.substringAfterLast(':').toInt())
                }
                val ticket = if (parts[0] == "pinhole-lan-ipv6-ticket") {
                    // Turn the independently generated .NET peer's LAN metadata into
                    // the same v2 ticket Android NSD selection uses, then dial it.
                    val peer = ConnectionString.parse(parts[1])
                    val name = peer.peerId.toString(16).padStart(16, '0')
                    val attributes = mapOf("id" to name.toByteArray(), "hint" to peer.natHint.wire.toString().toByteArray(),
                        "key" to peer.staticKey!!.joinToString("") { "%02x".format(it) }.toByteArray())
                    assertNotNull(LanReceiver.fromService(name, LanReceiver.SERVICE_TYPE,
                        peer.candidates.single().address.port, peer.candidates.map { it.address.address }, attributes)).ticket
                } else parts[1]
                val dialer = PinholeDialer(ticket, connectTimeoutMs = 20_000, discoveryUrl = URI(parts[2]),
                    relayOnly = parts[3] == "relay", stunServers = emptyList(),
                    portMapping = if (gateway == null) PortMappingOptions(enabled = false) else PortMappingOptions(gateways = { listOf(gateway) }))
                dialer.debug = parts[3] == "upgrade"
                try {
                    if (parts[4] == "reject") {
                        val error = assertFailsWith<IllegalArgumentException> { dialer.connect() }
                        assertTrue(error.message.orEmpty().contains("signature"), "expected signature rejection: " + error.message)
                        assertTrue(!dialer.isConnected)
                    } else if (parts[0] == "pinhole-slow-relay-confirmation") {
                        confirmsMediaAfterSlowRelayReplies(dialer)
                    } else {
                        roundTrip(dialer)
                        if (gateway != null) {
                            val confirmed = CountDownLatch(1)
                            dialer.onReceived = { if (it.contentEquals("mapping-confirmed".toByteArray())) confirmed.countDown() }
                            val deadline = System.nanoTime() + 5_000_000_000L
                            while (confirmed.count > 0 && System.nanoTime() < deadline) {
                                dialer.send("mapping-status".toByteArray()); confirmed.await(100, TimeUnit.MILLISECONDS)
                            }
                            assertEquals(0L, confirmed.count, "the peer did not receive the mapped audio-socket candidate")
                            assertNotNull(dialer.portMappedEndpoint)
                        }
                        if (parts[3] == "upgrade") {
                            val deadline = System.nanoTime() + 5_000_000_000L
                            while (dialer.connectedPath !is IrohPath.Direct && System.nanoTime() < deadline) Thread.sleep(20)
                        }
                        assertEquals(parts[3] == "relay", dialer.connectedPath is IrohPath.Relay, "unexpected connection path")
                    }
                } finally { dialer.close() }
            }
        }
    }

    @Test
    fun dialsDotNetEchoPeerAndRoundTripsDatagrams() {
        val ticket = System.getProperty("pinhole.ticket")?.trim().orEmpty()
        assumeTrue(ticket.isNotEmpty(), "PINHOLE_TICKET not set; interop test skipped")

        val dialer = PinholeDialer(ticket, connectTimeoutMs = 20_000, portMapping = PortMappingOptions(enabled = false))
        ConnectionString.parse(ticket).candidates.forEach {
            println("interop: candidate ${it.kind} ${it.address}")
        }
        try { roundTrip(dialer) } finally { dialer.close() }
    }

    private fun confirmsMediaAfterSlowRelayReplies(dialer: PinholeDialer) {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val confirmed = CountDownLatch(2)
        val sends = ConcurrentLinkedQueue<Triple<IrohPath, Int, Int>>()
        dialer.connect()
        val path = dialer.connectedPath
        assertTrue(path is IrohPath.Relay)
        dialer.onReceived = {
            entered.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }
        try {
            dialer.send(ByteArray(16))
            assertTrue(entered.await(5, TimeUnit.SECONDS), "relay did not echo the primer")
            dialer.onDataSent = { route, bytes, packets ->
                sends.add(Triple(route, bytes, packets))
                confirmed.countDown()
            }
            dialer.send(ByteArray(60))
            Thread.sleep(350)
            dialer.send(ByteArray(120))
            assertTrue(!confirmed.await(1_200, TimeUnit.MILLISECONDS), "media confirmed before processing PONGs")
        } finally {
            resume.countDown()
        }
        assertTrue(confirmed.await(5, TimeUnit.SECONDS), "both slow relay probes must confirm media")
        assertEquals(listOf(Triple(path, 60, 1), Triple(path, 120, 1)), sends.sortedBy { it.second })
    }

    private fun roundTrip(dialer: PinholeDialer) {
        val echoes = ConcurrentLinkedQueue<ByteArray>()
        val echoed = CountDownLatch(12)
        val connected = CountDownLatch(1)
        val sent = CountDownLatch(1)
        val confirmations = ConcurrentLinkedQueue<Triple<IrohPath, Int, Int>>()
        run {
            dialer.onConnected = { connected.countDown() }
            dialer.onReceived = { datagram ->
                echoes.add(datagram)
                echoed.countDown()
            }
            dialer.onDataSent = { path, bytes, packets ->
                confirmations.add(Triple(path, bytes, packets))
                sent.countDown()
            }

            val address = dialer.connect()
            assertTrue(connected.await(5, TimeUnit.SECONDS), "onConnected never fired")
            assertTrue(address.port > 0, "answered path has no port")
            assertTrue(confirmations.isEmpty(), "handshake reported media sends")

            assertFailsWith<IllegalArgumentException> { dialer.send(ByteArray(0)) }
            assertFailsWith<IllegalArgumentException> { dialer.send(ByteArray(1201)) }
            val payloads = listOf(60, 1, 1100, 2, 467, 120, 900, 60, 1024, 10, 333, 777).mapIndexed { index, size ->
                ByteArray(size) { i -> (index * 31 + i).toByte() }
            }
            payloads.forEach { payload ->
                dialer.send(payload)
                Thread.sleep(15)
            }

            assertTrue(echoed.await(15, TimeUnit.SECONDS), "expected 12 echoes, got ${echoes.size}")
            assertTrue(sent.await(5, TimeUnit.SECONDS), "outbound media was never confirmed")
            assertTrue(confirmations.all { (_, bytes, packets) -> bytes > 0 && packets > 0 })
            if (dialer.connectedPath is IrohPath.Relay) {
                assertTrue(confirmations.all { (path) -> path is IrohPath.Relay }, "wrong path for a confirmed relay send")
            }
            val received = echoes.toList()
            assertEquals(payloads.size, received.size)
            payloads.zip(received).forEach { (sent, back) ->
                assertEquals(sent.size, back.size)
                sent.forEachIndexed { i, b -> assertEquals(b, back[i]) }
            }
        }
    }
}
