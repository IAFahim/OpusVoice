package com.example.webrtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

enum class TransportState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class NetworkTelemetry(
    val bytesSent: Long = 0,
    val bytesReceived: Long = 0,
    val packetsSent: Long = 0,
    val packetsReceived: Long = 0,
    val sendBitrateKbps: Double = 0.0,
    val receiveBitrateKbps: Double = 0.0,
    val targetAddress: String = ""
)

internal class UdpTransport(
    targetHost: String,
    targetPort: Int,
    requestedPort: Int,
    private val activity: RtpSendActivity,
    onPacketReceived: (RtpPacket) -> Unit,
    onFailure: (String) -> Unit
) : Closeable {
    private val socket = try {
        DatagramSocket(requestedPort)
    } catch (_: BindException) {
        DatagramSocket()
    }
    val localPort: Int get() = socket.localPort
    private val scope = CoroutineScope(Dispatchers.IO)
    private val sendChannel = Channel<RtpPacket>(Channel.BUFFERED)

    init {
        try {
            socket.receiveBufferSize = 64 * 1024
            socket.sendBufferSize = 64 * 1024
        } catch (e: Exception) {
            close()
            throw e
        }
        scope.launch {
            val target = try {
                InetSocketAddress(InetAddress.getByName(targetHost.trim()), targetPort)
            } catch (e: Exception) {
                if (isActive) onFailure("UDP target: ${e.message ?: "address resolution failed"}")
                return@launch
            }
            val path = "${target.address.hostAddress}:$targetPort"
            for (packet in sendChannel) {
                try {
                    val bytes = packet.toByteArray()
                    socket.send(DatagramPacket(bytes, bytes.size, target))
                    activity.sent(path, bytes.size)
                } catch (e: Exception) {
                    if (isActive) activity.failed("UDP send: ${e.message ?: "send failed"}")
                }
            }
        }
        scope.launch {
            val buffer = ByteArray(2_048)
            val datagram = DatagramPacket(buffer, buffer.size)
            try {
                while (isActive) {
                    datagram.length = buffer.size
                    socket.receive(datagram)
                    val packet = RtpPacket.parse(datagram.data, datagram.offset, datagram.length) ?: continue
                    activity.received(datagram.length)
                    onPacketReceived(packet)
                }
            } catch (e: Exception) {
                if (isActive) onFailure("UDP receive: ${e.message ?: "receive failed"}")
            }
        }
    }

    fun sendPacket(packet: RtpPacket) {
        val result = sendChannel.trySend(packet)
        if (result.isFailure && !result.isClosed) activity.failed("UDP send queue is full")
    }

    override fun close() {
        scope.cancel()
        sendChannel.cancel()
        socket.close()
    }
}
