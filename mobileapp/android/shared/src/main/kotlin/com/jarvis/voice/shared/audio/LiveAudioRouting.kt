package com.jarvis.voice.shared.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executor

/**
 * MODE_IN_COMMUNICATION per la durata di una sessione live (ingaggia l'AEC di piattaforma),
 * con ripristino del modo precedente all'uscita. Richiede MODIFY_AUDIO_SETTINGS.
 *
 * In MODE_IN_COMMUNICATION Android manda la voce alla capsula auricolare: se è quella la
 * destinazione, forziamo lo speaker integrato (vivavoce). Cuffie/BT restano come sono.
 *
 * [route] = [Route.BLUETOOTH_SCO]: Bluetooth HFP degli occhiali Meta, con ripiego sul vivavoce.
 * [route] = [Route.PHONE_SPEAKER]: sempre il vivavoce del telefono (occhiali con HFP spento).
 * Default [Route.DEFAULT]: comportamento di sempre (telefono, build standard), senza controlli.
 *
 * Con [Route.BLUETOOTH_SCO] e [Route.PHONE_SPEAKER] (solo gli occhiali, Android 12+) la rotta è
 * sorvegliata per tutta la live ([RouteGuard], fase 0 T3): listener su mode e dispositivo di
 * comunicazione, rotta e silenziamento della registrazione ([attach]) e un controllo ogni
 * [WATCH_TICK_MS]. Rotta persa con il microfono disponibile: setMode, setCommunicationDevice e
 * ingresso preferito della registrazione di nuovo (Android non lo fa); se non torna, vivavoce e
 * microfono del telefono fino alla fine della live. Registrazione silenziata: [onHealth] avvisa,
 * niente da rifare. Con lo
 * SCO voluto, i frame registrati dal microfono del telefono diventano silenzio ([filter]).
 */
