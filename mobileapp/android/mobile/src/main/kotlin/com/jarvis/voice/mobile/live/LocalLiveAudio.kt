package com.jarvis.voice.mobile.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.voice.shared.audio.LiveAudio
import com.jarvis.voice.shared.audio.LiveAudioRouting
import com.jarvis.voice.shared.audio.LiveDuck
import com.jarvis.voice.shared.audio.MicRecorder
import com.jarvis.voice.shared.audio.PlaybackPump
import com.jarvis.voice.shared.audio.TtsPlayer

/**
 * Sessione live sul telefono: pattern VoIP con AEC on-device.
 *   MODE_IN_COMMUNICATION → TtsPlayer comms 24 kHz → MicRecorder VOICE_COMMUNICATION + AEC
 * Il mic resta aperto anche mentre il modello parla (full-duplex, niente gate né gain x8).
 */
class LocalLiveAudio(
    private val context: Context,
    /** Rotta della voce, letta a ogni apertura (occhiali: hook HFP, spento di default). */
    private val route: () -> LiveAudioRouting.Route = { LiveAudioRouting.Route.DEFAULT },
    /**
     * Stato della rotta sorvegliata (solo rotte degli occhiali, vedi [LiveAudioRouting]); con
     * [LiveAudioRouting.Route.DEFAULT] non arriva mai niente.
     */
    private val onRouteHealth: (LiveAudioRouting.HealthChange) -> Unit = {},
    /** Modo audio e dispositivo di comunicazione all'ingresso della live (diario degli occhiali). */
    private val onRouteEnter: (LiveAudioRouting.EnterInfo) -> Unit = {},
    private val onMicFrame: (ByteArray) -> Unit,
) : LiveAudioPort {

    private val tag = "LocalLiveAudio"
    private val lock = Any()
    private var routing: LiveAudioRouting? = null
    private var player: TtsPlayer? = null
    private var pump: PlaybackPump? = null
    private var mic: MicRecorder? = null

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Tap con live (Fase 3): modo comms e mic live subito, il player all'accept. Lo stesso mic
     * resta acceso in sessione, così il comando detto a cavallo dell'accept non perde pezzi.
     */
    @SuppressLint("MissingPermission")
    override fun capture(): Boolean = synchronized(lock) {
        if (mic != null) return true
        if (!hasMicPermission()) return false
        val r = newRouting().also { it.enter() }   // prima del record (AEC)
        val m = MicRecorder(live = true)
        if (!startMic(r, m)) {
            Log.w(tag, "mic live (buffer del comando) non partito")
            r.exit()
            return false
        }
        if (!m.echoCancelerActive) Log.w(tag, "AcousticEchoCanceler non disponibile: barge-in a rischio eco")
        routing = r; mic = m
        true
    }

    @SuppressLint("MissingPermission")
    override fun start(onPlaybackLevel: (Float) -> Unit): Boolean = synchronized(lock) {
        if (player != null) return true
        val captured = mic
        if (captured == null && !hasMicPermission()) return false

        // Ordine: prima il modo comms (AEC di piattaforma), poi player e record. Dopo capture()
        // modo comms e mic ci sono già: si aggiunge solo il player.
        val r = routing ?: newRouting().also { it.enter() }
        val p = TtsPlayer(LiveAudio.MODEL_SAMPLE_RATE, live = true).also { it.start() }
        // Ogni pezzo scritto sull'AudioTrack dice alla rotta che il modello suona: gli zeri del
        // microfono intanto sono l'AEC, non un muto di Android (DIAGNOSI-066.md sezione 4).
        // LiveDuck: Gemini abbassato mentre parla il navigatore (build glasses; altrove no-op)
        val q = PlaybackPump(LiveAudio.MODEL_SAMPLE_RATE, sink = { p.write(LiveDuck.apply(it)); r.notePlayback() }, onLevel = onPlaybackLevel)
            .also { it.start() }
        val m = captured ?: MicRecorder(live = true)
        if (captured == null && !startMic(r, m)) {
            Log.w(tag, "mic live non partito")
            q.stop(); p.stop(); r.exit()
            routing = null
            return false
        }
        if (captured == null && !m.echoCancelerActive) {
            Log.w(tag, "AcousticEchoCanceler non disponibile: barge-in a rischio eco")
        }
        routing = r; player = p; pump = q; mic = m
        true
    }

    private fun newRouting() = LiveAudioRouting(context, route(), onRouteHealth, onRouteEnter)

    /**
     * Registrazione subito dopo il modo comms e viva per tutta la live (fase 0, T3): sull'ingresso
     * preferito dalla rotta e con i frame filtrati da lei (silenzio invece del microfono del
     * telefono quando la rotta voluta è lo SCO degli occhiali).
     */
    @SuppressLint("MissingPermission")
    private fun startMic(r: LiveAudioRouting, m: MicRecorder): Boolean {
        m.preferredDevice = r.preferredInput()
        if (!m.start { f -> onMicFrame(r.filter(f)) }) return false
        r.attach(m)
        return true
    }

    override fun play(pcm: ShortArray) { pump?.offer(pcm) }

    override fun clear() {
        pump?.clear()
        player?.clear()
    }

    override fun stop() {
        synchronized(lock) {
            mic?.stop(); mic = null
            pump?.stop(); pump = null
            player?.stop(); player = null
            routing?.exit(); routing = null
        }
    }
}
