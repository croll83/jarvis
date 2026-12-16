package com.jarvis.voice.mobile.glasses.nav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.shared.audio.LiveAudioRouting
import com.jarvis.voice.shared.audio.LiveDuck

/** Volume della voce del navigatore (`AudioGuidanceSettings.VolumeLevel`). */
enum class NavVoiceVolume { LOW, NORMAL, HIGH }

/** Impostazioni della voce da passare all'SDK (`setAudioGuidanceSettings`, dalla 7.8.0). */
data class NavVoiceSettings(
    /** Istruzioni e avvisi a voce; false = solo vibrazione (o niente). */
    val voice: Boolean,
    val vibration: Boolean,
    /** `BLUETOOTH_AUDIO`: voce sul Bluetooth se c'è (DESIGN 1.6: acceso, M7 confronta). */
    val bluetoothAudio: Boolean,
    val volume: NavVoiceVolume = NavVoiceVolume.NORMAL,
)

/** Contesto da cui si sceglie la voce (tabella di DESIGN 1.6). */
data class NavVoiceContext(
    val travelMode: NavTravelMode,
    /** Telefonata (squillo, chiamata, VoIP di un'altra app). */
    val phoneCall: Boolean,
    /** Occhiali collegati e aperti: la voce arriva lì. */
    val glassesAvailable: Boolean,
    val bluetoothAudio: Boolean,
    val voiceDuringCalls: Boolean,
    /** null = automatica: accesa in auto, spenta a piedi e in bici (telefono in tasca). */
    val phoneVoiceWithoutGlasses: Boolean?,
)

/**
 * Logica pura della voce del navigatore (DESIGN-navigazione.md, 1.6; compito 9).
 *
 * - [settingsFor]: impostazioni per contesto. Durante una live nessun cambio: la precedenza la
 *   danno l'abbassamento di Gemini e, se chiesto, il muto del microfono ([NavVoiceTracker]).
 * - [isPhoneCall]: squillo o chiamata dal mode audio; `IN_COMMUNICATION` conta come chiamata solo
 *   se non è la nostra live (WhatsApp e simili non si distinguono dal solo mode, verifica 14/12).
 */
object NavVoicePolicy {

    fun settingsFor(c: NavVoiceContext): NavVoiceSettings {
        val voice = when {
            c.phoneCall -> c.voiceDuringCalls
            !c.glassesAvailable -> c.phoneVoiceWithoutGlasses ?: (c.travelMode == NavTravelMode.DRIVING)
            else -> true
        }
        return NavVoiceSettings(voice = voice, vibration = true, bluetoothAudio = c.bluetoothAudio)
    }

    // AudioManager.MODE_* (costanti pubbliche di Android)
    private const val MODE_RINGTONE = 1
    private const val MODE_IN_CALL = 2
    private const val MODE_IN_COMMUNICATION = 3
    private const val MODE_CALL_SCREENING = 4
    private const val MODE_CALL_REDIRECT = 5
    private const val MODE_COMMUNICATION_REDIRECT = 6

    fun isPhoneCall(mode: Int, ourLive: Boolean): Boolean = when (mode) {
        MODE_RINGTONE, MODE_IN_CALL, MODE_CALL_SCREENING, MODE_CALL_REDIRECT, MODE_COMMUNICATION_REDIRECT -> true
        MODE_IN_COMMUNICATION -> !ourLive
        else -> false
    }
}

/**
 * Inizio e fine di ogni istruzione del navigatore dai player attivi con uso
 * `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` (bytecode 7.9.1: `MediaPlayer` nel nostro processo).
 * Precedenza nella live: abbassamento (e muto, se chiesto) dall'inizio fino a [tailMs] dopo la
 * fine. Logica pura: il tempo arriva da fuori.
 */
class NavVoiceTracker(private val tailMs: Long = TAIL_MS) {

    sealed interface Event {
        /** Istruzione numero [index] (da 1) iniziata. */
        data class Started(val index: Int) : Event
        /** Istruzione numero [index] finita dopo [durationMs]. */
        data class Ended(val index: Int, val durationMs: Long) : Event
    }

    var speaking = false
        private set
    /** Istruzioni iniziate dall'avvio. */
    var count = 0
        private set
    /** Durata dell'ultima istruzione finita, ms. */
    var lastDurationMs = 0L
        private set
    private var startedAt = 0L
    private var endedAt = Long.MIN_VALUE

    /** Nuovo stato dei player (callback dei player o controllo). null = niente di nuovo. */
    fun onSpeaking(now: Boolean, nowMs: Long): Event? {
        if (now == speaking) return null
        speaking = now
        return if (now) {
            count++
            startedAt = nowMs
            Event.Started(count)
        } else {
            endedAt = nowMs
            lastDurationMs = nowMs - startedAt
            Event.Ended(count, lastDurationMs)
        }
    }

    /** Precedenza attiva: istruzione in corso o finita da meno di [tailMs]. */
    fun priority(nowMs: Long): Boolean = speaking || (endedAt != Long.MIN_VALUE && nowMs - endedAt < tailMs)

    /** Quando finisce la coda dell'ultima istruzione (null se parla o non ha mai parlato). */
    fun releaseAtMs(): Long? = if (speaking || endedAt == Long.MIN_VALUE) null else endedAt + tailMs

    fun reset() {
        speaking = false
        count = 0
        lastDurationMs = 0L
        endedAt = Long.MIN_VALUE
    }

    companion object {
        /** Coda dopo l'istruzione (DESIGN 1.6: "più 300 ms"). */
        const val TAIL_MS = 300L
    }
}

