package com.example

import android.Manifest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.example.audio.TransmissionMode
import com.example.ui.OpusVoiceViewModel
import com.example.webrtc.RtpPacket
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 28)
class StreamingInstrumentedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun streamingAndPathFollowRealRtpTraffic() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName, Manifest.permission.RECORD_AUDIO
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewModel: OpusVoiceViewModel
            scenario.onActivity { viewModel = ViewModelProvider(it)[OpusVoiceViewModel::class.java] }
            verifyRtpFlow(viewModel)
        }
    }

    private fun verifyRtpFlow(viewModel: OpusVoiceViewModel) {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { receiver ->
            val path = "127.0.0.1:${receiver.localPort}"
            compose.runOnIdle {
                viewModel.setLanDiscoveryEnabled(false)
                viewModel.toggleListen()
                viewModel.setTargetPort(receiver.localPort)
                viewModel.setTransmissionMode(TransmissionMode.PUSH_TO_TALK)
            }
            compose.onNodeWithTag("toggle_stream_button").performClick()
            compose.onNodeWithText("WAITING FOR AUDIO").assertIsDisplayed()
            compose.onNodeWithText(path).assertDoesNotExist()
            receiver.soTimeout = 400
            val packet = DatagramPacket(ByteArray(2_048), 2_048)
            assertThrows(SocketTimeoutException::class.java) { receiver.receive(packet) }

            compose.runOnIdle { viewModel.setPttPressed(true) }
            receiver.soTimeout = 8_000
            receiver.receive(packet)
            assertNotNull(RtpPacket.parse(packet.data, packet.offset, packet.length))
            compose.waitUntil(5_000) { viewModel.uiState.value.isStreaming }
            compose.onNodeWithText("STREAMING (OPUS)").assertIsDisplayed()
            compose.onNodeWithText(path).assertIsDisplayed()

            compose.runOnIdle { viewModel.setPttPressed(false) }
            compose.waitUntil(5_000) { !viewModel.uiState.value.isStreaming }
            compose.onNodeWithText("WAITING FOR AUDIO").assertIsDisplayed()
            compose.onNodeWithText(path).assertDoesNotExist()
            compose.onNodeWithTag("toggle_stream_button").performClick()
            compose.onNodeWithText("READY TO CONNECT").assertIsDisplayed()
        }
    }
}
