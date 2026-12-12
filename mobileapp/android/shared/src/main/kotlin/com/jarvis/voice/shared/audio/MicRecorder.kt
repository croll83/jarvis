package com.jarvis.voice.shared.audio

import android.Manifest
import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioRouting
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.util.Log
import androidx.annotation.RequiresPermission
import com.jarvis.voice.shared.protocol.AudioFormat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Cattura microfono 16 kHz mono int16 e consegna frame da 640 byte (20 ms).
 * L'uplink JARVIS usa PCM grezzo, quindi nessun encoding qui.
 *
 * [live] = sessione live full-duplex: sorgente VOICE_COMMUNICATION + AcousticEchoCanceler
 * (e NS/AGC se disponibili), niente gain x8. Il chiamante deve aver attivato
 * MODE_IN_COMMUNICATION ([LiveAudioRouting]) prima di start(). Default = path di oggi.
 */
class MicRecorder(live: Boolean = false) {

    private val profile = LiveAudio.profile(live)
    private val effects = mutableListOf<AudioEffect>()

    /** true se l'AEC di piattaforma è attaccato alla sessione di record (solo live). */
    @Volatile var echoCancelerActive = false
        private set

    @Volatile private var record: AudioRecord? = null
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    /**
     * Dispositivo di ingresso preferito, letto da [start] (live con gli occhiali: l'ingresso SCO,
     * come la lab in T3-T6b). null = quello che sceglie Android, come sempre.
     */
    @Volatile var preferredDevice: AudioDeviceInfo? = null

    /**
     * Cambia l'ingresso preferito della registrazione in corso (rotta della live rifatta: dopo una
     * ricollegata Bluetooth l'id del dispositivo SCO cambia e il vecchio non vale più). null =
     * quello che sceglie Android. Senza registrazione vale dal prossimo [start].
     */
    fun applyPreferredDevice(d: AudioDeviceInfo?) {
        preferredDevice = d
        val rec = record ?: return
        val ok = runCatching { rec.setPreferredDevice(d) }.getOrDefault(false)
        Log.i(TAG, "ingresso preferito ${d?.type ?: "di Android"}: $ok")
    }

    @SuppressLint("MissingPermission")
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(onFrame: (ByteArray) -> Unit): Boolean {
        if (running.get()) return true

        val minBuf = AudioRecord.getMinBufferSize(
            AudioFormat.SAMPLE_RATE,
            AndroidAudioFormat.CHANNEL_IN_MONO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return false

        val bufSize = maxOf(minBuf, AudioFormat.FRAME_BYTES * 4)
        val rec = AudioRecord(
            profile.micSource,
            AudioFormat.SAMPLE_RATE,
            AndroidAudioFormat.CHANNEL_IN_MONO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
            bufSize,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }

        record = rec
        preferredDevice?.let { d ->
            val ok = runCatching { rec.setPreferredDevice(d) }.getOrDefault(false)
            Log.i(TAG, "ingresso preferito ${d.type}/${d.productName}: $ok")
        }
        if (profile.effects) attachEffects(rec.audioSessionId)
        running.set(true)
        rec.startRecording()

        worker = thread(name = "jarvis-mic", isDaemon = true) {
            val frame = ByteArray(AudioFormat.FRAME_BYTES)
            while (running.get()) {
                var off = 0
                while (off < frame.size && running.get()) {
                    val n = rec.read(frame, off, frame.size - off)
                    if (n <= 0) break
                    off += n
                }
                if (off == frame.size) {
                    if (profile.micGain != 1f) applyGain(frame)
                    onFrame(frame.copyOf())
                }
            }
        }
        return true
    }

    /**
     * Guadagno digitale sul frame PCM int16 (con clipping). Il mic del telefono/watch cattura
     * molto piano (RMS ~0.01): senza boost il VAD server non rileva mai la fine del parlato
     * (sessione infinita) e lo STT, amplificando poi il rumore, sbaglia lingua/speaker.
     */
    private fun applyGain(frame: ByteArray) {
        var i = 0
        while (i + 1 < frame.size) {
            val s = ((frame[i].toInt() and 0xFF) or (frame[i + 1].toInt() shl 8)).toShort().toInt()
            var v = (s * profile.micGain).toInt()
            if (v > 32767) v = 32767 else if (v < -32768) v = -32768
            frame[i] = (v and 0xFF).toByte()
            frame[i + 1] = ((v shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    /** AEC (+ NS/AGC) sulla sessione di record, solo in live. Se mancano si va avanti senza. */
    private fun attachEffects(sessionId: Int) {
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(sessionId)?.let { it.enabled = true; effects += it; echoCancelerActive = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(sessionId)?.let { it.enabled = true; effects += it }
            }
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(sessionId)?.let { it.enabled = true; effects += it }
            }
        }.onFailure { Log.w(TAG, "effetti audio: ${it.message}") }
        Log.i(TAG, "live mic: AEC=${echoCancelerActive} effetti=${effects.size}")
    }

    /** Tipo del dispositivo da cui registra adesso (AudioDeviceInfo.TYPE_*); null = non registra o non si sa. */
    fun routedDeviceType(): Int? = runCatching { record?.routedDevice?.type }.getOrNull()

    /**
     * Android sta silenziando questa registrazione (app senza microfono in background, microfono
     * preso da una chiamata): true/false; null = non si sa (Android 9 o niente registrazione).
     */
    fun clientSilenced(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching { record?.activeRecordingConfiguration?.isClientSilenced }.getOrNull()
    }

    /**
     * [onChange] a ogni cambio di rotta della registrazione e (Android 10+) della sua
     * configurazione, silenziamento compreso, sul thread di [handler]. Tolti da [stop].
     */
    fun observe(handler: Handler, onChange: () -> Unit) {
        val rec = record ?: return
        val l = AudioRouting.OnRoutingChangedListener { onChange() }
        runCatching { rec.addOnRoutingChangedListener(l, handler) }.onSuccess { routingListener = l }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) = onChange()
            }
            runCatching { rec.registerAudioRecordingCallback({ handler.post(it) }, cb) }.onSuccess { recordingCallback = cb }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        record?.let { rec ->
            routingListener?.let { runCatching { rec.removeOnRoutingChangedListener(it) } }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                recordingCallback?.let { runCatching { rec.unregisterAudioRecordingCallback(it) } }
            }
        }
        routingListener = null
        recordingCallback = null
        worker?.join(500)
        worker = null
        effects.forEach { runCatching { it.release() } }
        effects.clear()
        echoCancelerActive = false
        record?.run {
            runCatching { stop() }
            release()
        }
        record = null
    }

    private companion object {
        const val TAG = "MicRecorder"
    }
}