/**
 * Voce del navigatore sul telefono (compito 9): sceglie le impostazioni dell'SDK per contesto e
 * dà la precedenza al navigatore dentro la live (Gemini abbassato di [LiveDuck.DEFAULT_DUCK_DB],
 * microfono verso l'hub muto solo con [NavPrefs.muteMicDuringGuidance]). Nel log inizio e fine
 * di ogni istruzione, con la live accesa o no e dove esce l'audio (misura I5 e M7).
 *
 * Vive solo durante la guida: [start] a startGuidance, [stop] alla fine. Tutto sul thread
 * principale. [apply] = `Navigator.setAudioGuidanceSettings` (dal motore).
 */
class NavAudioPolicy(
    context: Context,
    private val prefs: NavPrefs,
    private val apply: (NavVoiceSettings) -> Unit,
) {
    private val app = context.applicationContext
    private val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val tracker = NavVoiceTracker()
    private var mode = NavTravelMode.DRIVING
    private var applied: NavVoiceSettings? = null
    private var running = false

    /** Istruzioni iniziate in questa guida (NavMetrics). */
    val instructions: Int get() = tracker.count
    val lastInstructionMs: Long get() = tracker.lastDurationMs

    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            onPlayers(configs.orEmpty())
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            refresh()
            main.postDelayed(this, CONTEXT_TICK_MS)
        }
    }

    private val release = Runnable { updatePriority() }

    fun start(travelMode: NavTravelMode) {
        mode = travelMode
        if (running) {
            refresh()
            return
        }
        running = true
        tracker.reset()
        applied = null
        runCatching { am.registerAudioPlaybackCallback(playback, main) }
            .onFailure { Log.w(TAG, "callback dei player non registrata: ${it.javaClass.simpleName}") }
        // Un'istruzione già in corso alla registrazione (raro): la si vede subito
        runCatching { onPlayers(am.activePlaybackConfigurations) }
        refresh()
        main.postDelayed(tick, CONTEXT_TICK_MS)
    }

    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacks(tick)
        main.removeCallbacks(release)
        runCatching { am.unregisterAudioPlaybackCallback(playback) }
        LiveDuck.reset()
        NavLog.i(TAG, "voce del navigatore: ${tracker.count} istruzioni in questa guida")
        tracker.reset()
        applied = null
    }

    /** Contesto cambiato (preferenze cambiate nelle impostazioni, occhiali, chiamata): rifà le impostazioni. */
    fun refresh() {
        if (!running) return
        val live = liveOpen()
        val g = GlassesSdk.firstGlasses()
        val ctx = NavVoiceContext(
            travelMode = mode,
            phoneCall = NavVoicePolicy.isPhoneCall(am.mode, ourLive = live),
            glassesAvailable = g != null && g.connected && g.hingeOpen != false,
            bluetoothAudio = prefs.bluetoothAudio,
            voiceDuringCalls = prefs.voiceDuringCalls,
            phoneVoiceWithoutGlasses = prefs.phoneVoiceWithoutGlasses,
        )
        val s = NavVoicePolicy.settingsFor(ctx)
        if (s == applied) return
        applied = s
        NavLog.i(TAG, "voce del navigatore: voce=${s.voice} vibrazione=${s.vibration} bt=${s.bluetoothAudio} " +
            "(chiamata=${ctx.phoneCall} occhiali=${ctx.glassesAvailable} live=$live modo=$mode)")
        runCatching { apply(s) }.onFailure { Log.w(TAG, "impostazioni della voce non applicate: ${it.message}") }
    }

    private fun onPlayers(configs: List<AudioPlaybackConfiguration>) {
        if (!running) return
        // Ad app pubbliche Android passa solo i player attivi (attributi visibili, identità no).
        // Limite noto: la voce di un altro navigatore (Google Maps, Waze) ha lo stesso uso e qui
        // conta come la nostra (abbassa Gemini, istruzioni in più). Il policy vive solo durante la
        // nostra guida; "player" nel log dice quanti erano, più di uno = probabile altro navigatore.
        val guidance = configs.filter { it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE }
        val now = SystemClock.elapsedRealtime()
        when (val e = tracker.onSpeaking(guidance.isNotEmpty(), now)) {
            is NavVoiceTracker.Event.Started -> {
                // getAudioDeviceInfo dalla 31 (deprecato nella 36 ma ancora valido): solo per il log
                @Suppress("DEPRECATION")
                val out = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) guidance.firstOrNull()?.audioDeviceInfo?.type else null
                NavLog.i(TAG, "istruzione ${e.index} iniziata: player=${guidance.size} live=${liveOpen()} uscita=${LiveAudioRouting.deviceName(out)} " +
                    "mode=${LiveAudioRouting.modeName(am.mode)}")
            }
            is NavVoiceTracker.Event.Ended -> NavLog.i(TAG, "istruzione ${e.index} finita dopo ${e.durationMs} ms")
            null -> {}
        }
        updatePriority()
    }

    /** Abbassamento e muto secondo il tracker; programma il ritorno alla fine della coda. */
    private fun updatePriority() {
        val now = SystemClock.elapsedRealtime()
        val on = running && tracker.priority(now)
        LiveDuck.duck(on)
        LiveDuck.micMuted = on && prefs.muteMicDuringGuidance
        main.removeCallbacks(release)
        tracker.releaseAtMs()?.let { at -> if (at > now) main.postDelayed(release, at - now + 5) }
    }

    private fun liveOpen(): Boolean =
        runCatching { GlassesLink.controller.liveHub.value }.getOrDefault(false) ||
            runCatching { JarvisRuntime.controller.liveHub.value }.getOrDefault(false)

    companion object {
        private const val TAG = "JarvisNavVoice"
        /** Controllo del contesto (chiamata, occhiali, live): niente listener per tutti, basta così. */
        const val CONTEXT_TICK_MS = 2_000L
    }
}
