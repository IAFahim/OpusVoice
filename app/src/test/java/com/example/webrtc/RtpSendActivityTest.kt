package com.example.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RtpSendActivityTest {
    private var now = 0L
    private val activity = RtpSendActivity { now }

    @Test
    fun receivedPacketsAndIdleTimeDoNotStartStreaming() {
        activity.received(75)
        now += 3_000
        val snapshot = activity.snapshot(expectingAudio = false)

        assertEquals(1L, snapshot.telemetry.packetsReceived)
        assertEquals(0L, snapshot.telemetry.packetsSent)
        assertEquals("", snapshot.telemetry.targetAddress)
        assertNull(snapshot.error)
    }

    @Test
    fun sendEvidenceExpiresDuringSilence() {
        activity.sent("Direct peer", 100)
        now += 100
        val active = activity.snapshot(expectingAudio = true)

        assertEquals("Direct peer", active.telemetry.targetAddress)
        assertEquals(1L, active.telemetry.packetsSent)
        assertEquals(8.0, active.telemetry.sendBitrateKbps, 0.0)

        now += 1_500
        val quiet = activity.snapshot(expectingAudio = false)
        assertEquals("", quiet.telemetry.targetAddress)
        assertEquals(1L, quiet.telemetry.packetsSent)
        assertEquals(0.0, quiet.telemetry.sendBitrateKbps, 0.0)
        assertNull(quiet.error)
    }

    @Test
    fun failureClearsPathAndRecoveryUsesTheNewRoute() {
        activity.sent("Relay peer", 200, packets = 3)
        activity.failed("relay queue is full")

        val failed = activity.snapshot(expectingAudio = true)
        assertEquals("", failed.telemetry.targetAddress)
        assertEquals("relay queue is full", failed.error)

        activity.sent("Direct peer", 100)
        val recovered = activity.snapshot(expectingAudio = true)
        assertEquals("Direct peer", recovered.telemetry.targetAddress)
        assertEquals(4L, recovered.telemetry.packetsSent)
        assertNull(recovered.error)
    }

    @Test
    fun batchedRelayConfirmationsGiveAStableSendRateBetweenPolls() {
        repeat(12) { poll ->
            now = (poll + 1) * 100L
            if (poll % 3 == 2) activity.sent("Relay peer", 300, packets = 3)
            activity.snapshot(expectingAudio = true)
        }
        now += 100
        assertEquals(8.0, activity.snapshot(expectingAudio = true).telemetry.sendBitrateKbps, 0.01)
        now += 100
        assertEquals(8.0, activity.snapshot(expectingAudio = true).telemetry.sendBitrateKbps, 0.01)
        now += 100
        activity.sent("Relay peer", 300, packets = 3)
        assertEquals(8.0, activity.snapshot(expectingAudio = true).telemetry.sendBitrateKbps, 0.01)
    }

    @Test
    fun expectedAudioWithoutSendsSurfacesAStall() {
        assertNull(activity.snapshot(expectingAudio = true).error)
        now += 2_000
        val stalled = activity.snapshot(expectingAudio = true)
        assertEquals("", stalled.telemetry.targetAddress)
        assertEquals("No audio packets sent", stalled.error)
        assertNull(activity.snapshot(expectingAudio = false).error)
    }
}
