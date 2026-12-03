package com.dlegion.callbridge

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow

/** Two-way call audio: 16 kHz mono 16-bit PCM in 20 ms frames, matching the server. */
class CallAudio(private val ctx: Context, private val client: BridgeClient) {
    private val tag = "CallAudio"
    private val rate = 16000
    private val frameBytes = rate / 50 * 2
    private val am = ctx.getSystemService(AudioManager::class.java)

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    private var focus: AudioFocusRequest? = null
    private val effects = mutableListOf<android.media.audiofx.AudioEffect>()
    @Volatile private var running = false

    val muted = MutableStateFlow(false)
    val speaker = MutableStateFlow(false)
    val isRunning get() = running

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start() {
        if (running) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs).build().also { am.requestAudioFocus(it) }
        am.mode = AudioManager.MODE_IN_COMMUNICATION

        val inMin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(inMin, frameBytes * 4)
            )
        } catch (e: Exception) {
            Log.e(tag, "mic unavailable: $e"); null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(tag, "AudioRecord failed to initialise (microphone permission?)")
            rec?.release()
            restoreAudio()
            return
        }
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.let { it.setEnabled(true); effects.add(it) }
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.let { it.setEnabled(true); effects.add(it) }

        val outMin = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val trk = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            )
            .setBufferSizeInBytes(maxOf(outMin, frameBytes * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        record = rec
        track = trk
        running = true
        client.onAudio = { frame -> track?.write(frame, 0, frame.size, AudioTrack.WRITE_NON_BLOCKING) }
        trk.play()
        rec.startRecording()
        applySpeaker()

        thread = Thread({
            val buf = ByteArray(frameBytes)
            val silence = ByteArray(frameBytes)
            while (running) {
                var read = 0
                while (read < frameBytes && running) {
                    val n = rec.read(buf, read, frameBytes - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == frameBytes) client.sendAudio(if (muted.value) silence else buf.copyOf())
            }
        }, "CallAudio-mic").apply { priority = Thread.MAX_PRIORITY; start() }
        Log.i(tag, "call audio started")
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        client.onAudio = null
        thread?.join(300)
        thread = null
        effects.forEach { try { it.release() } catch (_: Exception) {} }
        effects.clear()
        record?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        track?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        record = null
        track = null
        muted.value = false
        speaker.value = false
        restoreAudio()
        Log.i(tag, "call audio stopped")
    }

    private fun restoreAudio() {
        if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = false
        am.mode = AudioManager.MODE_NORMAL
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
    }

    fun toggleMute() { muted.value = !muted.value }

    fun toggleSpeaker() {
        speaker.value = !speaker.value
        applySpeaker()
    }

    private fun applySpeaker() {
        if (Build.VERSION.SDK_INT >= 31) {
            if (speaker.value) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            } else {
                am.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = speaker.value
        }
    }
}
