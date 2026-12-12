package com.example.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.webrtc.TransportState
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OpusVoiceStreamingTest {
    @Test
    fun rejectedPinholeConnectionShowsItsErrorWithoutAnOldUdpPath() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val store = ViewModelStore()
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(application)
        val viewModel = ViewModelProvider(store, factory)[OpusVoiceViewModel::class.java]
        try {
            viewModel.setUsePinhole(true)
            viewModel.setPinholeTicket("invalid-ticket")
            viewModel.startStreaming()

            val main = shadowOf(Looper.getMainLooper())
            val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (viewModel.uiState.value.transportState != TransportState.ERROR && System.nanoTime() < deadline) {
                main.idleFor(Duration.ofMillis(120))
                Thread.sleep(10)
            }
            main.idleFor(Duration.ofMillis(240))

            val state = viewModel.uiState.value
            assertEquals(TransportState.ERROR, state.transportState)
            assertTrue(!state.transportErrorMessage.isNullOrBlank())
            assertFalse(state.isStreaming)
            assertEquals("", state.networkTelemetry.targetAddress)
            assertEquals(0L, state.networkTelemetry.packetsSent)
        } finally {
            store.clear()
        }
    }
}
