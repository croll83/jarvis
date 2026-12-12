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
import com.jarvis.voice.glasses.LensAutoOff
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.LensStatus
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.live.LocalLiveAudio
import com.jarvis.voice.mobile.ws.DialogTurn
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Occhiali Meta a livello di processo (build "glasses"), sul modello di WatchRelay:
 *  - un [controller] DEDICATO con device_id suo (config.glassesDeviceId) e device_type
 *    AndroidPhone (nessuna modifica all'orchestrator), offer con `device:"glasses"` e la VAD
 *    meno sensibile del watch (altoparlanti open ear vicini al microfono);
 *  - la [session] DAT con la lente: si apre a ogni ingresso (app, notifica, tile);
 *  - la lente è accesa solo quando c'è qualcosa da mostrare ([LensAutoOff]): stato del turno o
 *    della live e frasi del transcript; dopo un po' senza novità si spegne (removeDisplay, la
 *    sessione resta per il turno o la live in corso); a riposo la risposta finale resta qualche
 *    secondo, poi la sessione si chiude e gli occhiali tornano a Meta AI. Da sola la lente non si
 *    spegne mai (fase 0, T2/T2b);
 *  - ogni card ha il tasto "Chiudi", che chiude la live o il turno e la sessione.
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

    /** Quando la lente va accesa o spenta; tempi dalle impostazioni, letti a ogni decisione. */
    private val autoOff: LensAutoOff by lazy {
        LensAutoOff(config = { prefs.lensAutoOff }, clock = SystemClock::elapsedRealtime)
    }

    /** Sveglia il pilota della lente (card nuova, stato della sessione, scadenza): conflated. */
    private val lensKick = Channel<Unit>(Channel.CONFLATED)
    /** Ultimo stato visto: serve "turno o live in corso" quando la lente si spegne. */
    @Volatile private var busyNow = false
    private var offTimer: Job? = null
    private var lensTestJob: Job? = null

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
        offTimer?.cancel()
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
            autoOff.dismiss()   // niente risposta finale sulla lente: si è passati al telefono
            c.stopEverything()
            lensKick.trySend(Unit)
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
        autoOff.arm()
        Log.i(TAG, "ingresso occhiali $mode (idle=$idle)")
        if (mode == Mode.LIVE) c.requestLive() else c.onTap()
        return true
    }

    /** Come [start], ma se il service non c'è ancora parte appena arriva (app aperta dal tile). */
    fun startWhenAttached(mode: Mode) {
        if (start(mode)) return
        pendingStart = mode to SystemClock.elapsedRealtime()
    }

    /**
     * Tasto "Chiudi" sulla lente o "Chiudi" nell'app: live o turno chiusi, sessione DAT chiusa e
     * lente spenta, senza la risposta finale (riaccende solo il prossimo ingresso).
     */
    fun closeFromLens() {
        autoOff.dismiss()
        val c = controller
        when {
            c.liveHub.value -> c.endLiveSession()
            c.state.value != HeadState.IDLE -> c.stopEverything()
        }
        session.close()
        lensKick.trySend(Unit)
    }

    // ── onboarding: prova della lente ───────────────────────────────────────

    /**
     * Apre la sessione e manda la card di benvenuto. true = inviata (la conferma è dell'utente).
     * Dopo [LensAutoOff.TEST_CARD_MS] la lente si spegne anche senza risposta: da sola resterebbe accesa.
     */
    suspend fun testLens(): Boolean {
        lensTest = true
        autoOff.dismiss()   // la card di stato non deve riaccendere la lente dopo la prova
        lensTestJob?.cancel()
        lensTestJob = scope.launch {
            delay(LensAutoOff.TEST_CARD_MS)
            Log.i(TAG, "prova della lente: ${LensAutoOff.TEST_CARD_MS} ms, lente spenta")
            endLensTest()
        }
        return session.open() && session.show(LensStatus.welcome())
    }

    /** Fine della prova (conferma, uscita dal passo, scadenza): la lente si spegne. */
    fun endLensTest() {
        // Anche se è la scadenza stessa a chiamare: cancel() non interrompe il codice che segue
        lensTestJob?.cancel()
        lensTestJob = null
        if (!lensTest) return
        lensTest = false
        val c = controller
        if (!c.liveHub.value && c.state.value == HeadState.IDLE) session.close() else lensKick.trySend(Unit)
    }

    // ── lente ────────────────────────────────────────────────────────────────

    /** Card da mostrare e "turno o live in corso", dallo stato del controller. */
    private data class LensFrame(val card: LensCard?, val busy: Boolean)

    /**
     * Stato del controller tradotto in card ([LensStatus.content]). A riposo la card è la risposta
     * finale: l'ultima risposta dello storico arrivata durante il turno, oppure l'ultima frase della
     * live appena chiusa; niente risposta = niente card.
     */
    private fun frames(c: JarvisController): Flow<LensFrame> {
        var wasBusy = false
        var sawBusy = false
        var wasLive = false
        var mark: DialogTurn? = null
        return combine(c.state, c.liveHub, c.liveLine, c.statusMessage, c.history) { st, live, line, err, hist ->
            val busy = live || (st != HeadState.IDLE && st != HeadState.ERROR)
            if (busy && !wasBusy) {
                mark = hist.lastOrNull()
                wasLive = false
                sawBusy = true
            }
            if (live) wasLive = true
            wasBusy = busy
            val answer = when {
                busy || !sawBusy -> null
                wasLive -> line?.let { if (it.fromUser) "Tu: ${it.text}" else it.text }
                else -> hist.lastOrNull()?.takeIf { it !== mark }?.jarvis
            }
            LensFrame(LensStatus.content(st, live, line?.text, line?.fromUser == true, err, answer), busy)
        }
    }

    private fun startLoops() {
        loops.forEach { it.cancel() }
        val c = controller
        val s = session
        loops = listOf(
            scope.launch {
                frames(c).distinctUntilChanged().collect { f ->
                    busyNow = f.busy
                    autoOff.update(f.card, f.busy)
                    lensKick.trySend(Unit)
                }
            },
            scope.launch { s.status.collect { lensKick.trySend(Unit) } },
            scope.launch { driveLens(s) },
        )
    }

    /**
     * Pilota della lente: a ogni sveglia accende (open, 52 ms per la lente se la sessione c'è già)
     * e aggiorna la card, al più una ogni [MIN_SEND_INTERVAL_MS], oppure la spegne. Spenta con un
     * turno o una live in corso = removeDisplay e sessione aperta; a riposo = sessione chiusa.
     */
    private suspend fun driveLens(s: GlassesSession) {
        var shown: LensCard? = null
        while (true) {
            lensKick.receive()
            offTimer?.cancel()
            if (lensTest) continue
            val card = autoOff.current()
            if (s.status.value != GlassesSession.Status.READY) shown = null
            if (card != null) {
                when (s.status.value) {
                    GlassesSession.Status.CLOSED, GlassesSession.Status.LENS_OFF -> s.open()
                    else -> {}   // in apertura, in pausa, riaggancio, errore: si aspetta
                }
                if (s.status.value == GlassesSession.Status.READY && card != shown) {
                    if (s.show(card)) shown = card
                    delay(MIN_SEND_INTERVAL_MS)
                }
                autoOff.offAt()?.let { at ->
                    offTimer = scope.launch {
                        delay((at - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                        lensKick.trySend(Unit)
                    }
                }
            } else {
                shown = null
                lensOff(s)
            }
        }
    }

    private suspend fun lensOff(s: GlassesSession) {
        val st = s.status.value
        when {
            st == GlassesSession.Status.CLOSED || st == GlassesSession.Status.FAILED -> {}
            // Un ingresso ha appena aperto la sessione e il controller non è ancora partito:
            // si decide quando l'apertura finisce (il cambio di stato sveglia di nuovo il pilota)
            st == GlassesSession.Status.OPENING || st == GlassesSession.Status.WAITING_DEVICE -> {}
            busyNow -> if (st == GlassesSession.Status.READY || st == GlassesSession.Status.PAUSED) {
                Log.i(TAG, "niente di nuovo da mostrare: lente spenta, sessione aperta")
                s.releaseDisplay()
            }
            else -> {
                Log.i(TAG, "a riposo, niente da mostrare: sessione DAT chiusa")
                s.close()
            }
        }
    }
}