class LiveAudioRouting(
    context: Context,
    private val route: Route = Route.DEFAULT,
    /** Stato della rotta sorvegliata, a ogni cambio (thread principale o chi chiama [enter]/[exit]). */
    private val onHealth: (RouteGuard.Health) -> Unit = {},
) {

    /** Destinazione preferita della voce in sessione live. */
    enum class Route {
        /** Come sempre: vivavoce se Android sceglierebbe la capsula, il resto invariato. */
        DEFAULT,

        /**
         * Dispositivo Bluetooth SCO (HFP, occhiali Meta) come communication device; senza SCO
         * disponibile il vivavoce del telefono, come [PHONE_SPEAKER], e lo SCO appena torna.
         *
         * Fase 0 (DAT-FASE0.md, seconda sessione): #210 non si riproduce (sessione e lente vive
         * 10 minuti con la rotta SCO), playback sentito negli occhiali, banda wideband 16 kHz.
         * La rotta si perde solo se Android toglie il microfono all'app (T3, niente servizio in
         * primo piano col tipo microphone): per questo il servizio col microfono è obbligatorio
         * e la rotta è sorvegliata. Mai startBluetoothSco(): la rinegoziazione SCO fa chiudere la
         * sessione agli occhiali.
         */
        BLUETOOTH_SCO,

        /**
         * Sempre lo speaker integrato, anche se Android ha già scelto un dispositivo SCO (con il
         * profilo "Chiamate" attivo, gli occhiali Meta lo diventano da soli in MODE_IN_COMMUNICATION).
         * È la rotta degli occhiali con l'HFP spento nelle impostazioni: voce e microfono restano
         * sul telefono.
         */
        PHONE_SPEAKER,
    }

    private val tag = "LiveAudioRouting"
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val lock = Any()
    private var prevMode: Int? = null
    private var prevSpeakerphone: Boolean? = null
    private var commDeviceSet = false

    // ── sorveglianza (solo occhiali, Android 12+) ───────────────────────────
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }
    @Volatile private var guard: RouteGuard? = null
    @Volatile private var recorder: MicRecorder? = null
    private var health = RouteGuard.Health.OK
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private var commListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private val tick = object : Runnable {
        override fun run() {
            evaluate("controllo")
            synchronized(lock) { if (guard != null) main.postDelayed(this, WATCH_TICK_MS) }
        }
    }

    private val watched: Boolean
        get() = route != Route.DEFAULT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    fun enter() {
        synchronized(lock) {
            if (prevMode != null) return
            prevMode = am.mode
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
                .onFailure { Log.w(tag, "setMode: ${it.message}") }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val onSco = route == Route.BLUETOOTH_SCO && enterSco()
                if (!onSco) {
                    val speakerOnly = route != Route.DEFAULT
                    val cur = am.communicationDevice
                    if (cur == null || cur.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                        (speakerOnly && cur.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                    ) {
                        setSpeaker()
                    }
                }
                if (watched) startWatch(fallback = route == Route.BLUETOOTH_SCO && !onSco)
            } else {
                @Suppress("DEPRECATION")
                if (route == Route.PHONE_SPEAKER || route == Route.BLUETOOTH_SCO ||
                    (!am.isWiredHeadsetOn && !am.isBluetoothScoOn)
                ) {
                    prevSpeakerphone = am.isSpeakerphoneOn
                    am.isSpeakerphoneOn = true
                }
            }
        }
    }

    /** [Route.BLUETOOTH_SCO]: true = communication device impostato sul primo SCO disponibile. */
    private fun enterSco(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val sco = scoOutput()
        if (sco == null) {
            Log.w(tag, "nessun dispositivo SCO disponibile: vivavoce del telefono")
            return false
        }
        commDeviceSet = runCatching { am.setCommunicationDevice(sco) }.getOrDefault(false)
        Log.i(tag, "communication device SCO ${sco.productName}: $commDeviceSet")
        return commDeviceSet
    }

    private fun scoOutput(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    private fun setSpeaker(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val spk = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: return false
        val ok = runCatching { am.setCommunicationDevice(spk) }.getOrDefault(false)
        if (ok) commDeviceSet = true
        return ok
    }

    /**
     * Ingresso da preferire per la registrazione della live: l'ingresso SCO degli occhiali con
     * [Route.BLUETOOTH_SCO] e lo SCO attivo, altrimenti null (sceglie Android). Dopo [enter].
     */
    fun preferredInput(): AudioDeviceInfo? {
        if (route != Route.BLUETOOTH_SCO || !commDeviceSet) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scoOutput() == null) return null
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    /**
     * Registrazione della live appena partita: la sorveglianza ne segue rotta e silenziamento.
     * No-op senza sorveglianza.
     */
    fun attach(mic: MicRecorder) {
        synchronized(lock) {
            if (guard == null) return
            recorder = mic
        }
        mic.observe(main) { evaluate("registrazione") }
        main.post { evaluate("registrazione avviata") }
    }

    /**
     * Frame del microfono prima dell'hub (thread del microfono): lo stesso frame, oppure silenzio
     * se la registrazione è sul microfono del telefono mentre la rotta voluta è lo SCO.
     */
    fun filter(frame: ByteArray): ByteArray {
        val g = guard ?: return frame
        return if (g.onFrame(RouteGuard.allZero(frame))) frame else ByteArray(frame.size)
    }

    private fun startWatch(fallback: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val g = RouteGuard(wantSco = route == Route.BLUETOOTH_SCO, clock = SystemClock::elapsedRealtime)
        if (fallback) g.startedOnFallback()
        guard = g
        health = if (fallback) RouteGuard.Health.NO_TARGET else RouteGuard.Health.OK
        val ml = AudioManager.OnModeChangedListener { m -> evaluate("mode $m") }
        val cl = AudioManager.OnCommunicationDeviceChangedListener { d -> evaluate("dispositivo ${d?.type}") }
        runCatching { am.addOnModeChangedListener(mainExecutor, ml) }.onSuccess { modeListener = ml }
            .onFailure { Log.w(tag, "listener del mode: ${it.message}") }
        runCatching { am.addOnCommunicationDeviceChangedListener(mainExecutor, cl) }.onSuccess { commListener = cl }
            .onFailure { Log.w(tag, "listener del dispositivo: ${it.message}") }
        main.postDelayed(tick, WATCH_TICK_MS)
        if (fallback) report(RouteGuard.Health.NO_TARGET)
    }

    private fun stopWatch() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        main.removeCallbacks(tick)
        modeListener?.let { runCatching { am.removeOnModeChangedListener(it) } }
        commListener?.let { runCatching { am.removeOnCommunicationDeviceChangedListener(it) } }
        modeListener = null
        commListener = null
        guard = null
        recorder = null
    }

    /** Legge lo stato, chiede al [RouteGuard] e rifà la rotta se serve. */
    private fun evaluate(why: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val changed: RouteGuard.Health?
        synchronized(lock) {
            val g = guard ?: return
            val wantSco = route == Route.BLUETOOTH_SCO
            val comm = am.communicationDevice
            val captureType = recorder?.routedDeviceType()
            val snap = RouteGuard.Snapshot(
                mode = am.mode,
                commOnTarget = comm?.type == if (wantSco) AudioDeviceInfo.TYPE_BLUETOOTH_SCO else AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                targetAvailable = !wantSco || scoOutput() != null,
                captureOnTarget = if (wantSco) captureType?.let { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } else null,
                clientSilenced = recorder?.clientSilenced() == true,
            )
            val d = g.evaluate(snap)
            when (d.action) {
                RouteGuard.Action.REAPPLY -> {
                    Log.w(tag, "rotta persa ($why): mode=${snap.mode} comm=${comm?.type} rec=$captureType, la rifaccio")
                    runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
                        .onFailure { Log.w(tag, "setMode: ${it.message}") }
                    val ok = if (wantSco) enterSco() else setSpeaker()
                    // Anche l'ingresso della registrazione: dopo una ricollegata l'id SCO è nuovo
                    if (wantSco && ok) preferredInput()?.let { recorder?.applyPreferredDevice(it) }
                    Log.i(tag, "rotta rifatta: mode=${am.mode} dispositivo=$ok")
                }
                RouteGuard.Action.FALLBACK_SPEAKER -> {
                    if (d.health == RouteGuard.Health.LOST) {
                        Log.w(tag, "rotta SCO non recuperata ($why): vivavoce e microfono del telefono fino alla fine della live")
                    } else {
                        Log.w(tag, "SCO non disponibile ($why): vivavoce del telefono")
                    }
                    setSpeaker()
                    if (wantSco) recorder?.applyPreferredDevice(null)
                }
                RouteGuard.Action.NONE -> {}
            }
            changed = if (d.health != health) d.health.also { health = it } else null
            if (changed != null) {
                Log.i(tag, "rotta: $changed ($why) mode=${snap.mode} comm=${comm?.type} rec=$captureType " +
                    "silenziata=${snap.clientSilenced} zeri=${g.zerosBlocked} inoltro=${d.forwardMic}")
            }
        }
        changed?.let { report(it) }
    }

    private fun report(h: RouteGuard.Health) {
        runCatching { onHealth(h) }.onFailure { Log.w(tag, "onHealth: ${it.message}") }
    }

    fun exit() {
        val wasUnhealthy: Boolean
        synchronized(lock) {
            val mode = prevMode ?: return
            wasUnhealthy = guard != null && health != RouteGuard.Health.OK
            stopWatch()
            health = RouteGuard.Health.OK
            if (commDeviceSet && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am.clearCommunicationDevice() }
            }
            commDeviceSet = false
            @Suppress("DEPRECATION")
            prevSpeakerphone?.let { am.isSpeakerphoneOn = it }
            prevSpeakerphone = null
            runCatching { am.mode = mode }
            prevMode = null
        }
        if (wasUnhealthy) report(RouteGuard.Health.OK)
    }

    companion object {
        /** Controllo periodico della rotta, oltre ai listener (il silenziamento non sempre li fa scattare). */
        const val WATCH_TICK_MS = 1_000L
    }
}
