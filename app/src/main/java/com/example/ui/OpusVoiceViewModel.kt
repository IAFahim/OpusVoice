package com.example.ui

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.audio.AudioConfig
import com.example.audio.AudioDspManager
import com.example.audio.AudioPlayer
import com.example.audio.AudioRecorder
import com.example.audio.OpusCodec
import com.example.audio.TransmissionMode
import com.example.qr.QrPayload
import com.example.webrtc.JitterBuffer
import com.example.webrtc.JitterBufferStats
import com.example.webrtc.NetworkTelemetry
import com.example.webrtc.RtpPacket
import com.example.webrtc.RtpSendActivity
import com.example.webrtc.TransportState
import com.example.webrtc.UdpTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import pinhole.PinholeDialer
import pinhole.IrohPath
import com.example.network.pinholeRouterMapping
import com.example.network.PinholeLanBrowser
import pinhole.LanReceiver

data class ConnectionPreset(
    val title: String,
    val host: String,
    val port: Int,
    val description: String
)

data class OpusVoiceUiState(
    // Theme
    val isDarkMode: Boolean = true,

    // Streaming & Audio States
    val isListening: Boolean = true,
    val isMuted: Boolean = false,
    val isLoopbackMode: Boolean = false,
    val transmissionMode: TransmissionMode = TransmissionMode.VOICE_ACTIVITY,
    val isPttPressed: Boolean = false,

    // Realtime Audio Levels
    val inputDbLevel: Float = -80f,
    val inputPeakLevel: Float = 0f,
    val isTransmitting: Boolean = false,
    val outputDbLevel: Float = -80f,
    val isOutputPlaying: Boolean = false,

    // DSP Pre-Processing Settings
    val aecEnabled: Boolean = true,
    val nsEnabled: Boolean = true,
    val agcEnabled: Boolean = true,
    val vadThresholdDb: Float = -45f,
    val micGain: Float = 1.0f,
    val isAecSupported: Boolean = false,
    val isNsSupported: Boolean = false,
    val isAgcSupported: Boolean = false,

    // Codec & WebRTC
    val bitrate: Int = AudioConfig.DEFAULT_BITRATE,
    val rtpPayloadType: Int = AudioConfig.DEFAULT_RTP_PAYLOAD_TYPE_WEBRTC,
    val isHardwareOpusEncoder: Boolean = false,

    // Jitter Buffer & Playout
    val adaptiveJitterEnabled: Boolean = true,
    val manualBufferDepthMs: Int = 60,
    val jitterBufferStats: JitterBufferStats = JitterBufferStats(0, 40, 0.0, 0, 0, 0, 0.0),

    // Network & Target
    val targetHost: String = "127.0.0.1",
    val targetPort: Int = AudioConfig.DEFAULT_TARGET_PORT,
    val localPort: Int = AudioConfig.DEFAULT_LOCAL_RECEIVE_PORT,
    val transportState: TransportState = TransportState.DISCONNECTED,
    val transportErrorMessage: String? = null,
    val networkTelemetry: NetworkTelemetry = NetworkTelemetry(),

    // Pinhole transport (NAT traversal + E2E encryption via a connection string)
    val usePinhole: Boolean = false,
    val pinholeTicket: String = "",
    val lanDiscoveryEnabled: Boolean = true,
    val nearbyReceivers: List<LanReceiver> = emptyList(),
    val lanDiscoveryError: String? = null,

    // User Message / Snackbar
    val userNotice: String? = null
) {
    val isStreaming: Boolean get() = networkTelemetry.targetAddress.isNotEmpty()
    val hasSession: Boolean get() = transportState == TransportState.CONNECTING || transportState == TransportState.CONNECTED
}

class OpusVoiceViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(OpusVoiceUiState())
    val uiState: StateFlow<OpusVoiceUiState> = _uiState.asStateFlow()

    // Core Audio & Network Pipeline
    private val dspManager = AudioDspManager()
    private val jitterBuffer = JitterBuffer()
    private var opusCodec: OpusCodec = OpusCodec(bitrate = AudioConfig.DEFAULT_BITRATE)

    private val audioRecorder = AudioRecorder(
        dspManager = dspManager,
        codec = opusCodec,
        onAudioLevelUpdate = { db, peak, isTransmitting ->
            _uiState.update {
                it.copy(
                    inputDbLevel = db,
                    inputPeakLevel = peak,
                    isTransmitting = isTransmitting
                )
            }
        }
    )

    private val audioPlayer = AudioPlayer(
        jitterBuffer = jitterBuffer,
        codec = opusCodec,
        onPlayoutLevelUpdate = { db, isPlaying ->
            _uiState.update {
                it.copy(
                    outputDbLevel = db,
                    isOutputPlaying = isPlaying
                )
            }
        }
    )

    private var telemetryJob: Job? = null
    @Volatile private var sessionActivity: RtpSendActivity? = null
    private var udpTransport: UdpTransport? = null
    private var pinholeDialer: PinholeDialer? = null
    private var pinholeConnectJob: Job? = null
    @Volatile private var lanBrowser: PinholeLanBrowser? = null
    private var discoveryForeground = false

    // One-shot diagnostics for silent-failure paths the user would otherwise never see.
    private var gatedIncomingNotified = false
    // AEC state saved while loopback mutes it, restored when loopback ends.
    private var aecBeforeLoopback: Boolean? = null

    val presets = listOf(
        ConnectionPreset("Local Loopback", "127.0.0.1", 5004, "Test mic, Opus encoding & Jitter Buffer locally"),
        ConnectionPreset("LAN Peer", "192.168.1.100", 5004, "Send to local network device or PC"),
        ConnectionPreset("Discord Voice Bridge", "127.0.0.1", 50000, "Discord bot / WebRTC Gateway relay"),
        ConnectionPreset("VoIP Server", "10.0.0.1", 5004, "Custom remote IP:Port streaming")
    )

    init {
        // Query hardware DSP capabilities
        _uiState.update {
            it.copy(
                isAecSupported = dspManager.isAecSupported,
                isNsSupported = dspManager.isNsSupported,
                isAgcSupported = dspManager.isAgcSupported,
                isHardwareOpusEncoder = opusCodec.isUsingHardwareOpusEncoder
            )
        }

        startTelemetryPolling()
    }

    private fun startTelemetryPolling() {
        telemetryJob = viewModelScope.launch {
            while (isActive) {
                delay(120)
                val state = _uiState.value
                val expectingAudio = !state.isMuted && when (state.transmissionMode) {
                    TransmissionMode.CONTINUOUS -> true
                    TransmissionMode.PUSH_TO_TALK -> state.isPttPressed
                    TransmissionMode.VOICE_ACTIVITY -> state.isTransmitting
                }
                val activity = if (state.transportState == TransportState.CONNECTED) {
                    sessionActivity?.snapshot(expectingAudio)
                } else null
                val jbStats = jitterBuffer.getSnapshot()
                _uiState.update {
                    it.copy(
                        networkTelemetry = activity?.telemetry ?: NetworkTelemetry(),
                        transportErrorMessage = if (activity != null) activity.error else it.transportErrorMessage,
                        jitterBufferStats = jbStats
                    )
                }
            }
        }
    }

    /** Starts the playout player, surfacing an AudioTrack failure instead of dropping it —
     *  a speaker that never started is indistinguishable from the playback bug otherwise. */
    private fun startPlayerOrNotice() {
        if (!audioPlayer.start()) {
            _uiState.update {
                it.copy(userNotice = "Speaker unavailable — AudioTrack failed to start; playback is off")
            }
        }
    }

    private fun handleIncomingRtpPacket(packet: RtpPacket) {
        if (_uiState.value.isListening && !_uiState.value.isLoopbackMode) {
            jitterBuffer.push(packet)
        } else if (!gatedIncomingNotified) {
            // Audio is arriving but the playout gate drops it: tell the user once,
            // otherwise "receiving but hearing nothing" looks like a playback bug.
            gatedIncomingNotified = true
            val loopback = _uiState.value.isLoopbackMode
            _uiState.update {
                it.copy(userNotice = if (loopback) {
                    "Incoming audio is muted while Loopback is on (loopback feeds your own mic instead)"
                } else {
                    "Incoming audio is arriving — enable Listening to hear it"
                })
            }
        }
    }

    fun startStreaming() {
        val state = _uiState.value
        if (state.hasSession) return
        if (state.usePinhole && state.pinholeTicket.isBlank()) {
            _uiState.update {
                it.copy(transportState = TransportState.ERROR,
                    transportErrorMessage = "Paste a Pinhole ticket or iroh endpoint ID/ticket first")
            }
            return
        }

        val activity = RtpSendActivity(SystemClock::elapsedRealtime)
        sessionActivity = activity
        gatedIncomingNotified = false
        jitterBuffer.reset()
        _uiState.update {
            it.copy(transportState = TransportState.CONNECTING, transportErrorMessage = null,
                networkTelemetry = NetworkTelemetry(), userNotice = null)
        }
        if (state.usePinhole) {
            startPinholeStreaming(state.pinholeTicket, activity)
        } else {
            startUdpStreaming(state, activity)
        }
    }

    private fun startUdpStreaming(state: OpusVoiceUiState, activity: RtpSendActivity) {
        try {
            val udp = UdpTransport(state.targetHost, state.targetPort, state.localPort, activity,
                onPacketReceived = { if (sessionActivity === activity) handleIncomingRtpPacket(it) },
                onFailure = { reason -> reportSessionFailure(activity, reason) })
            udpTransport = udp
            _uiState.update {
                it.copy(localPort = udp.localPort, userNotice = if (state.localPort != udp.localPort) {
                    "Port ${state.localPort} was busy — receiving on ${udp.localPort} instead"
                } else null)
            }
            startSessionAudio(activity)
        } catch (e: Exception) {
            finishSession("UDP: ${e.message ?: "could not start transport"}")
        }
    }

    private fun startPinholeStreaming(ticket: String, activity: RtpSendActivity) {
        pinholeConnectJob = viewModelScope.launch(Dispatchers.IO) {
            var dialer: PinholeDialer? = null
            var attached = false
            try {
                val connecting = PinholeDialer(ticket.trim(), portMapping = pinholeRouterMapping(getApplication()))
                dialer = connecting
                connecting.onDataSent = { path, bytes, packets ->
                    val label = when (path) {
                        is IrohPath.Direct -> "Direct ${path.address}"
                        is IrohPath.Relay -> "Relay ${path.url.host}"
                    }
                    activity.sent(label, bytes, packets)
                }
                connecting.onReceived = { bytes ->
                    if (sessionActivity === activity) {
                        RtpPacket.parse(bytes)?.let {
                            activity.received(bytes.size)
                            handleIncomingRtpPacket(it)
                        }
                    }
                }
                connecting.onClosed = { reason ->
                    reportSessionFailure(activity, "Pinhole: $reason")
                }
                withContext(Dispatchers.Main) {
                    if (sessionActivity === activity) pinholeDialer = connecting
                }
                connecting.connect()
                withContext(Dispatchers.Main) {
                    if (sessionActivity !== activity) return@withContext
                    attached = true
                    startSessionAudio(activity)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportSessionFailure(activity, "Pinhole: ${e.message ?: "connection failed"}")
            } finally {
                if (!attached) dialer?.close()
            }
        }
    }

    private fun startSessionAudio(activity: RtpSendActivity) {
        if (_uiState.value.isListening) startPlayerOrNotice()
        val error = startRecorder(activity)
        if (error == null) {
            _uiState.update { it.copy(transportState = TransportState.CONNECTED) }
        } else {
            finishSession(error)
        }
    }

    private fun startRecorder(activity: RtpSendActivity): String? {
        val dialer = pinholeDialer
        val udp = udpTransport
        return audioRecorder.startRecording(onRtpPacketReady = { packet ->
            if (sessionActivity === activity) {
                if (_uiState.value.isLoopbackMode) jitterBuffer.push(packet)
                if (dialer != null) {
                    val bytes = packet.toByteArray()
                    try {
                        dialer.send(bytes)
                    } catch (e: Exception) {
                        val reason = if (bytes.size > 1_200) {
                            "Frame too large for Pinhole (${bytes.size} B > 1200) — lower the bitrate"
                        } else {
                            "Pinhole send: ${e.message ?: "send failed"}"
                        }
                        activity.failed(reason)
                    }
                } else {
                    udp?.sendPacket(packet)
                }
            }
        }, onFailure = { reason -> reportSessionFailure(activity, reason) })
    }

    private fun reportSessionFailure(activity: RtpSendActivity, reason: String) {
        viewModelScope.launch(Dispatchers.Main) {
            if (sessionActivity === activity) finishSession(reason)
        }
    }

    private fun closeSession() {
        sessionActivity = null
        pinholeConnectJob?.cancel()
        pinholeConnectJob = null
        audioRecorder.stopRecording()
        audioPlayer.stop()
        pinholeDialer?.close()
        pinholeDialer = null
        udpTransport?.close()
        udpTransport = null
        jitterBuffer.reset()
    }

    private fun finishSession(error: String?) {
        closeSession()
        val wasLoopback = _uiState.value.isLoopbackMode
        _uiState.update {
            it.copy(
                isTransmitting = false,
                isLoopbackMode = false,
                transportState = if (error == null) TransportState.DISCONNECTED else TransportState.ERROR,
                transportErrorMessage = error,
                networkTelemetry = NetworkTelemetry(),
                inputDbLevel = -80f,
                outputDbLevel = -80f,
                userNotice = when {
                    error != null -> null
                    wasLoopback -> "Stream stopped — loopback disarmed"
                    else -> "Stream stopped"
                }
            )
        }
        restoreNetworkVoiceProfile()
    }

    fun stopStreaming() = finishSession(null)

    fun toggleStreaming() {
        if (_uiState.value.hasSession) stopStreaming() else startStreaming()
    }

    fun setPttPressed(pressed: Boolean) {
        audioRecorder.isPttPressed = pressed
        _uiState.update { it.copy(isPttPressed = pressed) }
    }

    fun setTransmissionMode(mode: TransmissionMode) {
        audioRecorder.transmissionMode = mode
        _uiState.update { it.copy(transmissionMode = mode) }
    }

    fun toggleMute() {
        val newMuted = !_uiState.value.isMuted
        audioRecorder.isMuted = newMuted
        _uiState.update { it.copy(isMuted = newMuted) }
    }

    fun toggleListen() {
        val newListening = !_uiState.value.isListening
        if (newListening) {
            startPlayerOrNotice()
        } else {
            audioPlayer.stop()
        }
        _uiState.update { it.copy(isListening = newListening) }
    }

    fun toggleLoopback() {
        val newLoopback = !_uiState.value.isLoopbackMode
        if (newLoopback) {
            startPlayerOrNotice()
            applyLoopbackMonitorProfile()
        } else {
            restoreNetworkVoiceProfile()
        }
        _uiState.update {
            it.copy(
                isLoopbackMode = newLoopback,
                userNotice = when {
                    !newLoopback -> "Loopback disabled"
                    _uiState.value.transportState != TransportState.CONNECTED -> "Loopback armed — start streaming to hear yourself"
                    else -> "Loopback active (monitor mic, AEC parked — wear headphones to avoid feedback howl)"
                }
            )
        }
    }

    /**
     * Loopback needs an honest monitor path: park the hardware AEC (it cancels exactly the
     * played-back voice you want to hear) and record from the plain MIC source — the
     * VOICE_COMMUNICATION chain on many OEMs carries source-level echo suppression that
     * mutes the mic outright while the app is playing the audio back. Applies immediately
     * by restarting a live recorder.
     */
    private fun applyLoopbackMonitorProfile() {
        if (_uiState.value.aecEnabled) {
            aecBeforeLoopback = true
            dspManager.setAec(false)
            _uiState.update { it.copy(aecEnabled = false) }
        }
        audioRecorder.audioSource = android.media.MediaRecorder.AudioSource.MIC
        restartRecorderIfStreaming()
    }

    private fun restoreNetworkVoiceProfile() {
        val saved = aecBeforeLoopback
        if (saved != null) {
            aecBeforeLoopback = null
            dspManager.setAec(saved)
            _uiState.update { it.copy(aecEnabled = saved) }
        }
        audioRecorder.audioSource = android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
        restartRecorderIfStreaming()
    }

    private fun restartRecorderIfStreaming() {
        if (_uiState.value.transportState != TransportState.CONNECTED) return
        val activity = sessionActivity ?: return
        audioRecorder.stopRecording()
        startRecorder(activity)?.let { finishSession(it) }
    }

    fun toggleDarkMode() {
        _uiState.update { it.copy(isDarkMode = !it.isDarkMode) }
    }

    fun setAec(enabled: Boolean) {
        dspManager.setAec(enabled)
        _uiState.update { it.copy(aecEnabled = enabled) }
    }

    fun setNs(enabled: Boolean) {
        dspManager.setNs(enabled)
        _uiState.update { it.copy(nsEnabled = enabled) }
    }

    fun setAgc(enabled: Boolean) {
        dspManager.setAgc(enabled)
        _uiState.update { it.copy(agcEnabled = enabled) }
    }

    fun setVadThreshold(thresholdDb: Float) {
        dspManager.vadThresholdDb = thresholdDb
        _uiState.update { it.copy(vadThresholdDb = thresholdDb) }
    }

    fun setMicGain(gain: Float) {
        dspManager.micGain = gain
        _uiState.update { it.copy(micGain = gain) }
    }

    fun setBitrate(bitrate: Int) {
        _uiState.update { it.copy(bitrate = bitrate) }
        // Re-wire the pipeline to a fresh codec FIRST, release the old one LAST: the
        // recorder and player loops decode/encode on IO threads and must never observe
        // a released codec — a release-before-swap window crashes every subsequent
        // MediaCodec call and the playout goes permanently silent.
        val old = opusCodec
        opusCodec = OpusCodec(bitrate = bitrate)
        audioRecorder.codec = opusCodec
        audioPlayer.codec = opusCodec
        old.release()
        _uiState.update { it.copy(isHardwareOpusEncoder = opusCodec.isUsingHardwareOpusEncoder) }
    }

    fun setRtpPayloadType(pt: Int) {
        audioRecorder.rtpPayloadType = pt
        _uiState.update { it.copy(rtpPayloadType = pt) }
    }

    fun setAdaptiveJitter(enabled: Boolean) {
        jitterBuffer.adaptiveEnabled = enabled
        _uiState.update { it.copy(adaptiveJitterEnabled = enabled) }
    }

    fun setManualBufferDepthMs(depthMs: Int) {
        jitterBuffer.manualBufferDepthMs = depthMs
        _uiState.update { it.copy(manualBufferDepthMs = depthMs) }
    }

    fun setTargetHost(host: String) {
        _uiState.update { it.copy(targetHost = host) }
    }

    fun setTargetPort(port: Int) {
        _uiState.update { it.copy(targetPort = port) }
    }

    fun setUsePinhole(enabled: Boolean) {
        if (enabled != _uiState.value.usePinhole) stopStreaming()
        _uiState.update { it.copy(usePinhole = enabled) }
    }

    fun setPinholeTicket(ticket: String) {
        _uiState.update { it.copy(pinholeTicket = ticket) }
    }

    fun setLanDiscoveryActive(active: Boolean) {
        discoveryForeground = active
        if (!active || !_uiState.value.lanDiscoveryEnabled) {
            lanBrowser?.close()
            lanBrowser = null
            return
        }
        if (lanBrowser != null) return
        lateinit var browser: PinholeLanBrowser
        browser = PinholeLanBrowser(getApplication(),
            onPeers = { peers -> if (lanBrowser === browser) _uiState.update { it.copy(nearbyReceivers = peers) } },
            onError = { error -> if (lanBrowser === browser) _uiState.update { it.copy(lanDiscoveryError = error) } })
        lanBrowser = browser
        browser.start()
    }

    fun setLanDiscoveryEnabled(enabled: Boolean) {
        _uiState.update { it.copy(lanDiscoveryEnabled = enabled, lanDiscoveryError = null) }
        setLanDiscoveryActive(discoveryForeground)
    }

    fun selectLanReceiver(receiver: LanReceiver) {
        if (_uiState.value.hasSession) return
        if (!_uiState.value.nearbyReceivers.contains(receiver)) return
        _uiState.update { it.copy(usePinhole = true, pinholeTicket = receiver.ticket,
            userNotice = "Receiver selected — press Start to stream") }
    }

    /** Applies a scanned QR code: fills the fields the payload addresses, nothing else. */
    fun handleQrPayload(payload: QrPayload) {
        when (payload) {
            is QrPayload.IrohEndpoint, is QrPayload.PinholeTicket -> setUsePinhole(true)
            is QrPayload.UdpEndpoint -> setUsePinhole(false)
            is QrPayload.Unknown -> Unit
        }
        _uiState.update {
            when (payload) {
                is QrPayload.PinholeTicket -> it.copy(
                    usePinhole = true,
                    pinholeTicket = payload.ticket,
                    userNotice = "Pinhole ticket scanned — press Start to connect"
                )

                is QrPayload.IrohEndpoint -> it.copy(
                    usePinhole = true,
                    pinholeTicket = payload.ticket,
                    userNotice = "Iroh endpoint selected; its session key will be verified on connect"
                )

                is QrPayload.UdpEndpoint -> it.copy(
                    usePinhole = false,
                    targetHost = payload.host,
                    targetPort = payload.port,
                    userNotice = "UDP target scanned: ${payload.host}:${payload.port}"
                )

                is QrPayload.Unknown -> it.copy(
                    userNotice = "QR code not recognized: showing it in the connection field"
                )
            }
        }
        if (payload is QrPayload.Unknown) {
            setPinholeTicket(payload.text.take(200))
        }
    }

    fun applyPreset(preset: ConnectionPreset) {
        _uiState.update {
            it.copy(
                targetHost = preset.host,
                targetPort = preset.port,
                userNotice = "Loaded preset: ${preset.title}"
            )
        }
    }

    fun clearNotice() {
        _uiState.update { it.copy(userNotice = null) }
    }

    override fun onCleared() {
        super.onCleared()
        telemetryJob?.cancel()
        closeSession()
        lanBrowser?.close()
        lanBrowser = null
        dspManager.release()
        opusCodec.release()
    }
}
