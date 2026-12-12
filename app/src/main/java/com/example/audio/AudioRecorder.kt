package com.example.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.example.webrtc.RtpPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Random

enum class TransmissionMode {
    VOICE_ACTIVITY,
    PUSH_TO_TALK,
    CONTINUOUS
}

/**
 * High-performance VoIP Audio Recorder capturing 48kHz Mono 16-bit PCM frames (20ms)
 * using the industry-standard VOICE_COMMUNICATION audio source for hardware echo cancellation.
 */
class AudioRecorder(
    private val dspManager: AudioDspManager,
    // Mutable so the ViewModel can swap in a reconfigured codec (e.g. after a
    // bitrate change); the capture loop reads it fresh on every frame. Volatile:
    // the swap happens on the main thread, the read on the IO capture thread.
    @Volatile var codec: OpusCodec,
    private val onAudioLevelUpdate: (db: Float, peak: Float, isTransmitting: Boolean) -> Unit
) {
    companion object {
        private const val TAG = "AudioRecorder"
    }

    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO)

    // Streaming state
    @Volatile var isRecording: Boolean = false
        private set
    @Volatile var isMuted: Boolean = false
    @Volatile var transmissionMode: TransmissionMode = TransmissionMode.VOICE_ACTIVITY
    @Volatile var isPttPressed: Boolean = false

    // WebRTC RTP session state. sequenceNumber/rtpTimestamp persist across restarts:
    // re-randomizing on a mid-session recorder restart makes the jitter buffer see a
    // backward jump and drop every packet until the old maximum is passed again.
    private var sequenceNumber: Int = (0..65535).random()
    private var rtpTimestamp: Long = 0
    private val ssrc: Long = Random().nextInt().toLong() and 0xFFFFFFFFL
    var rtpPayloadType: Int = AudioConfig.DEFAULT_RTP_PAYLOAD_TYPE_WEBRTC

    /**
     * Recording source. VOICE_COMMUNICATION routes through the platform's comm processing
     * chain — on many OEM builds that chain has source-level echo suppression which
     * hard-mutes the mic whenever the app is also playing the audio back (loopback
     * monitoring reads a flat -80 dBFS). Loopback therefore switches to the plain MIC
     * source; network VoIP keeps VOICE_COMMUNICATION for its AEC/NS.
     */
    var audioSource: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION

    @SuppressLint("MissingPermission")
    fun startRecording(onRtpPacketReady: (RtpPacket) -> Unit, onFailure: (String) -> Unit): String? {
        if (isRecording) return null

        try {
            val minBufferSize = AudioRecord.getMinBufferSize(
                AudioConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            check(minBufferSize > 0) { "unsupported capture format ($minBufferSize)" }
            val bufferSize = (AudioConfig.FRAME_BYTES * 4).coerceAtLeast(minBufferSize)
            val record = AudioRecord(
                audioSource,
                AudioConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )

            audioRecord = record
            check(record.state == AudioRecord.STATE_INITIALIZED) { "microphone failed to initialize" }

            // Bind hardware AEC, NS, AGC to the audio session ID
            dspManager.attachToAudioSession(record.audioSessionId)

            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "microphone did not start recording" }
            isRecording = true

            recordingJob = scope.launch {
                try {
                    runCaptureLoop(record, onRtpPacketReady)
                } catch (e: Exception) {
                    if (isActive) onFailure("AudioRecord: ${e.message ?: "capture failed"}")
                }
            }
            Log.i(TAG, "VoIP Audio recording started successfully")
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Error starting AudioRecord", e)
            stopRecording()
            return "AudioRecord: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun CoroutineScope.runCaptureLoop(record: AudioRecord, onRtpPacketReady: (RtpPacket) -> Unit) {
        val sampleBuffer = ShortArray(AudioConfig.SAMPLES_PER_FRAME)

        while (isActive) {
            var readSamples = 0
            while (readSamples < AudioConfig.SAMPLES_PER_FRAME && isActive) {
                val read = record.read(
                    sampleBuffer,
                    readSamples,
                    AudioConfig.SAMPLES_PER_FRAME - readSamples
                )
                if (read > 0) {
                    readSamples += read
                } else if (read < 0) {
                    error("read failed ($read)")
                }
            }

            if (!isActive || readSamples != AudioConfig.SAMPLES_PER_FRAME) break

            // 1. Process DSP effects (AEC, NS, software AGC, RMS/dB, VAD)
            val dspResult = dspManager.processPcmFrame(sampleBuffer, readSamples)

            // 2. Determine if audio should be transmitted
            val shouldTransmit = !isMuted && when (transmissionMode) {
                TransmissionMode.CONTINUOUS -> true
                TransmissionMode.VOICE_ACTIVITY -> dspResult.isVoiceActive
                TransmissionMode.PUSH_TO_TALK -> isPttPressed
            }

            // Report visual telemetry
            onAudioLevelUpdate(dspResult.dbLevel, dspResult.peakLevel, shouldTransmit)

            if (shouldTransmit) {
                // 3. Compress / Encode to Opus
                val encodedBytes = codec.encode(sampleBuffer, readSamples)

                if (encodedBytes.isNotEmpty() && isActive) {
                    // 4. Wrap into RFC 3550 RTP Packet
                    val packet = RtpPacket(
                        version = 2,
                        padding = false,
                        hasExtension = false,
                        marker = (sequenceNumber == 0 || dspResult.isVoiceActive),
                        payloadType = rtpPayloadType,
                        sequenceNumber = sequenceNumber,
                        timestamp = rtpTimestamp,
                        ssrc = ssrc,
                        payload = encodedBytes
                    )

                    onRtpPacketReady(packet)

                    // Increment RTP counters
                    sequenceNumber = (sequenceNumber + 1) and 0xFFFF
                    rtpTimestamp = (rtpTimestamp + AudioConfig.SAMPLES_PER_FRAME) and 0xFFFFFFFFL
                }
            }
        }
    }

    fun stopRecording() {
        isRecording = false
        recordingJob?.cancel()
        recordingJob = null

        val record = audioRecord
        audioRecord = null
        try {
            if (record?.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord", e)
        } finally {
            record?.release()
        }

        dspManager.release()
        onAudioLevelUpdate(-80f, 0f, false)
        Log.i(TAG, "VoIP Audio recording stopped")
    }
}
