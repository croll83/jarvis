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
import com.jarvis.voice.glasses.LensEmphasis
import com.jarvis.voice.glasses.SelectClassifier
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
 *    AndroidPhone (nessuna modifica all'orchestrator), offer con `device:"glasses"`, la VAD
 *    meno sensibile del watch (altoparlanti open ear vicini al microfono) e `video:true` quando
 *    la fotocamera degli occhiali è disponibile ([camera]);
 *  - la [session] DAT con la lente: si apre a ogni ingresso (app, notifica, tile);
 *  - la lente è accesa solo quando c'è qualcosa da mostrare ([LensAutoOff]): stato del turno o
 *    della live e frasi del transcript; dopo un po' senza novità si spegne; a riposo la risposta
 *    finale resta qualche secondo. Spenta = sessione chiusa e occhiali (touchpad compreso) di nuovo
 *    a Meta AI, anche in live (decisione (a)9 di DAT-FASE0.md); riaprire costa 0,8-0,9 s. Solo se
 *    la fotocamera è calda si toglie il solo Display ([LensPolicy]). Da sola la lente non si spegne
 *    mai (fase 0, T2/T2b). Un contenuto nuovo che cambia solo il testo fa lampeggiare la lente
 *    ([LensEmphasis]): una card che cambia solo il testo passa inosservata;
 *  - ogni card è interattiva: tasto dell'azione del tocco singolo (con il fuoco) e "Chiudi".
 *  - comandi degli occhiali ([GlassesPrefs.glassesControls], capability Inputs, Beta), vedi
 *    [GlassesControls], dalle misure di T8: tocco singolo sul touchpad o pinch della band = azione
 *    non distruttiva (nel turno come il tap sul volto, nella live microfono muto o di nuovo acceso),
 *    doppio tocco = chiude; swipe = pagine della card lunga; tasto di cattura = guarda (foto nitida
 *    per la prossima domanda; a riposo apre una live). Una sessione chiusa dagli occhiali mentre
 *    li si indossa (gesto di uscita della band, Meta AI) chiude live o turno invece del riaggancio.
 *    Senza Inputs (negata, non disponibile) restano i tasti della card e i comandi del telefono.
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

    /**
     * Ingresso: turno classico (pipeline dell'orchestrator, mai la live anche con live_on_wake
     * acceso) o sessione live (live_start esplicito).
     */
    enum class Mode { TURN, LIVE }

    /** Ogni sendContent ridisegna tutta la lente: al più uno ogni tanto (~1 al secondo). */
    const val MIN_SEND_INTERVAL_MS = 1_000L
    /** Un ingresso arrivato prima del service (app appena aperta dal tile) vale per questo tempo. */
    private const val PENDING_START_TTL_MS = 15_000L
    /** Ingresso della notifica subito dopo l'avvio di quello in attesa: stessa intenzione. */
    private const val NOTIFICATION_ECHO_MS = 3_000L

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
            it.onActionTapped = ::onCardAction
            it.inputsWanted = { prefs.glassesControls }
            it.wearerCloseEnabled = { prefs.glassesControls }
            it.onEndedByWearer = ::onEndedByWearer
            // Sul collector del DAT: solo accodare (il buffer degli eventi del DAT è di 64)
            it.onInput = { input -> if (_attached.value) inputQueue.trySend(Cmd.Input(input)) }
        }
    }

    /** Fotocamera degli occhiali (snapshot dell'hub, tasto di cattura), sulla stessa sessione. */
    val camera: GlassesCamera by lazy {
        GlassesCamera(session, scope).also { it.enabled = { prefs.cameraEnabled } }
    }

    /** Comando in coda: evento degli occhiali, o tocco singolo del touchpad confermato dal tempo. */
    private sealed class Cmd {
        class Input(val input: GlassesInput) : Cmd()
        class SingleTap(val token: Long) : Cmd()
    }

    /** Comandi degli occhiali in arrivo, eseguiti in ordine da un loop solo. */
    private val inputQueue = Channel<Cmd>(64, BufferOverflow.DROP_OLDEST)
    /** Tocco singolo o doppio dai Select del touchpad (solo dal loop dei comandi). */
    private val taps = SelectClassifier()
    @Volatile private var lastCaptureAt = 0L
    /** Avviso temporaneo nel meta della card ("Foto pronta") e sua scadenza. */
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
    /**
     * Microfono della live muto verso l'hub dagli occhiali: tocco singolo in live ([appMuted]),
     * oppure sessione in pausa a lente spenta ([GlassesSession.pausedWithoutLens]).
     */
    val micMuted: StateFlow<Boolean> = _micMuted.asStateFlow()
    /** Muto chiesto col tocco singolo in live; si toglie con un altro tocco o a live finita. */
    private val appMuted = MutableStateFlow(false)
    /** Card mandata come novità ([LensAutoOff.update] true) e non ancora mostrata: lampeggio. */
    @Volatile private var noveltyPending = false
    /** L'ultimo cambio di card l'ha chiesto chi legge (pagina): niente lampeggio. */
    @Volatile private var userScroll = false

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
    /** Quanto resta un avviso nel meta della card (foto pronta, fotocamera non disponibile). */
    private const val NOTICE_MS = 4_000L
    /** Quanto resta sulla lente la card d'avviso di un problema dell'audio. */
    private const val ALERT_MS = 8_000L
    private const val TAP_PHONE_NOTICE = "Premi Parla o Live nella notifica sul telefono"
    /** Token di [Cmd.SingleTap] per il tasto dell'azione della card (non passa dal classificatore). */
    private const val TAP_FROM_CARD = -1L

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

    /** Ingresso in attesa del service col microfono, e la sua eco dalla notifica (thread principale). */
    private val pendingStart = PendingStart<Mode>(PENDING_START_TTL_MS, NOTIFICATION_ECHO_MS, SystemClock::elapsedRealtime)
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
        // Fotocamera degli occhiali: `video` nell'offer solo se è disponibile (permesso in Meta AI,
        // preferenza), e lo `snapshot` dell'hub la apre a richiesta
        val cam = camera
        c.snapshotProvider = { fresh -> cam.snapshot(fresh) }
        c.liveVideo = {
            // Sul thread dell'hub subito prima dell'offer (non su quello della WebSocket
            // dell'orchestrator): il permesso mai letto si rilegge qui, al più 500 ms
            val on = cam.availableNow()
            if (on) Log.i(TAG, "live con la fotocamera degli occhiali: video:true nell'offer")
            else Log.w(TAG, "live senza fotocamera (video non nell'offer): ${cam.unavailableReason() ?: "permesso non letto in tempo"}")
            on
        }
        scope.launch { cam.refreshPermission() }
        // Comandi arrivati prima (o rimasti da un service precedente) non valgono più
        while (inputQueue.tryReceive().isSuccess) Unit
        taps.reset()
        _attached.value = true
        startLoops()
        consumePendingStart()
    }

    /** Ingresso in attesa del service col microfono (dal tile o dalla home): parte adesso se c'è tutto. */
    private fun consumePendingStart() {
        if (!_attached.value || !_micArmed.value) return
        val mode = pendingStart.take() ?: return
        start(mode)
    }

    /**
     * Azione "Occhiali: parla" o "Occhiali: live" della notifica (o "tocca per avviare"). Il riarmo
     * del service che la precede può aver appena avviato un ingresso in attesa: in quel caso è la
     * stessa intenzione e non vale come tocco (che chiuderebbe quello appena partito).
     */
    fun startFromNotification(mode: Mode): Boolean {
        if (pendingStart.notificationIsEcho(isBusy())) {
            Log.i(TAG, "ingresso $mode dalla notifica: già avviato dall'ingresso in attesa")
            return true
        }
        return start(mode)
    }

    fun detach() {
        _attached.value = false
        loops.forEach { it.cancel() }
        loops = emptyList()
        offTimer?.cancel()
        notice = null
        val c = controller
        c.liveMicMuted = false
        appMuted.value = false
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
        c.liveVideo = null
        camera.stop()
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
        // Avviato: un ingresso in attesa non deve ripartire al prossimo riarmo
        pendingStart.onStarted()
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
        // Permesso fotocamera riletto prima dell'offer (che arriva dopo la risposta dell'orchestrator)
        if (idle) scope.launch { camera.refreshPermission() }
        Log.i(TAG, "ingresso occhiali $mode (idle=$idle)")
        // Chiedi (telecomando, notifica, tile) = SEMPRE il turno classico, anche con live_on_wake
        // acceso per il device; la live solo da un ingresso Live esplicito
        if (mode == Mode.LIVE) c.requestLive() else c.ask()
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
        pendingStart.park(mode)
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

    /**
     * Tasto "Chiudi" della card sulla lente (onClick del Display). Fase 0 (T8): Select e onClick
     * non arrivano mai entrambi per lo stesso gesto (con Inputs attiva e touchpad chiesto l'onClick
     * non scatta), quindi niente deduplica.
     */
    private fun onCardButton() {
        Log.i(TAG, "tasto Chiudi della card")
        closeFromLens()
    }

    /** Tasto dell'azione della card (onClick senza Inputs): come un tocco singolo. */
    private fun onCardAction() {
        Log.i(TAG, "tasto dell'azione della card")
        inputQueue.trySend(Cmd.SingleTap(TAP_FROM_CARD))
    }

    /** Sessione chiusa dagli occhiali (gesto di uscita della band, "Hey Meta"): live o turno chiusi. */
    private fun onEndedByWearer() {
        Log.i(TAG, "sessione chiusa dagli occhiali: chiudo live o turno senza riaggancio")
        closeFromLens()
    }

    // ── comandi degli occhiali (Inputs) ─────────────────────────────────────

    /** Interruttore "Usa i comandi degli occhiali": vale subito sulla sessione aperta. */
    fun setGlassesControls(enabled: Boolean) {
        prefs.glassesControls = enabled
        session.refreshInputs()
        if (!enabled) {
            taps.reset()
            appMuted.value = false
        }
    }

    private fun handleCmd(cmd: Cmd) {
        when (cmd) {
            is Cmd.Input -> handleInput(cmd.input)
            is Cmd.SingleTap -> if (cmd.token == TAP_FROM_CARD || taps.expire(cmd.token)) {
                runTap(GlassesControls.Tap.SINGLE, if (cmd.token == TAP_FROM_CARD) "tasto della card" else "tocco singolo")
            }
        }
    }

    private fun handleInput(input: GlassesInput) {
        if (input is GlassesInput.Drag) return   // ignorato (e non chiesto): niente log per campione
        if (!prefs.glassesControls) {
            Log.i(TAG, "comando occhiali $input ignorato: comandi spenti nelle impostazioni")
            return
        }
        if (input is GlassesInput.Select) {
            when (val r = taps.onSelect(input.source, input.timestampMs)) {
                SelectClassifier.Result.Single -> runTap(GlassesControls.Tap.SINGLE, "Select ${input.source}")
                SelectClassifier.Result.Double -> runTap(GlassesControls.Tap.DOUBLE, "doppio tocco")
                SelectClassifier.Result.Ignored -> Log.i(TAG, "Select dopo un doppio tocco: ignorato")
                is SelectClassifier.Result.Pending -> scope.launch {
                    delay(taps.pendingDelayMs)
                    inputQueue.trySend(Cmd.SingleTap(r.token))
                }
            }
            return
        }
        val c = controller
        // In live il tasto di cattura scatta solo se l'hub di questa live usa la fotocamera
        // (offer con video, accept che non l'ha rifiutata): altrimenti la foto non servirebbe
        val action = GlassesControls.decide(input, c.liveHub.value, c.state.value, camera.available() && c.liveVideoActive)
        Log.i(TAG, "comando occhiali $input: $action")
        runAction(action)
    }

    private fun runTap(tap: GlassesControls.Tap, what: String) {
        val c = controller
        val action = GlassesControls.decideTap(tap, c.liveHub.value, c.state.value)
        Log.i(TAG, "$what: $action")
        runAction(action)
    }

    private fun runAction(action: GlassesControls.Action) {
        val c = controller
        when (action) {
            GlassesControls.Action.LOOK -> if (captureDebounced()) look()
            GlassesControls.Action.NO_CAMERA -> if (captureDebounced()) {
                val notice = GlassesControls.noCameraNotice(cameraReady = camera.available())
                Log.i(TAG, "tasto di cattura in live senza fotocamera: $notice (${camera.unavailableReason() ?: "hub senza video"})")
                showNotice(notice)
            }
            GlassesControls.Action.START_LIVE -> if (captureDebounced()) {
                if (!start(Mode.LIVE, askTapIfNoMic = true)) {
                    Log.w(TAG, "tasto di cattura: live non avviata (service assente o senza microfono)")
                    showNotice(TAP_PHONE_NOTICE)
                } else if (camera.available()) {
                    // "Guarda" da riposo: la foto nitida è pronta per la prima domanda
                    scope.launch { camera.detailPhoto() }
                }
            }
            GlassesControls.Action.TAP -> {
                autoOff.arm()
                lensFrames.userInput()
                // Deciso su un turno in corso: se intanto è finito, a riposo non avvia nulla
                c.tapIfActive()
            }
            GlassesControls.Action.MUTE_TOGGLE -> setAppMuted(!appMuted.value)
            GlassesControls.Action.CLOSE -> closeFromLens()
            GlassesControls.Action.DISMISS -> dismissLens()
            GlassesControls.Action.PAGE_PREV -> page(-1)
            GlassesControls.Action.PAGE_NEXT -> page(+1)
            GlassesControls.Action.NONE -> {}
        }
    }

    /**
     * Tasto di cattura in live o nel turno: foto nitida (capturePhoto, HEIC scalato a 1024 px) che
     * il prossimo `guarda` dell'hub usa al posto del fotogramma dello stream. L'hub non ha ancora un
     * messaggio `look`: si avvisa sulla lente di chiedere. TODO(hub): messaggio `look` che chiami
     * `_take_frame` con una nota di sistema sua, così il tasto guarda da solo.
     */
    private fun look() {
        showNotice("Scatto la foto...", NOTICE_MS * 3)
        scope.launch {
            val ok = camera.detailPhoto()
            showNotice(if (ok) "Foto pronta: chiedimi cosa vedi" else GlassesControls.NO_CAMERA_NOTICE)
        }
    }

    /** Microfono della live muto o di nuovo acceso dagli occhiali (tocco singolo). */
    private fun setAppMuted(mute: Boolean) {
        if (mute && !controller.liveHub.value) return
        Log.i(TAG, if (mute) "tocco: microfono della live muto" else "tocco: microfono della live acceso")
        appMuted.value = mute
        autoOff.extend()
        lensKick.trySend(Unit)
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

    /** Avviso per [NOTICE_MS] nel meta della card in corso (riaccende la lente se si era spenta per il silenzio). */
    private fun showNotice(text: String, ms: Long = NOTICE_MS) {
        if (!autoOff.extend()) {
            Log.i(TAG, "avviso \"$text\": niente card sulla lente, solo log")
            return
        }
        val until = SystemClock.elapsedRealtime() + ms
        notice = text to until
        lensKick.trySend(Unit)
        scope.launch {
            delay(ms)
            if (notice?.second == until) notice = null
            lensKick.trySend(Unit)
        }
    }

    /** Back (o tocco a riposo): in turno o live la card sparisce fino alla novità dopo; a riposo si chiude. */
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

    /** Swipe: pagina precedente o successiva di una card lunga; il tempo di lettura riparte. */
    private fun page(delta: Int) {
        val card = autoOff.current() ?: return
        autoOff.extend()
        val n = LensStatus.pageCount(card)
        if (n > 1) {
            pageIndex = (pageIndex + delta).coerceIn(0, n - 1)
            userScroll = true
        }
        lensKick.trySend(Unit)
    }

    /**
     * Microfono della live verso l'hub: muto col tocco singolo ([appMuted]) o con la sessione in
     * pausa a lente spenta (tap singolo senza contenuto interattivo, solo con la fotocamera calda:
     * a lente spenta la sessione si chiude). La pausa vale solo finché la sessione resta aperta.
     * Con la fotocamera dichiarata all'hub si manda anche `video{paused}`.
     */
    private fun applyMute(appMute: Boolean, paused: Boolean, live: Boolean) {
        val mute = live && (appMute || (paused && prefs.glassesControls))
        val c = controller
        if (c.liveMicMuted != mute) {
            Log.i(TAG, if (mute) "microfono della live muto (tocco ${appMute}, pausa $paused)" else "microfono della live acceso")
            c.liveMicMuted = mute
        }
        _micMuted.value = mute
        if (live) c.sendLiveVideoState(on = true, paused = paused)
    }

    /**
     * Card da tenere sulla lente adesso. Con i comandi attivi alla pagina scelta (Nav su e giù) e
     * con l'eventuale avviso nel meta; senza, la card tagliata com'è (come nella 0.5.0).
     */
    private fun currentCard(): LensCard? {
        val now = SystemClock.elapsedRealtime()
        alert?.let { (card, until) -> if (now < until) return card }
        val status = autoOff.current()
        // Live col microfono spento dagli occhiali: la card resta accesa (il silenzio è limitato
        // dall'hub: dopo 45 s Gemini chiede, dopo 120 s chiude) e dice come riaccenderlo
        val base = if (appMuted.value && controller.liveHub.value) LensStatus.muted(status) else status ?: return null
        if (!controlsActive()) return base
        val paged = LensStatus.page(base, pageIndex)
        val n = notice?.takeIf { now < it.second } ?: return paged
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
            RouteGuard.Health.OTHER_APP -> "Microfono occupato da una chiamata"
            RouteGuard.Health.LOST -> "Audio degli occhiali perso: uso il telefono"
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
            RouteGuard.Health.OTHER_APP -> "Una telefonata o un'altra app usa il microfono: Jarvis riprende quando finisce."
            RouteGuard.Health.LOST -> "Non riesco a riportare l'audio sugli occhiali: fino alla fine della live voce e microfono passano dal telefono."
            else -> "Voce e microfono passano dal telefono."
        }
        val until = SystemClock.elapsedRealtime() + ALERT_MS
        val action = autoOff.current()?.actionLabel ?: ""
        alert = LensCard(text, body, icon = LensIcon.ERROR, actionLabel = action) to until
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
                    if (autoOff.update(f.card, f.busy, f.key)) {
                        pageIndex = 0
                        noveltyPending = true
                    }
                    lensKick.trySend(Unit)
                }
            },
            scope.launch { s.status.collect { lensKick.trySend(Unit) } },
            // Fotocamera fredda: la sessione tenuta per lei si può chiudere
            scope.launch { camera.warm.collect { lensKick.trySend(Unit) } },
            scope.launch { driveLens(s) },
            scope.launch { for (cmd in inputQueue) handleCmd(cmd) },
            scope.launch {
                combine(appMuted, s.pausedWithoutLens, c.liveHub) { m, p, live -> Triple(m, p, live) }
                    .distinctUntilChanged()
                    .collect { (m, p, live) -> applyMute(m, p, live) }
            },
            // Live finita: muto tolto, fotocamera chiusa (LED spento)
            scope.launch {
                c.liveHub.collect { live ->
                    if (!live) {
                        appMuted.value = false
                        camera.stop()
                    }
                }
            },
        )
    }

    /**
     * Pilota della lente: a ogni sveglia accende (apre sessione e lente, 0,8-0,9 s da chiusa) e
     * aggiorna la card, al più una ogni [MIN_SEND_INTERVAL_MS] (prima di un contenuto nuovo che
     * cambia solo il testo, un fotogramma vuoto di [LensEmphasis.FLASH_MS]), oppure la spegne
     * ([lensOff]). Una sessione FAILED si riapre con una card nuova, dopo [FAILED_RETRY_MS].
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
                val flash = LensEmphasis.needsFlash(shown, card, noveltyPending, userScroll)
                noveltyPending = false
                userScroll = false
                if (flash && s.show(LensStatus.blank(card))) delay(LensEmphasis.FLASH_MS)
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
        // Decisione (a)9 (DAT-FASE0.md): dopo il silenzio anche la live chiude la sessione, e
        // touchpad e tasto di cattura tornano a Meta AI. La tiene aperta solo la fotocamera calda
        // (stream della sessione). L'HFP non la usa (Bluetooth classico).
        val keepSession = camera.warm.value
        when (LensPolicy.whenOff(s.status.value, busyNow, keepSession)) {
            // Chiusa, oppure un'apertura in corso: il cambio di stato sveglia di nuovo il pilota
            LensPolicy.OffAction.NONE -> {}
            LensPolicy.OffAction.RELEASE_DISPLAY -> {
                Log.i(TAG, "niente di nuovo da mostrare: lente spenta, sessione aperta per la fotocamera")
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
