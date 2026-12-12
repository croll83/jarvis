package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.glasses.GlassesCamera
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.LensStatus
import com.jarvis.voice.glasses.LensWake
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.live.LocalLiveAudio
import com.jarvis.voice.mobile.ws.JarvisController
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.audio.LiveAudioRouting
import com.jarvis.voice.shared.audio.MicRecorder
import com.jarvis.voice.shared.hub.HubLiveStart
import com.jarvis.voice.shared.protocol.EndReason
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Occhiali Meta a livello di processo (build "glasses"), sul modello di WatchRelay:
 *  - un [controller] DEDICATO con device_id suo (config.glassesDeviceId) e device_type
 *    AndroidPhone (nessuna modifica all'orchestrator), offer con `device:"glasses"` e la VAD
 *    meno sensibile del watch (altoparlanti open ear vicini al microfono);
 *  - la [session] DAT con la lente: si apre a ogni ingresso (app, notifica, tile) e si chiude
 *    da sola dopo [LENS_IDLE_CLOSE_MS] a riposo, così gli occhiali tornano a Meta AI;
 *  - la card di stato sulla lente segue il controller (ascolto, penso, parlo, live), con il
 *    tasto "Chiudi" che chiude la live o il turno e la sessione.
 *
 * Audio: per ora quello del telefono (mic del telefono, voce sul Bluetooth che Android sceglie).
 * L'HFP degli occhiali è un hook spento ([GlassesPrefs.hfpRoute], TODO fase 0).
 */
object GlassesLink {
    private const val TAG = "GlassesLink"

    /** Ingresso: turno classico (come il tap) o sessione live (live_start esplicito). */
    enum class Mode { TURN, LIVE }

    /** Ogni sendContent ridisegna tutta la lente: al più uno ogni tanto (~1 al secondo). */
    const val MIN_SEND_INTERVAL_MS = 1_000L
    /** A riposo (niente turno, niente live) la sessione DAT si chiude dopo questo tempo. */
    const val LENS_IDLE_CLOSE_MS = 15_000L
    /** Un ingresso arrivato prima del service (app appena aperta dal tile) vale per questo tempo. */
    private const val PENDING_START_TTL_MS = 15_000L

    private lateinit var appCtx: Context
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "coroutine: ${e.message}") }
    )

    val prefs: GlassesPrefs by lazy { GlassesPrefs(appCtx) }

    /** Controller degli occhiali, separato da quello del telefono e da quello del watch. */
    val controller: JarvisController by lazy {
        val cfg = JarvisRuntime.config
        JarvisController(cfg, deviceIdOverride = cfg.glassesDeviceId).also {
            it.liveDevice = HubLiveStart.DEVICE_GLASSES
            it.liveVadOverride = HubLiveStart.SPEAKER_NEAR_MIC_VAD
        }
    }

    val session: GlassesSession by lazy { GlassesSession(scope).also { it.onCloseTapped = ::closeFromLens } }

    private val mic = MicRecorder()
    private var liveAudio: LocalLiveAudio? = null
    private var loops: List<Job> = emptyList()

    private val _attached = MutableStateFlow(false)
    /** true con il foreground service vivo: solo allora gli occhiali possono usare il microfono. */
    val attached: StateFlow<Boolean> = _attached.asStateFlow()

    @Volatile private var pendingStart: Pair<Mode, Long>? = null
    /** Card di prova dell'onboarding sulla lente: la card di stato e la chiusura a riposo aspettano. */
    @Volatile private var lensTest = false

    /** Idempotente. Il DAT parte solo con BLUETOOTH_CONNECT già concesso (si riprova dopo). */
    fun init(context: Context) {
        if (!::appCtx.isInitialized) {
            appCtx = context.applicationContext
            JarvisRuntime.init(appCtx)
        }
        GlassesSdk.init(appCtx)
    }

    // ── foreground service ───────────────────────────────────────────────────

    fun attach(service: LifecycleService) {
        init(service)
        val c = controller
        c.relayMode = false
        // Turno classico: stesso MicRecorder del telefono (FGS microphone già avviato)
        c.onLocalMicStart = { if (hasMic()) mic.start { f -> c.feedMicFrame(f) } }
        c.onLocalMicStop = { mic.stop() }
        // Live: pattern VoIP del telefono, rotta scelta a ogni apertura (hook HFP, default spento).
        // Spento = vivavoce forzato: con "Chiamate" attivo Android sceglierebbe da solo lo SCO degli occhiali.
        val la = LocalLiveAudio(service, route = {
            if (prefs.hfpRoute) LiveAudioRouting.Route.BLUETOOTH_SCO else LiveAudioRouting.Route.PHONE_SPEAKER
        }) { f -> c.feedMicFrame(f) }
        liveAudio = la
        c.liveAudio = la
        // Fotocamera: hook (fase 2). Senza provider l'hub riceve no_video.
        c.snapshotProvider = if (GlassesCamera.IMPLEMENTED) { fresh -> GlassesCamera.snapshot(fresh) } else null
        _attached.value = true
        startLoops()
        pendingStart?.let { (mode, at) ->
            pendingStart = null
            if (SystemClock.elapsedRealtime() - at < PENDING_START_TTL_MS) start(mode)
        }
    }

    fun detach() {
        _attached.value = false
        loops.forEach { it.cancel() }
        loops = emptyList()
        val c = controller
        if (c.liveAudio === liveAudio) {
            c.abortLiveSession(EndReason.ERROR)
            c.liveAudio = null
        }
        liveAudio?.stop()
        liveAudio = null
        mic.stop()
        c.onLocalMicStart = null
        c.onLocalMicStop = null
        c.snapshotProvider = null
        session.close()
    }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ── ingressi ─────────────────────────────────────────────────────────────

    /**
     * Il telefono sta per avviare un turno o una live: un turno o una live degli occhiali in corso
     * si chiude (simmetrico a [start]). Due live insieme aprirebbero due LiveAudioRouting e il primo
     * exit() riporterebbe la modalità audio a NORMAL sotto l'altra, senza AEC.
     */
    fun stopForPhone() {
        if (!_attached.value) return
        val c = controller
        if (c.liveHub.value || (c.state.value != HeadState.IDLE && c.state.value != HeadState.ERROR)) {
            Log.i(TAG, "turno del telefono: chiudo quello degli occhiali")
            c.stopEverything()
        }
    }

    /**
     * Avvia un turno o una live dagli occhiali (bottone, notifica, tile). Se c'è già un turno o
     * una live, vale come un tap (la chiude o la fa avanzare). false = service non attivo.
     */
    fun start(mode: Mode): Boolean {
        if (!_attached.value) return false
        val c = controller
        val idle = !c.liveHub.value && (c.state.value == HeadState.IDLE || c.state.value == HeadState.ERROR)
        if (idle) {
            // Un solo microfono: un turno o una live del telefono in corso si chiude
            val phone = JarvisRuntime.controller
            if (phone.liveHub.value || phone.state.value != HeadState.IDLE) phone.stopEverything()
            // La lente si apre in parallelo: il turno non la aspetta (1-3 s), e senza lente
            // (occhiali spenti, non registrati) il turno funziona lo stesso.
            scope.launch { session.open() }
        }
        Log.i(TAG, "ingresso occhiali $mode (idle=$idle)")
        if (mode == Mode.LIVE) c.requestLive() else c.onTap()
        return true
    }

    /** Come [start], ma se il service non c'è ancora parte appena arriva (app aperta dal tile). */
    fun startWhenAttached(mode: Mode) {
        if (start(mode)) return
        pendingStart = mode to SystemClock.elapsedRealtime()
    }

    /** Tasto "Chiudi" sulla lente o "Chiudi" nell'app: live o turno chiusi, sessione DAT chiusa. */
    fun closeFromLens() {
        val c = controller
        when {
            c.liveHub.value -> c.endLiveSession()
            c.state.value != HeadState.IDLE -> c.stopEverything()
        }
        session.close()
    }

    // ── onboarding: prova della lente ───────────────────────────────────────

    /** Apre la sessione e manda la card di benvenuto. true = inviata (la conferma è dell'utente). */
    suspend fun testLens(): Boolean {
        lensTest = true
        return session.open() && session.show(LensStatus.welcome())
    }

    fun endLensTest() {
        lensTest = false
        val c = controller
        if (!c.liveHub.value && c.state.value == HeadState.IDLE) session.close()
    }

    // ── lente ────────────────────────────────────────────────────────────────

    private fun startLoops() {
        loops.forEach { it.cancel() }
        val c = controller
        val s = session
        val cards = combine(c.state, c.liveHub, c.liveLine, c.statusMessage) { st, live, line, err ->
            LensStatus.card(st, live, line?.text, line?.fromUser == true, err)
        }
        loops = listOf(
            // Card di stato a ogni cambio, al più una ogni MIN_SEND_INTERVAL_MS (conflate tiene l'ultima)
            scope.launch {
                combine(cards, s.status) { card, st -> card to st }
                    .distinctUntilChanged()
                    .conflate()
                    .collect { (card, st) ->
                        if (st == GlassesSession.Status.READY && !lensTest) {
                            s.show(card)
                            delay(MIN_SEND_INTERVAL_MS)
                        }
                    }
            },
            // A riposo la sessione si chiude: la lente e il touchpad tornano a Meta AI
            scope.launch {
                combine(c.state, c.liveHub, s.status) { st, live, ss ->
                    st == HeadState.IDLE && !live &&
                        (ss == GlassesSession.Status.READY || ss == GlassesSession.Status.PAUSED)
                }.distinctUntilChanged().collectLatest { idle ->
                    if (!idle) return@collectLatest
                    delay(LENS_IDLE_CLOSE_MS)
                    if (!lensTest) {
                        Log.i(TAG, "a riposo da ${LENS_IDLE_CLOSE_MS} ms: sessione DAT chiusa")
                        s.close()
                    }
                }
            },
            // Hook keep-alive della lente (TODO fase 0): reinvio periodico dell'ultima card
            scope.launch {
                s.status.collectLatest { st ->
                    if (st != GlassesSession.Status.READY) return@collectLatest
                    val w = prefs.lensWake
                    if (w is LensWake.KeepAlive) {
                        while (true) {
                            delay(w.seconds * 1_000L)
                            s.resend()
                        }
                    }
                }
            },
        )
    }
}
