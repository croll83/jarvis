package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.glasses.GlassesCamera
import com.jarvis.voice.glasses.GlassesControls
import com.jarvis.voice.glasses.GlassesInput
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.InputsStatus
import com.jarvis.voice.glasses.LensAutoOff
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.LensFrames
import com.jarvis.voice.glasses.LensIcon
import com.jarvis.voice.glasses.LensPolicy
import com.jarvis.voice.glasses.LensStatus
import com.jarvis.voice.glasses.SelectDedupe
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.live.LocalLiveAudio
import com.jarvis.voice.mobile.ws.JarvisController
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.audio.LiveAudioRouting
import com.jarvis.voice.shared.audio.MicRecorder
import com.jarvis.voice.shared.audio.RouteGuard
import com.jarvis.voice.shared.hub.HubLiveStart
import com.jarvis.voice.shared.protocol.EndReason
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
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
 *    della live e frasi del transcript; dopo un po' senza novità si spegne; a riposo la risposta
 *    finale resta qualche secondo. Spenta = sessione chiusa e occhiali di nuovo a Meta AI (la
 *    riapertura costa circa 190 ms); solo se fotocamera o HFP usano la sessione si toglie il solo
 *    Display ([LensPolicy]). Da sola la lente non si spegne mai (fase 0, T2/T2b);
 *  - ogni card ha il tasto "Chiudi", che chiude la live o il turno e la sessione.
 *  - comandi degli occhiali ([GlassesPrefs.glassesControls], capability Inputs, Beta), vedi
 *    [GlassesControls]: tasto di cattura = guarda (senza fotocamera: avviso in live, live normale
 *    a riposo), doppio tocco o pinch = azione della card, swipe su e giù = scorri, swipe laterale =
 *    nascondi; tap singolo (pausa di sistema) = microfono della live muto finché non si riprende;
 *    tocco prolungato (sessione chiusa dagli occhiali) = live o turno chiusi invece del riaggancio.
 *    Con i comandi attivi la sessione resta aperta per tutta la live (a lente spenta resta solo
 *    Inputs) e si chiude a live finita. Senza Inputs (negata, non disponibile) tutto come nella
 *    0.5.0: tasto "Chiudi" e comandi del telefono.
 *
 * Audio della live: microfono e voce sull'HFP degli occhiali ([GlassesPrefs.hfpRoute], acceso di
 * default dalla fase 0), con ripiego sul vivavoce del telefono; la rotta è sorvegliata da
 * [LiveAudioRouting] e un problema (microfono bloccato da Android, audio degli occhiali perso)
 * finisce in [audioWarning] e sulla lente. Ogni turno o live chiede il foreground service con il
 * microfono ([micArmed]): senza, Android silenzia la registrazione a telefono bloccato (T3); un
 * ingresso che lo trova disarmato non parte (dalla lente propone la notifica "tocca per avviare").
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

    val session: GlassesSession by lazy {
        GlassesSession(scope).also {
            it.onCloseTapped = ::onCardButton
            it.inputsWanted = { prefs.glassesControls }
            it.wearerCloseEnabled = { prefs.glassesControls }
            it.onEndedByWearer = ::onEndedByWearer
            // Sul collector del DAT: solo accodare (il buffer degli eventi del DAT è di 64)
            it.onInput = { input -> if (_attached.value) inputQueue.trySend(input) }
        }
    }

    /** Comandi degli occhiali in arrivo, eseguiti in ordine da un loop solo. */
    private val inputQueue = Channel<GlassesInput>(64, BufferOverflow.DROP_OLDEST)
    /** Doppio tocco e tasto "Chiudi" della card per lo stesso gesto: se ne esegue uno. */
    private val selectDedupe = SelectDedupe(SystemClock::elapsedRealtime)
    @Volatile private var lastCaptureAt = 0L
    /** Avviso temporaneo nel meta della card ("Fotocamera non ancora collegata") e sua scadenza. */
    @Volatile private var notice: Pair<String, Long>? = null
    /** Pagina della card sulla lente (Nav su e giù), azzerata a ogni novità. */
    @Volatile private var pageIndex = 0

    private val _audioWarning = MutableStateFlow<String?>(null)
    /**
     * Problema dell'audio della live in corso (microfono bloccato da Android, audio degli occhiali
     * perso, occhiali non collegati per l'audio), null = tutto a posto. Da [LiveAudioRouting].
     */
    val audioWarning: StateFlow<String?> = _audioWarning.asStateFlow()
    /** Card d'avviso sulla lente (problema dell'audio) e sua scadenza: passa davanti alla card di stato. */
    @Volatile private var alert: Pair<LensCard, Long>? = null

    private val _micMuted = MutableStateFlow(false)
    /** Live in pausa dagli occhiali (tap singolo): microfono muto verso l'hub. */
    val micMuted: StateFlow<Boolean> = _micMuted.asStateFlow()

    /** Quando la lente va accesa o spenta; tempi dalle impostazioni, letti a ogni decisione. */
    private val autoOff: LensAutoOff by lazy {
        LensAutoOff(config = { prefs.lensAutoOff }, clock = SystemClock::elapsedRealtime)
    }

    /** Stato del controller in card; un errore a riposo conta per il tempo della risposta finale. */
    private val lensFrames: LensFrames by lazy {
        LensFrames(clock = SystemClock::elapsedRealtime, errorWindowMs = { prefs.lensAutoOff.afterTurnMs })
    }

    /** Pausa minima prima di riprovare ad aprire dopo un'apertura fallita (e solo con una card nuova). */
    private const val FAILED_RETRY_MS = 3_000L
    /** Quanto resta l'avviso del tasto di cattura nel meta della card. */
    private const val NOTICE_MS = 4_000L
    /** Quanto resta sulla lente la card d'avviso di un problema dell'audio. */
    private const val ALERT_MS = 8_000L
    private const val TAP_PHONE_NOTICE = "Tocca la notifica sul telefono"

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

    private val _micArmed = MutableStateFlow(false)
    /**
     * Il foreground service ha il tipo microphone: solo allora un ingresso a telefono bloccato
     * registra davvero. false dopo un riavvio da background (Android 14+); torna true alla prima
     * apertura dell'app ([com.jarvis.voice.mobile.service.JarvisForegroundService.rearm]).
     */
    val micArmed: StateFlow<Boolean> = _micArmed.asStateFlow()

    fun setMicArmed(armed: Boolean) {
        _micArmed.value = armed
        // Riarmo dall'app (o dal tocco di una notifica): l'ingresso in attesa parte adesso
        if (armed) consumePendingStart()
    }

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
        // Live: pattern VoIP, rotta scelta a ogni apertura: HFP degli occhiali (default) o, spento,
        // vivavoce forzato (con "Chiamate" attivo Android sceglierebbe da solo lo SCO degli occhiali).
        val la = LocalLiveAudio(
            service,
            route = { if (prefs.hfpRoute) LiveAudioRouting.Route.BLUETOOTH_SCO else LiveAudioRouting.Route.PHONE_SPEAKER },
            onRouteHealth = ::onRouteHealth,
        ) { f -> c.feedMicFrame(f) }
        liveAudio = la
        c.liveAudio = la
        // Fotocamera: hook (fase 2). Senza provider l'hub riceve no_video.
        c.snapshotProvider = if (GlassesCamera.IMPLEMENTED) { fresh -> GlassesCamera.snapshot(fresh) } else null
        // Comandi arrivati prima (o rimasti da un service precedente) non valgono più
        while (inputQueue.tryReceive().isSuccess) Unit
        _attached.value = true
        startLoops()
        consumePendingStart()
    }

    /** Ingresso in attesa del service col microfono (dal tile o dalla home): parte adesso se c'è tutto. */
    private fun consumePendingStart() {
        if (!_attached.value || !_micArmed.value) return
        val (mode, at) = pendingStart ?: return
        pendingStart = null
        if (SystemClock.elapsedRealtime() - at < PENDING_START_TTL_MS) start(mode)
    }

    fun detach() {
        _attached.value = false
        loops.forEach { it.cancel() }
        loops = emptyList()
        offTimer?.cancel()
        notice = null
        val c = controller
        c.liveMicMuted = false
        _micMuted.value = false
        _audioWarning.value = null
        alert = null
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
     * Avvia un turno o una live dagli occhiali (bottone, notifica, tile, telecomando, tasto di
     * cattura). Se c'è già un turno o una live, vale come un tap (la chiude o la fa avanzare).
     * false = service non attivo, oppure service senza il tipo microphone: un turno o una live
     * nuovi non partono, perché a telefono bloccato Android silenzierebbe la registrazione e dopo
     * 6-12 s toglierebbe la rotta HFP (fase 0, T3). [askTapIfNoMic] = in quel caso mostra la
     * notifica "tocca per avviare", il cui tocco dà il microfono anche da bloccato (T6b).
     */
    fun start(mode: Mode, askTapIfNoMic: Boolean = false): Boolean {
        // Il controller solo con il service attaccato (cioè con JarvisRuntime già pronto)
        val noMic = when {
            !_attached.value -> "service non attivo"
            !isBusy() && !_micArmed.value -> "service senza microfono"
            else -> null
        }
        if (noMic != null) {
            Log.w(TAG, "ingresso occhiali $mode non avviato: $noMic")
            if (askTapIfNoMic && ::appCtx.isInitialized) GlassesActions.notifyTapToStart(appCtx, mode)
            return false
        }
        val c = controller
        val idle = !isBusy()
        if (idle) {
            // Un solo microfono: un turno o una live del telefono in corso si chiude
            val phone = JarvisRuntime.controller
            if (phone.liveHub.value || phone.state.value != HeadState.IDLE) phone.stopEverything()
            // La lente si apre in parallelo: il turno non la aspetta (1-3 s), e senza lente
            // (occhiali spenti, non registrati) il turno funziona lo stesso.
            scope.launch { session.open() }
        }
        autoOff.arm()
        lensFrames.userInput()
        Log.i(TAG, "ingresso occhiali $mode (idle=$idle)")
        if (mode == Mode.LIVE) c.requestLive() else c.onTap()
        return true
    }

    /** Turno o live degli occhiali in corso (un ingresso adesso varrebbe come un tap). */
    fun isBusy(): Boolean {
        val c = controller
        return c.liveHub.value || (c.state.value != HeadState.IDLE && c.state.value != HeadState.ERROR)
    }

    /**
     * Come [start], ma se il service non c'è ancora, o non ha ancora il microfono, parte appena
     * arriva con il microfono (app aperta dal tile, pulsanti della home durante il riarmo).
     */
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

    /** Tasto "Chiudi" della card sulla lente (onClick del Display). */
    private fun onCardButton() {
        if (!selectDedupe.accept(SelectDedupe.Kind.CLICK)) {
            Log.i(TAG, "tasto della card subito dopo un Select: già eseguito")
            return
        }
        closeFromLens()
    }

    /** Sessione chiusa dagli occhiali (tocco prolungato, "Hey Meta"): live o turno chiusi. */
    private fun onEndedByWearer() {
        Log.i(TAG, "sessione chiusa dagli occhiali: chiudo live o turno senza riaggancio")
        closeFromLens()
    }

    // ── comandi degli occhiali (Inputs) ─────────────────────────────────────

    /** Interruttore "Usa i comandi degli occhiali": vale subito sulla sessione aperta. */
    fun setGlassesControls(enabled: Boolean) {
        prefs.glassesControls = enabled
        session.refreshInputs()
        if (!enabled && _micMuted.value) {
            controller.liveMicMuted = false
            _micMuted.value = false
        }
    }

    private fun handleInput(input: GlassesInput) {
        if (input is GlassesInput.Drag) return   // ignorato (e non chiesto): niente log per campione
        if (!prefs.glassesControls) {
            Log.i(TAG, "comando occhiali $input ignorato: comandi spenti nelle impostazioni")
            return
        }
        val c = controller
        val action = GlassesControls.decide(input, c.liveHub.value, c.state.value)
        // Dedup solo per un Select che fa qualcosa: uno a vuoto (CONNECTING) non deve scartare
        // un vero tocco su "Chiudi" subito dopo
        if (input is GlassesInput.Select && action != GlassesControls.Action.NONE &&
            !selectDedupe.accept(SelectDedupe.Kind.SELECT)
        ) {
            Log.i(TAG, "Select subito dopo il tasto della card: già eseguito")
            return
        }
        Log.i(TAG, "comando occhiali $input: $action")
        when (action) {
            GlassesControls.Action.NO_CAMERA -> if (captureDebounced()) showNotice(GlassesControls.NO_CAMERA_NOTICE)
            GlassesControls.Action.START_LIVE -> if (captureDebounced()) {
                if (!start(Mode.LIVE, askTapIfNoMic = true)) {
                    Log.w(TAG, "tasto di cattura: live non avviata (service assente o senza microfono)")
                    showNotice(TAP_PHONE_NOTICE)
                }
            }
            GlassesControls.Action.TAP -> {
                autoOff.arm()
                lensFrames.userInput()
                c.onTap()
            }
            GlassesControls.Action.CLOSE -> closeFromLens()
            GlassesControls.Action.DISMISS -> dismissLens()
            GlassesControls.Action.PAGE_PREV -> page(-1)
            GlassesControls.Action.PAGE_NEXT -> page(+1)
            GlassesControls.Action.NONE -> {}
        }
    }

    /** Tasto di cattura: true = da eseguire, false = ripetuto entro [GlassesControls.CAPTURE_DEBOUNCE_MS]. */
    private fun captureDebounced(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCaptureAt < GlassesControls.CAPTURE_DEBOUNCE_MS) {
            Log.i(TAG, "tasto di cattura ripetuto entro ${GlassesControls.CAPTURE_DEBOUNCE_MS} ms: ignorato")
            return false
        }
        lastCaptureAt = now
        return true
    }

    /**
     * Avviso per [NOTICE_MS] nel meta della card in corso (riaccende la lente se si era spenta per
     * il silenzio). TODO(fase 2 DAT): con la fotocamera degli occhiali il tasto di cattura manderà
     * all'hub un messaggio `look` dedicato (da aggiungere all'hub, vedi [GlassesControls]).
     */
    private fun showNotice(text: String) {
        if (!autoOff.extend()) {
            Log.i(TAG, "avviso \"$text\": niente card sulla lente, solo log")
            return
        }
        val until = SystemClock.elapsedRealtime() + NOTICE_MS
        notice = text to until
        lensKick.trySend(Unit)
        scope.launch {
            delay(NOTICE_MS)
            if (notice?.second == until) notice = null
            lensKick.trySend(Unit)
        }
    }

    /** Swipe laterale o Back: in turno o live la card sparisce fino alla novità dopo; a riposo si chiude. */
    private fun dismissLens() {
        val c = controller
        val busy = c.liveHub.value || (c.state.value != HeadState.IDLE && c.state.value != HeadState.ERROR)
        if (busy) {
            autoOff.hide()
        } else {
            autoOff.dismiss()
            session.close()
        }
        lensKick.trySend(Unit)
    }

    /** Swipe su e giù: pagina precedente o successiva di una card lunga; il tempo di lettura riparte. */
    private fun page(delta: Int) {
        val card = autoOff.current() ?: return
        autoOff.extend()
        val n = LensStatus.pageCount(card)
        if (n > 1) pageIndex = (pageIndex + delta).coerceIn(0, n - 1)
        lensKick.trySend(Unit)
    }

    /**
     * Tap singolo sul touchpad = pausa della sessione (riservato al sistema). In live, con i comandi
     * accesi, il microfono verso l'hub diventa silenzio finché la sessione non riprende.
     */
    private fun applyPause(pausedLive: Boolean) {
        val mute = pausedLive && prefs.glassesControls
        val c = controller
        if (c.liveMicMuted != mute) {
            Log.i(TAG, if (mute) "occhiali in pausa: microfono della live muto" else "occhiali ripresi: microfono della live acceso")
            c.liveMicMuted = mute
        }
        _micMuted.value = mute
    }

    /**
     * Card da tenere sulla lente adesso. Con i comandi attivi alla pagina scelta (Nav su e giù) e
     * con l'eventuale avviso nel meta; senza, la card tagliata com'è (come nella 0.5.0).
     */
    private fun currentCard(): LensCard? {
        alert?.let { (card, until) -> if (SystemClock.elapsedRealtime() < until) return card }
        val card = autoOff.current() ?: return null
        if (!controlsActive()) return card
        val paged = LensStatus.page(card, pageIndex)
        val n = notice?.takeIf { SystemClock.elapsedRealtime() < it.second } ?: return paged
        return paged.copy(meta = n.first)
    }

    /**
     * Stato della rotta audio della live ([LiveAudioRouting], thread principale o del controller).
     * Un problema va nella home e, per [ALERT_MS], su una card della lente che si accende apposta:
     * con il telefono in tasca è l'unico modo di saperlo. Il ritorno a posto toglie l'avviso.
     */
    private fun onRouteHealth(h: RouteGuard.Health) {
        val text = when (h) {
            RouteGuard.Health.OK, RouteGuard.Health.REROUTING -> null
            RouteGuard.Health.BLOCKED -> "Microfono bloccato da Android"
            RouteGuard.Health.LOST -> "Audio degli occhiali perso"
            RouteGuard.Health.NO_TARGET -> "Occhiali non collegati per l'audio: uso il telefono"
        }
        val before = _audioWarning.value
        _audioWarning.value = text
        if (text == before) return
        if (text == null) {
            Log.i(TAG, "audio della live di nuovo a posto ($h)")
            alert = null
            lensKick.trySend(Unit)
            return
        }
        Log.w(TAG, "audio della live: $text ($h)")
        val body = when (h) {
            RouteGuard.Health.BLOCKED -> "Android ha fermato il microfono. Sblocca il telefono o riapri Jarvis."
            RouteGuard.Health.LOST -> "Non riesco a riportare voce e microfono sugli occhiali."
            else -> "Voce e microfono passano dal telefono."
        }
        val until = SystemClock.elapsedRealtime() + ALERT_MS
        alert = LensCard(text, body, icon = LensIcon.ERROR) to until
        lensKick.trySend(Unit)
        scope.launch {
            delay(ALERT_MS)
            if (alert?.second == until) alert = null
            lensKick.trySend(Unit)
        }
    }

    /** Preferenza accesa e Inputs attiva sulla sessione: solo allora i comandi degli occhiali contano. */
    private fun controlsActive(): Boolean =
        prefs.glassesControls && session.inputs.value == InputsStatus.ACTIVE

    // ── onboarding: prova della lente ───────────────────────────────────────

    /**
     * Apre la sessione e manda la card di benvenuto. true = inviata (la conferma è dell'utente).
     * [LensAutoOff.TEST_CARD_MS] dopo l'invio la lente si spegne anche senza risposta: da sola
     * resterebbe accesa. Se l'apertura fallisce, o la prova finisce mentre si apre, la sessione
     * si chiude subito.
     */
    suspend fun testLens(): Boolean {
        lensTest = true
        autoOff.dismiss()   // la card di stato non deve riaccendere la lente dopo la prova
        lensTestJob?.cancel()
        lensTestJob = null
        val sent = session.open() && lensTest && session.show(LensStatus.welcome())
        if (!sent || !lensTest) {
            // Prova finita durante l'apertura: la close di endLensTest può essere arrivata prima
            // dell'apertura, quindi decide il pilota (niente da mostrare = sessione chiusa)
            if (lensTest) endLensTest() else lensKick.trySend(Unit)
            return false
        }
        // Il tempo parte dall'invio: l'apertura (attesa del collegamento, tentativi) non lo consuma
        lensTestJob = scope.launch {
            delay(LensAutoOff.TEST_CARD_MS)
            Log.i(TAG, "prova della lente: ${LensAutoOff.TEST_CARD_MS} ms, lente spenta")
            endLensTest()
        }
        return true
    }

    /** Fine della prova (conferma, uscita dal passo, scadenza): la lente si spegne. */
    fun endLensTest() {
        // Anche se è la scadenza stessa a chiamare: cancel() non interrompe il codice che segue
        lensTestJob?.cancel()
        lensTestJob = null
        if (!lensTest) return
        lensTest = false
        val c = controller
        if (!c.liveHub.value && c.state.value == HeadState.IDLE) session.close()
        // Il pilota rivede comunque: una close arrivata prima dell'apertura non la smonta
        lensKick.trySend(Unit)
    }

    // ── lente ────────────────────────────────────────────────────────────────

    /** Stato del controller tradotto in card, risposta finale compresa ([LensFrames]). */
    private fun frames(c: JarvisController): Flow<LensFrames.Frame> =
        combine(c.state, c.liveHub, c.liveLine, c.statusMessage, c.history) { st, live, line, err, hist ->
            val last = hist.lastOrNull()
            lensFrames.next(st, live, line?.text, line?.fromUser == true, err, last, last?.jarvis)
        }

    private fun startLoops() {
        loops.forEach { it.cancel() }
        val c = controller
        val s = session
        loops = listOf(
            scope.launch {
                frames(c).distinctUntilChanged().collect { f ->
                    busyNow = f.busy
                    if (autoOff.update(f.card, f.busy, f.key)) pageIndex = 0
                    lensKick.trySend(Unit)
                }
            },
            scope.launch { s.status.collect { lensKick.trySend(Unit) } },
            scope.launch { driveLens(s) },
            scope.launch { for (input in inputQueue) handleInput(input) },
            scope.launch {
                combine(s.status, c.liveHub) { st, live -> st == GlassesSession.Status.PAUSED && live }
                    .distinctUntilChanged()
                    .collect { applyPause(it) }
            },
        )
    }

    /**
     * Pilota della lente: a ogni sveglia accende (apre sessione e lente, circa 190 ms; 52 ms la sola
     * lente se la sessione c'è già) e aggiorna la card, al più una ogni [MIN_SEND_INTERVAL_MS],
     * oppure la spegne ([lensOff]). Una sessione FAILED si riapre con una card nuova, dopo
     * [FAILED_RETRY_MS].
     */
    private suspend fun driveLens(s: GlassesSession) {
        var shown: LensCard? = null
        var failedFor: LensCard? = null
        var failedAt = 0L
        while (true) {
            lensKick.receive()
            offTimer?.cancel()
            if (lensTest) continue
            var card = currentCard()
            if (s.status.value != GlassesSession.Status.READY) shown = null
            if (card == null) {
                shown = null
                lensOff(s)
                continue
            }
            val sinceFail = SystemClock.elapsedRealtime() - failedAt
            val retryFailed = card != failedFor && sinceFail >= FAILED_RETRY_MS
            if (LensPolicy.whenOn(s.status.value, retryFailed) == LensPolicy.OnAction.OPEN) {
                if (s.open()) {
                    failedFor = null
                } else {
                    failedFor = card
                    failedAt = SystemClock.elapsedRealtime()
                }
                // L'apertura può durare decine di secondi: la card può essere scaduta, oppure
                // "Chiudi" o la prova della lente sono arrivati nel frattempo
                if (lensTest) continue
                card = currentCard()
                if (card == null) {
                    shown = null
                    lensOff(s)
                    continue
                }
            } else if (s.status.value == GlassesSession.Status.FAILED && card != failedFor) {
                // Card nuova durante la pausa dopo un errore: si riprova alla fine della pausa
                val wait = FAILED_RETRY_MS - sinceFail
                scope.launch { delay(wait.coerceAtLeast(0)); lensKick.trySend(Unit) }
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
        }
    }

    /** Niente da mostrare: sessione chiusa, o solo il Display tolto se un'altra capability la usa. */
    private suspend fun lensOff(s: GlassesSession) {
        // Con i comandi attivi la sessione resta per tutta la live: a lente spenta il tasto di
        // cattura e il tap singolo (pausa) restano a Jarvis invece di tornare a Meta. A live
        // finita (busy false) si chiude come sempre.
        // L'HFP non usa la sessione DAT (Bluetooth classico): con la rotta SCO di default la
        // terrebbe aperta in ogni live, e il touchpad non tornerebbe mai a Meta AI.
        val keepSession = GlassesCamera.IMPLEMENTED || (controlsActive() && controller.liveHub.value)
        // In pausa con i comandi accesi la sessione resta: il tap che la riprende riaccende il mic
        when (LensPolicy.whenOff(s.status.value, busyNow, keepSession, holdPaused = prefs.glassesControls)) {
            // Chiusa, oppure un'apertura in corso: il cambio di stato sveglia di nuovo il pilota
            LensPolicy.OffAction.NONE -> {}
            LensPolicy.OffAction.RELEASE_DISPLAY -> {
                Log.i(TAG, "niente di nuovo da mostrare: lente spenta, sessione aperta (fotocamera, HFP o comandi in live)")
                s.releaseDisplay()
            }
            // Anche dopo un errore: smonta una sessione rimasta a metà (close è idempotente)
            LensPolicy.OffAction.CLOSE -> {
                if (s.status.value != GlassesSession.Status.FAILED) Log.i(TAG, "niente da mostrare: sessione DAT chiusa, lente spenta")
                s.close()
            }
        }
    }
}
