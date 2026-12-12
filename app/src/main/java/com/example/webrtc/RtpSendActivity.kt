package com.example.webrtc

internal class RtpSendActivity(private val nowMs: () -> Long) {
    data class Snapshot(val telemetry: NetworkTelemetry, val error: String?)

    private var bytesSent = 0L
    private var packetsSent = 0L
    private var bytesReceived = 0L
    private var packetsReceived = 0L
    private var previousSent = 0L
    private var previousReceived = 0L
    private var previousSampleMs = nowMs()
    private var lastSendMs: Long? = null
    private var expectedSinceMs: Long? = null
    private var path = ""
    private var sendError: String? = null

    @Synchronized
    fun sent(path: String, bytes: Int, packets: Int = 1) {
        this.path = path
        bytesSent += bytes
        packetsSent += packets
        lastSendMs = nowMs()
        sendError = null
    }

    @Synchronized
    fun received(bytes: Int) {
        bytesReceived += bytes
        packetsReceived++
    }

    @Synchronized
    fun failed(reason: String) {
        lastSendMs = null
        sendError = reason
    }

    @Synchronized
    fun snapshot(expectingAudio: Boolean): Snapshot {
        val now = nowMs()
        val elapsedMs = (now - previousSampleMs).coerceAtLeast(1)
        val sentRecently = lastSendMs?.let { now - it < 1_500 } == true
        expectedSinceMs = when {
            !expectingAudio -> null
            sentRecently -> now
            else -> expectedSinceMs ?: now
        }
        val stalled = expectedSinceMs?.let { now - it >= 2_000 } == true
        val telemetry = NetworkTelemetry(
            bytesSent = bytesSent,
            bytesReceived = bytesReceived,
            packetsSent = packetsSent,
            packetsReceived = packetsReceived,
            sendBitrateKbps = (bytesSent - previousSent) * 8.0 / elapsedMs,
            receiveBitrateKbps = (bytesReceived - previousReceived) * 8.0 / elapsedMs,
            targetAddress = if (sentRecently) path else ""
        )
        previousSampleMs = now
        previousSent = bytesSent
        previousReceived = bytesReceived
        return Snapshot(telemetry, sendError ?: if (stalled) "No audio packets sent" else null)
    }
}
