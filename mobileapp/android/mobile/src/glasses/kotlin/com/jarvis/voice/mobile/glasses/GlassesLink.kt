package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.glasses.CameraHold
import com.jarvis.voice.glasses.ConfirmFocus
import com.jarvis.voice.glasses.DefaultNavLensRecovery
import com.jarvis.voice.glasses.GlassesCamera
import com.jarvis.voice.glasses.GlassesControls
import com.jarvis.voice.glasses.GlassesInput
import com.jarvis.voice.glasses.GlassesLinkBoost
import com.jarvis.voice.glasses.GlassesLinkState
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.HomeCards
import com.jarvis.voice.glasses.InputsStatus
import com.jarvis.voice.glasses.LayeredLensArbiter
import com.jarvis.voice.glasses.LensArbiterDecision
import com.jarvis.voice.glasses.LensArbiterInput
import com.jarvis.voice.glasses.LensAutoOff
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.LensLayer
import com.jarvis.voice.glasses.ManeuverWindow
import com.jarvis.voice.glasses.LensNavMode
import com.jarvis.voice.glasses.LensContent
import com.jarvis.voice.glasses.LensFrames
import com.jarvis.voice.glasses.LensIcon
import com.jarvis.voice.glasses.LensPolicy
import com.jarvis.voice.glasses.LensStatus
import com.jarvis.voice.glasses.LensEmphasis
import com.jarvis.voice.glasses.ListFocus
import com.jarvis.voice.glasses.LiveGlassesHealth
import com.jarvis.voice.glasses.LensLossCause
import com.jarvis.voice.glasses.NavLensInput
import com.jarvis.voice.glasses.NavLensVisibility
import com.jarvis.voice.glasses.NavPickCards
import com.jarvis.voice.glasses.NavRecoveryAction
import com.jarvis.voice.glasses.NavRecoveryInput
import com.jarvis.voice.glasses.PilotWake
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.glasses.SelectClassifier
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.home.HomeMenuEnv
import com.jarvis.voice.mobile.glasses.home.HomeMenuFlow
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavBandPolicy
import com.jarvis.voice.mobile.glasses.nav.NavDarkMeter
import com.jarvis.voice.mobile.glasses.nav.NavDarkPolicy
import com.jarvis.voice.mobile.glasses.nav.NavEngine
import com.jarvis.voice.mobile.glasses.nav.NavFix
import com.jarvis.voice.mobile.glasses.nav.NavFrame
import com.jarvis.voice.mobile.glasses.nav.NavFrameInfo
import com.jarvis.voice.mobile.glasses.nav.NavFrameMode
import com.jarvis.voice.mobile.glasses.nav.NavGuidance
import com.jarvis.voice.mobile.glasses.nav.NavEvent
import com.jarvis.voice.mobile.glasses.nav.NavKeys
import com.jarvis.voice.mobile.glasses.nav.NavModeRule
import com.jarvis.voice.mobile.glasses.nav.NavVoiceFlow
import com.jarvis.voice.mobile.glasses.nav.NavLensFrames
import com.jarvis.voice.mobile.glasses.nav.NavLensLifecycle
import com.jarvis.voice.mobile.glasses.nav.NavLensOpener
import com.jarvis.voice.mobile.glasses.nav.NavLensPacer
import com.jarvis.voice.mobile.glasses.nav.NavLinkPolicy
import com.jarvis.voice.mobile.glasses.nav.NavLog
import com.jarvis.voice.mobile.glasses.nav.NavManeuverKey
import com.jarvis.voice.mobile.glasses.nav.NavMapStyle
import com.jarvis.voice.mobile.glasses.nav.NavMetrics
import com.jarvis.voice.mobile.glasses.nav.NavPrefs
import com.jarvis.voice.mobile.glasses.nav.NavRateGuard
import com.jarvis.voice.mobile.glasses.nav.NavRenderOptions
import com.jarvis.voice.mobile.glasses.nav.NavState
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.glasses.nav.navStatesWithId
import com.jarvis.voice.mobile.glasses.remote.RemoteDiary
import com.jarvis.voice.mobile.glasses.remote.RemoteHome
import com.jarvis.voice.mobile.live.LocalLiveAudio
import com.jarvis.voice.mobile.service.JarvisForegroundService
import com.jarvis.voice.mobile.ws.JarvisController
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.audio.LiveAudioRouting
import com.jarvis.voice.shared.audio.MicRecorder
import com.jarvis.voice.shared.audio.RouteGuard
import com.jarvis.voice.shared.hub.HubClient
import com.jarvis.voice.shared.hub.GeoUpdates
import com.jarvis.voice.shared.hub.HubLiveStart
import com.jarvis.voice.shared.protocol.EndReason
import com.jarvis.voice.shared.protocol.LiveWake
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
 *
 * Fasi 3 e 4 (DESIGN-fase3-4.md): fotocamera pronta per tutta la live ([CameraHold], log
 * `JarvisCam`), frasi del modello una alla volta, strumenti della lente dell'hub (card e liste,
 * [onToolCall]), conferma a tocco dei comandi L3 ([confirmHooks]), tasto di cattura che fa guardare
 * Gemini (`look`), contenuti di Hermes fuori dalla live ([pushContent]) e supervisore della live
 * ([LiveGlassesHealth]: piega, caldo, collegamento perso). Ordine sulla lente: avviso dell'audio,
 * conferma, contenuto, stato.
 *
 * Navigazione (DESIGN-navigazione.md 1.4, 1.5 e 2): [NavEngine] gira per conto suo nel processo; qui
 * se ne leggono stato e posizione, si disegnano i fotogrammi ([Nav.renderer], nel pilota della
 * lente, mai mentre uno è in volo) e la card da mostrare la sceglie un [LayeredLensArbiter] (senza
 * navigazione: l'ordine di sopra, identico). Una lente caduta a navigazione attiva non si riaggancia
 * da sé: quando riaprirla lo dice [DefaultNavLensRecovery] (2 s vicino alla manovra, 8 s altrimenti,
 * "contesa" dopo due chiusure rapide). La navigazione non tiene il turno o la live: [isBusy] resta
 * com'era, [isBusyOrNavigating] la conta.
 *
 * Dopo P1 del 15/12 (DESIGN-navigazione.md, sezione 9): ritmo degli invii della mappa dalla misura
 * ([NavLensPacer]: 2, 1 o 0,5 fotogrammi al secondo, pausa dopo un timeout, modalità ridotta),
 * posizione disegnata per l'istante in cui il fotogramma arriva (anticipo), collegamento veloce
 * chiesto al DAT finché la mappa serve ([GlassesLinkBoost]), sessione ricreata se gli invii restano
 * lenti; swipe giù = "Fermo la navigazione?"; "Hey Meta, avvia Jarvis" con la mappa nascosta la
 * riporta ([showNavMap]).
 *
 * Dopo il P1 bis del 15/12 (0.7.3, sezione 10): confine fra due navigazioni dal numero del motore
 * ([NavLensLifecycle], la pulizia non dipende più dall'Idle), apertura della lente fuori dal pilota
 * ([NavLensOpener]), pilota che sopravvive alle eccezioni, contatori e controlli del pilota e del
 * thread principale nel log; niente tasto "Nascondi" e niente "nascondi" col pinch dell'indice (la
 * mappa si chiude col medio e torna alla manovra dopo); all'arrivo una chiusura di chi indossa vale;
 * finestra di manovra per manovra ([ManeuverWindow]), così fascia piccola e "solo vicino alle
 * manovre" si vedono anche in città.
 *
 * Dopo la prova su strada del 16/12: con "solo vicino alle manovre" fra le manovre la sessione resta
 * aperta con una card nera a qualunque distanza ([NavPrefs.darkBetweenManeuvers]), e per un po' anche
 * dopo "Sei arrivato" ([NavDarkPolicy]): chiuderla faceva comparire la home di Meta con le notifiche
 * per circa 20 s. Nel nero niente disegno, niente invii, collegamento veloce rilasciato; una
 * sessione finita durante il nero non si riapre fino alla mappa. Misure in [NavDarkMeter].
 */
object GlassesLink {
    private const val TAG = "GlassesLink"

    /**
     * Ingresso: turno classico (pipeline dell'orchestrator, mai la live anche con live_on_wake
     * acceso), sessione live (live_start esplicito) o menu Casa sulla lente ([openHome]: niente
     * microfono, un turno o una live in corso restano com'erano).
     */
    enum class Mode { TURN, LIVE, HOME }

    /** Modi che accendono Jarvis: gli unici per l'avvio con "Hey Meta". */
    val VOICE_MODES = listOf(Mode.TURN, Mode.LIVE)

    /** Ogni sendContent ridisegna tutta la lente: al più uno ogni tanto (~1 al secondo). */
    const val MIN_SEND_INTERVAL_MS = 1_000L
    /** Dopo una card del menu Casa: solo testo e pulsanti, chi scorre non deve aspettare un secondo. */
    private const val HOME_SEND_GAP_MS = 120L
    /** Card del menu Casa non arrivata sulla lente: si riprova dopo. */
    private const val HOME_RETRY_MS = 500L
    /** CPU sveglia dall'ultima card del menu Casa: più del minuto senza gesti dopo cui si chiude. */
    private const val HOME_WAKE_MS = 120_000L
    /** Un ingresso arrivato prima del service (app appena aperta dal tile) vale per questo tempo. */
    private const val PENDING_START_TTL_MS = 15_000L
    /** Ingresso della notifica subito dopo l'avvio di quello in attesa: stessa intenzione. */
    private const val NOTIFICATION_ECHO_MS = 3_000L

    private lateinit var appCtx: Context
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e ->
                Log.w(TAG, "coroutine: ${e.message}")
                // Anche nel log esportabile della navigazione: senza, un pilota della lente morto non
                // lasciava traccia (P1 bis del 15/12)
                runCatching { NavLog.i(NAV_TAG, "errore in un lavoro degli occhiali: ${e.javaClass.simpleName} ${e.stackTrace.firstOrNull()?.let { "${it.fileName}:${it.lineNumber}" } ?: ""}") }
            }
    )

    val prefs: GlassesPrefs by lazy { GlassesPrefs(appCtx) }

    /** Controller degli occhiali, separato da quello del telefono e da quello del watch. */
    val controller: JarvisController by lazy {
        val cfg = JarvisRuntime.config
        JarvisController(cfg, deviceIdOverride = cfg.glassesDeviceId).also {
            it.liveDevice = HubLiveStart.DEVICE_GLASSES
            it.liveVadOverride = HubLiveStart.SPEAKER_NEAR_MIC_VAD
            // Fasi 3 e 4: strumenti della lente e capacità, solo nomi (gli schemi sono dell'hub)
            it.livePeerTools = HubClient.LENS_PEER_TOOLS
            it.livePeerToolsEnabled = { prefs.lensFromJarvis }
            it.liveCaps = HubClient.LENS_CAPS
            // Navigazione a voce (DESIGN-nav-voce.md 3.2.1): i cinque nav_* e la capacità nav insieme
            it.liveNavTools = HubClient.NAV_PEER_TOOLS
            it.liveNavToolsEnabled = ::navVoiceAvailable
            it.quickCommands = { prefs.quickCommands }
        }
    }

    val session: GlassesSession by lazy {
        GlassesSession(scope).also {
            it.onCloseTapped = ::onCardButton
            it.onActionTapped = ::onCardAction
            it.onItemTapped = { card, i -> scope.launch { onItemTapped(card, i) } }
            it.onConfirmTapped = { card, yes -> scope.launch { onConfirmTapped(card, yes) } }
            it.onSessionError = { name -> if (controller.liveHub.value) runHealth(LiveGlassesHealth.Event.SessionError(name)) }
            it.inputsWanted = { prefs.glassesControls }
            // Subito dopo un "Hey Meta" la sessione chiusa dagli occhiali è Meta AI che prende la
            // lente, non il gesto di uscita: si riaggancia invece di chiudere la live (HeyMeta).
            // Con la navigazione vale anche senza i comandi degli occhiali: il medio della Neural
            // Band chiude l'app lo stesso, e contarlo come "altra sessione" riaprirebbe la mappa
            // contro la volontà di chi indossa (review della 0.7.1, punto 10)
            it.wearerCloseEnabled = { (prefs.glassesControls || navActive() || navPickCard != null || homeFlow.active()) && !HeyMeta.inVoiceGrace() }
            it.onEndedByWearer = ::onEndedByWearer
            // Navigazione attiva: niente riaggancio automatico, decide NavLensRecovery
            it.navRecovery = { navActive() }
            it.onLensLost = ::onNavLensLost
            // Dalla 0.7.3 niente tasto "Nascondi" sotto la mappa (decisione di Marco dopo il P1 bis):
            // mappa 600x600, chiusa col medio
            it.navButton = { false }
            // Lente nera in pausa (notifica, chiamata): si aspetta, non si rifà la sessione per il nero
            it.leavePaused = { card -> card.tag == NAV_DARK_TAG }
            // Sul collector del DAT: solo accodare (il buffer degli eventi del DAT è di 64)
            it.onInput = { input -> if (_attached.value) inputQueue.trySend(Cmd.Input(input)) }
        }
    }

    /** Fotocamera degli occhiali (snapshot dell'hub, tasto di cattura), sulla stessa sessione. */
    val camera: GlassesCamera by lazy {
        GlassesCamera(session, scope).also { cam ->
            cam.enabled = { prefs.cameraEnabled }
            cam.onStreamError = { name ->
                if (controller.liveHub.value) {
                    cameraHold.onStreamError(name)
                    runHealth(LiveGlassesHealth.Event.StreamError(name))
                    cameraKick.trySend(Unit)
                }
            }
        }
    }

    /** Comando in coda: evento degli occhiali, o tocco singolo del touchpad confermato dal tempo. */
    private sealed class Cmd {
        class Input(val input: GlassesInput) : Cmd()
        class SingleTap(val token: Long) : Cmd()
    }

    // ── fasi 3 e 4: contenuti, conferme, fotocamera pronta, supervisore ──

    /**
     * Contenuto sulla lente davanti alla card di stato: dalla live (strumenti dell'hub, [fromTool])
     * o da Hermes (D). Resta fino a [until] (rinnovato da swipe e pagine), a un contenuto nuovo, a
     * "Chiudi" o a un tocco, a `glasses_clear` e (dalla live) alla fine della live.
     */
    private class Content(val card: LensCard, val fromTool: Boolean, val ttlMs: Long, @Volatile var until: Long) {
        @Volatile var focus = 0
        val choose: Boolean get() = card.selectable
    }
    @Volatile private var content: Content? = null

    private val _lensContentActive = MutableStateFlow(false)
    /**
     * Un contenuto (strumento dell'hub o Hermes) o una scelta della navigazione a voce è sulla
     * lente: il foreground service non va fermato.
     */
    val lensContentActive: StateFlow<Boolean> = _lensContentActive.asStateFlow()

    private fun refreshLensContentActive() {
        _lensContentActive.value = content != null || navPickCard != null || NavVoiceFlow.peek()?.active() == true || homeFlow.active()
    }

    /**
     * Conferma a tocco in corso (C3), dell'hub o dell'orchestrator (comandi veloci): id, testo,
     * scadenza, fuoco (iniziale su Conferma: un pinch conferma), arrivo della richiesta, comparsa
     * sulla lente ([shownAt], 0 = non è sulla lente: [ConfirmFocus.tooEarly] si conta da lì).
     */
    private class Confirm(val id: String, val text: String, @Volatile var until: Long, val at: Long) {
        @Volatile var focus = ConfirmFocus.INITIAL
        @Volatile var shownAt = 0L
    }
    @Volatile private var confirm: Confirm? = null
    /**
     * Id della conferma che è DAVVERO sulla lente adesso (ultima card mandata da [driveLens], sessione
     * READY), altrimenti null: un avviso davanti, lente in apertura o spenta, sessione fallita.
     */
    @Volatile private var lensConfirmId: String? = null
    /** Ultima risposta a una conferma con un gesto: un tocco singolo subito dopo è l'eco di quel gesto. */
    @Volatile private var confirmAnsweredAt = 0L

    /**
     * Navigazione a voce (DESIGN-nav-voce.md 3.4.5): card della scelta (lista, conferma, "Cambio
     * destinazione?") messa da [NavVoiceFlow]. Va all'arbitro come conferma quando non c'è una
     * conferma L3 dell'hub. [navPickSince] = prima comparsa nello slot (attesa dietro la manovra al
     * più 15 s, come le conferme); [navPickOnLensTag] e [navPickShownAt] = la card della scelta
     * davvero sulla lente e da quando (armamento del pinch, dal primo invio di quel tag).
     */
    @Volatile private var navPickCard: LensCard? = null
    @Volatile private var navPickSince = 0L
    @Volatile private var navPickOnLensTag: String? = null
    @Volatile private var navPickShownAt = 0L

    /**
     * Menu Casa (DESIGN-casa-occhiali.md): [HomeMenuFlow] mette la card in [homeCard], che per
     * l'arbitro è un contenuto con scelta. [homeOnLens] = la card del menu davvero sulla lente
     * adesso, null = c'è altro o niente: è quella che dice su cosa vale un tocco.
     */
    private val homeFlow: HomeMenuFlow by lazy { HomeMenuFlow(HomeMenuEnv(appCtx)) }
    @Volatile private var homeCard: LensCard? = null
    @Volatile private var homeOnLens: LensCard? = null
    /** Bersaglio dei tocchi del touchpad in attesa, fissato all'arrivo. */
    private val homeAims = ConcurrentHashMap<Long, HomeMenuFlow.Mira>()

    /** Attese di "card mostrata davvero" per tag (risposta allo strumento, ack di D). */
    private val shownWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /** Fotocamera pronta nella live (2.1) e supervisore (6.2). */
    private val cameraHold = CameraHold(SystemClock::elapsedRealtime)
    private val health = LiveGlassesHealth()
    /** Ultimo `video` mandato all'hub nella live (all'accept l'hub la considera accesa). */
    @Volatile private var lastVideo: CameraHold.Video? = null
    @Volatile private var holdTryAt = 0L
    /**
     * Fotocamera pronta sospesa per la pausa della sessione (tocco a lente spenta): la sessione va
     * tenuta aperta in pausa come quando lo stream era aperto, altrimenti si chiuderebbe, la pausa
     * finirebbe e l'hold riaprirebbe tutto togliendo il muto appena chiesto.
     */
    @Volatile private var holdSuspended = false
    /** Ricalcolo della fotocamera pronta (stato, preferenze, errori, tempo): conflated. */
    private val cameraKick = Channel<Unit>(Channel.CONFLATED)
    /** Il supervisore chiede di riprovare la lente fallita (caldo passato). */
    @Volatile private var lensRetryNow = false

    private val _healthWarning = MutableStateFlow<String?>(null)
    /** Avviso del supervisore della live per la home del telefono (occhiali scollegati da 2 minuti). */
    val healthWarning: StateFlow<String?> = _healthWarning.asStateFlow()

    /** Comandi degli occhiali in arrivo, eseguiti in ordine da un loop solo. */
    private val inputQueue = Channel<Cmd>(64, BufferOverflow.DROP_OLDEST)
    /** Tocco singolo o doppio dai Select del touchpad (solo dal loop dei comandi). */
    private val taps = SelectClassifier()
    @Volatile private var lastCaptureAt = 0L
    /** Avviso temporaneo nel meta della card ("Foto pronta") e sua scadenza. */
    @Volatile private var notice: Pair<String, Long>? = null
    /** Pagina della card sulla lente (Nav su e giù), azzerata a ogni novità. */
    @Volatile private var pageIndex = 0
    /** Ultimo cambio di pagina con uno swipe: subito dopo, a destra non si apre la casa. */
    @Volatile private var pageChangedAt = 0L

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
    /** Risposta a uno strumento della lente: la card deve essere sulla lente entro tanto (l'hub aspetta 5 s). */
    private const val TOOL_SHOW_WAIT_MS = 4_000L
    /**
     * D: apertura della sessione (0,8-3,5 s) e card, quando il chiamante non ha una scadenza sua
     * (LensShowDispatcher la calcola dalla ricezione FCM; glasses-remote aspetta l'ack 12 s).
     */
    const val LENS_SHOW_WAIT_MS = 8_000L
    /** Tra due tentativi di aprire la fotocamera pronta. */
    private const val HOLD_RETRY_MS = 5_000L
    private const val HEALTH_TICK_MS = 1_000L
    /** Ricalcolo della fotocamera pronta ogni tanti tick del supervisore (5 s). */
    private const val CAMERA_TICKS = 5
    /** `output` degli strumenti della lente (DESIGN-fase3-4.md, 7.1). */
    const val OUT_SHOWN = "mostrata sulla lente"
    const val OUT_SHOWN_CHOOSE = "mostrata sulla lente: la scelta arriverà come nota"
    const val OUT_CLEAR = "lente libera"
    const val OUT_CLEAR_OTHER = "tolto quello che avevi mostrato; resta un contenuto mandato da Hermes"
    private const val NOT_SENT_ALERT_MS = 3_000L

    // ── navigazione sulla lente (DESIGN-navigazione.md 1.4, 1.5, 2) ──

    /** `output` di uno strumento della lente con il contenuto in coda per la manovra. */
    const val OUT_DEFERRED = "in coda: lo mostro sulla lente dopo la svolta"
    /** Sveglia del pilota a navigazione attiva: fotogrammi, finestra di manovra, ripresa. */
    private const val NAV_TICK_MS = 1_000L
    /** Tra due disegni (NavInfo e fix arrivano circa a 1 Hz ciascuno). */
    private const val NAV_RENDER_MIN_MS = 800L
    /** Un errore della navigazione resta sulla lente tanto, poi la navigazione non è più attiva. */
    private const val NAV_ERROR_SHOW_MS = 10_000L
    private const val NAV_TAG = "JarvisNavLens"
    /**
     * Manovra "in arrivo" per la mappa piena: la finestra di manovra si apre entro tanti secondi
     * (stima di [ManeuverWindow], sezione 10). Prima 40 s o 450 m, che in città con manovre ogni
     * 150-350 m tenevano la mappa sempre piena (P1 bis del 15/12).
     */
    private const val NAV_BAND_LEAD_S = 3
    /** Mappa piccola dopo tanto di finestra chiusa (prima 4 s: la finestra ora si chiude già 3 s dopo la manovra). */
    private const val NAV_BAND_SHRINK_MS = 1_000L
    /**
     * Collegamento veloce tenuto dopo la fine di una navigazione: niente LOW e MEDIUM avanti e
     * indietro fra due di fila. Era 60 s: dalla 0.7.4 10 s, la lente dopo la fine è spenta (batteria).
     */
    private const val NAV_LINK_GRACE_MS = 10_000L
    /** Prima di aprire la lente il collegamento veloce deve essere su (e la richiesta ACTIVE) da tanto. */
    private const val NAV_LINK_STABLE_MS = 1_000L
    /** Controlli del pilota e del thread principale a navigazione attiva. */
    private const val NAV_WATCH_MS = 2_000L
    /** Un giro del pilota o un'apertura oltre tanto finiscono nel log. */
    private const val NAV_PILOT_STALL_MS = 3_000L
    /** A navigazione attiva il pilota fa un giro almeno al secondo (tick): oltre tanto senza giri è morto o fermo. */
    private const val NAV_PILOT_IDLE_MS = 5_000L
    /** Il thread principale che non risponde da tanto finisce nel log, con dove è fermo. */
    private const val NAV_MAIN_STALL_MS = 3_000L
    /** Stato della richiesta del collegamento veloce concessa dal DAT. */
    private const val LINK_ACTIVE = "ACTIVE"
    /** Primi secondi dopo l'avvio o un ricalcolo: la finestra di manovra è aperta (10 s), si disegna. */
    private const val NAV_FRESH_MS = 12_000L
    /** Oltre questo salto fra due decisioni (pilota fermo) la scadenza non si sposta. */
    private const val NAV_DEFER_STEP_MAX_MS = 5_000L
    private const val NOTE_CONTESTED = "Lente usata da un'altra funzione"
    private const val NOTE_HIDDEN = "Mappa nascosta fino alla prossima manovra"
    /** Card nera ([navDarkCard]): tag, numero del fotogramma (mai usato dal renderer) e lato. */
    private const val NAV_DARK_TAG = "nav:nera"
    private const val NAV_DARK_SEQ = -1L
    private const val NAV_DARK_SIDE = 600
    /** Prima mappa dopo il nero in attesa del collegamento veloce, o card nera da rimandare: ogni quanto si riguarda. */
    private const val NAV_DARK_HOLD_POLL_MS = 200L
    /** Margine del wake lock dopo la fine della navigazione: il tempo di chiudere sessione e collegamento. */
    private const val NAV_END_WAKE_MARGIN_MS = 3_000L
    private const val NAV_INPUT_TAG = "JarvisNavInput"
    /** "Hey Meta, avvia Jarvis" con la mappa nascosta: la mappa resta per tanto anche fuori dalle manovre. */
    private const val NAV_PEEK_MS = 20_000L
    /** Collegamento veloce revocato dal DAT o non disponibile: nuova richiesta dopo tanto. */
    private const val NAV_LINK_RETRY_MS = 30_000L
    /** Sotto questa distanza dalla manovra l'anticipo è solo il ritardo (niente mezzo periodo). */
    private const val NAV_LEAD_NEAR_M = 150
    /** Arrivo con la lente da riaprire: il motore tiene "Sei arrivato" ancora tanto a ogni giro. */
    private const val NAV_ARRIVAL_PENDING_MS = 2_500L
    /** Domanda "Fermo la navigazione?": resta tanto, poi sparisce (vale Annulla). */
    private const val NAV_STOP_ASK_MS = 10_000L
    /** Domanda "Avvio Jarvis Live?" (pinch sulla mappa, 0.7.4): resta tanto, poi torna la mappa. */
    private const val NAV_LIVE_ASK_MS = 8_000L
    /**
     * Guardia globale dei disegni della navigazione (0.7.4): al più tanti al secondo, qualunque sia
     * la sveglia (ritmo normale 1-2 al secondo, più la banda della live). P2 del 15/12: 50.000
     * disegni negli 8 s dell'arrivo.
     */
    private const val NAV_RENDERS_PER_S = 4
    /**
     * Guardia dei giri del pilota della lente (0.7.4): oltre tanti al secondo il giro aspetta.
     * Normale: posizione, NavInfo, tick, ritmo e stato della sessione, sotto i 10 al secondo.
     */
    private const val PILOT_LOOPS_PER_S = 40
    /**
     * "Hey Meta" con la navigazione (0.7.4): la mappa tolta da fuori (Meta AI prende la lente appena
     * sente "Hey Meta", 2-4 s prima del nostro primo segnale) conta come vista per tanto.
     */
    private const val NAV_HEY_META_LOOKBACK_MS = 8_000L
    /**
     * Riapertura chiesta ("Hey Meta", "Riprendi lente"): collegamento veloce chiesto subito per
     * tanto (Meta AI tiene la lente 2-4 s, la salita ne costa circa 2).
     */
    private const val NAV_LINK_HINT_MS = 8_000L
    /** Apertura chiesta (Hey Meta, Riprendi lente, live o turno): si aspetta il collegamento veloce al più tanto. */
    private const val NAV_LINK_WAIT_REQUESTED_MS = 2_000L
    /** Sotto questa stima del ritorno della mappa si guarda se la ripresa è bloccata (chiamata, foto). */
    private const val NAV_LINK_BLOCK_CHECK_S = 12
    /** Contatori della fine della navigazione: dopo tanto, quando il pilota ha già spento la lente. */
    private const val NAV_END_COUNTERS_DELAY_MS = 3_000L
    /** Collegamento veloce chiesto: prima di aprire la lente si aspetta al più tanto che arrivi. */
    private const val NAV_LINK_WAIT_MS = 3_000L
    /** Collegamento veloce chiesto tanto prima che la mappa torni sulla lente (0.7.4). */
    private const val NAV_LINK_PREFETCH_S = 4
    /** Collegamento veloce tenuto ancora tanto dopo che la mappa è sparita dalla lente (0.7.4). */
    private const val NAV_LINK_TAIL_S = 3
    /** Il fotogramma si disegna poco prima che possa partire (anticipo coerente con l'invio). */
    private const val NAV_RENDER_AHEAD_MS = 150L
    /** Fotogramma ridotto in modalità ridotta: 0,8 = 480x416 per la mappa col tasto, 480x240 per la piccola. */
    private const val NAV_REDUCED_SCALE = 0.8f

    private val arbiter = LayeredLensArbiter()
    private val navRecovery = DefaultNavLensRecovery()
    private val navFrames = NavLensFrames()
    private val navSendStats = NavLensFrames.SendStats()
    /** Ritmo degli invii della mappa e ritardo stimato (solo dal pilota della lente). */
    private val navPacer = NavLensPacer()
    /**
     * Ritmo della banda della live (8-10 KiB contro i 40-60 della mappa): misure separate, così
     * cadenza, anticipo e modalità ridotta della mappa non le sporca la banda e viceversa (review
     * della 0.7.1, punto 5).
     */
    private val navStripPacer = NavLensPacer()
    /** Mappa piccola nei tratti dritti, piena vicino alla manovra (decisione di Marco del 15/12). */
    private val navBand = NavBandPolicy(NavBandPolicy.Config(shrinkAfterMs = NAV_BAND_SHRINK_MS))
    /** Misura della mappa dell'ultimo giro: true = piccola ([NavFrameMode.small]). */
    @Volatile private var navCompact = false
    /** Nuova richiesta del collegamento veloce non prima di qui (revocato o non disponibile). */
    private var navLinkRetryAt = 0L
    /** Vista effettiva dell'ultimo disegno (3D scelta ma leggera = 2D), per il log dei cambi. */
    private var navView3dShown: Boolean? = null
    /** "Sei arrivato" già mandato alla lente: il motore lo tiene 8 s da qui. */
    private var navArrivalShown = false
    /** Sveglia del pilota per il prossimo invio della mappa. */
    private var navPaceJob: Job? = null
    /** Ultimo livello del collegamento visto (LOW, MEDIUM...), per il log e la riga `stato`. */
    @Volatile private var navLink: String? = null
    /** Peso dell'ultimo JPEG misurato, per il log dei falliti. */
    @Volatile private var navLastJpegKiB: Int? = null
    /** Mappa chiesta adesso ("Hey Meta"): livello 6 come "mappa sempre" fino a qui. */
    @Volatile private var navPeekUntil = 0L
    /** Il collegamento veloce è già stato aspettato per questa richiesta (pilota e apertura). */
    @Volatile private var navLinkWaited = false
    /**
     * Riapertura chiesta adesso ("Hey Meta" dal primo segnale, "Riprendi lente", mappa a richiesta):
     * fino a qui [NavLinkPolicy] chiede il collegamento veloce, così sale mentre Meta AI tiene
     * ancora la lente e non dentro l'apertura (review della 0.7.4, punto 1).
     */
    @Volatile private var navLinkHintUntil = 0L

    /**
     * Domanda locale sulla mappa: "Fermo la navigazione?" (swipe giù, fuoco su Annulla) o "Avvio
     * Jarvis Live?" (pinch dell'indice, fuoco su Avvia, 0.7.4). Fuoco e scadenza.
     */
    private enum class NavAskKind(val tag: String, val what: String) {
        STOP(LensStatus.NAV_STOP_TAG, "fermo la navigazione?"),
        LIVE(LensStatus.NAV_LIVE_TAG, "avvio Jarvis Live?"),
    }
    private class NavAsk(val kind: NavAskKind, val until: Long, initialFocus: Int) {
        @Volatile var focus = initialFocus
        @Volatile var shownAt = 0L
        fun card(): LensCard = if (kind == NavAskKind.STOP) LensStatus.navStop(focus) else LensStatus.navLive(focus)
    }
    @Volatile private var navAsk: NavAsk? = null
    /** Lente nera fra le manovre e dopo l'arrivo, e le sue misure (solo dal pilota della lente). */
    private val navDark = NavDarkPolicy()
    private val navEndWake: PowerManager.WakeLock by lazy {
        (appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:nav-end")
            .also { it.setReferenceCounted(false) }
    }
    /**
     * CPU sveglia finché il menu Casa è aperto: dal telecomando si apre a telefono bloccato e senza
     * audio, e a CPU ferma la chiusura dopo un minuto, le letture e i comandi resterebbero indietro.
     */
    private val homeWake: PowerManager.WakeLock by lazy {
        (appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:casa")
            .also { it.setReferenceCounted(false) }
    }
    private val navDarkMeter = NavDarkMeter()
    /** La navigazione dell'ultimo giro attivo era a "Sei arrivato": per la coda nera dopo la fine. */
    private var navWasArrived = false
    /** Cosa c'è davvero sulla lente (0.7.4): "Hey Meta" e collegamento veloce. */
    private val navVisibility = NavLensVisibility()
    /** Collegamento veloce solo con la mappa sulla lente, più anticipo e coda (0.7.4). */
    private val navLinkPolicy = NavLinkPolicy(NavLinkPolicy.Config(prefetchS = NAV_LINK_PREFETCH_S, releaseAfterMs = NAV_LINK_TAIL_S * 1_000L))
    private var navLinkWhy = NavLinkPolicy.Why.NONE
    /** Collegamento veloce tenuto in questa navigazione (ms, rilasci già fatti) e inizio della navigazione. */
    private var navLinkHeldMs = 0L
    private var navStartedAt = 0L
    /** Guardie contro i cicli stretti (0.7.4): disegni della navigazione e giri del pilota. */
    private val navRenderGuard = NavRateGuard(NAV_RENDERS_PER_S)
    private val pilotGuard = NavRateGuard(PILOT_LOOPS_PER_S)
    @Volatile private var pilotLoops = 0L
    @Volatile private var navRenders = 0L
    /** Freno già scritto nel log in questa navigazione (una riga per navigazione). */
    private var pilotBrakeLogged = false
    private var renderBrakeLogged = false
    /** Per la riga `stato` ogni 10 s: giri e disegni alla riga prima. */
    private var statLoops = 0L
    private var statRenders = 0L
    private var statPilotDenied = 0L
    private var statRenderDenied = 0L
    /** Navigazione il cui "Sei arrivato" è già disegnato: dopo, ritmo normale (0.7.4). */
    private var navArrivalRenderedId = -1L
    private val navPrefs: NavPrefs by lazy { NavPrefs(appCtx) }
    /** Motore della navigazione, preso all'attach sul thread principale. */
    @Volatile private var navEngine: NavEngine? = null
    @Volatile private var navState: NavState = NavState.Idle
    @Volatile private var navFix: NavFix? = null
    /** Comparsa dello stato Routing e dell'errore (elapsedRealtime). */
    @Volatile private var navRoutingAt = 0L
    @Volatile private var navErrorAt = 0L
    /** Chiave della notifica (stato del motore), aggiornata DOPO [navState]: niente gare fra collector. */
    private val _navNotifyKey = MutableStateFlow("")
    /** Ultima decisione dell'arbitro (solo pilota della lente), per fermare le scadenze in coda. */
    private var lastDecisionAt = 0L
    /** Solo dal pilota della lente: card di navigazione correnti e i loro fotogrammi. */
    private var navFull: LensCard? = null
    private var navStrip: LensCard? = null
    private var navFullInfo: NavFrameInfo? = null
    private var navStripInfo: NavFrameInfo? = null
    private var navRenderedAt = 0L
    /**
     * Card nera della navigazione ("solo vicino alle manovre" fra due manovre, review della 0.7.3 e
     * prova su strada del 16/12): sessione aperta, sulla lente niente. Una sola bitmap opaca per
     * processo, mai ridisegnata, mandata una volta per tratto.
     */
    private val navDarkCard: LensCard? by lazy {
        runCatching {
            val b = Bitmap.createBitmap(NAV_DARK_SIDE, NAV_DARK_SIDE, Bitmap.Config.ARGB_8888)
            b.eraseColor(android.graphics.Color.BLACK)
            // Opaca come i fotogrammi: il DAT la manda in JPEG
            b.setHasAlpha(false)
            LensCard(title = "", kind = LensCard.Kind.NAV, navFrame = b, navSeq = NAV_DARK_SEQ, tag = NAV_DARK_TAG)
        }.getOrNull()
    }
    /** Inizio e fine di ogni navigazione per la lente, dal numero della navigazione (0.7.3). */
    private val navLifecycle = NavLensLifecycle()
    /** Numero della navigazione dello stato in [navState] (dal collector, [NavEngine.navId]). */
    @Volatile private var navStateId = 0L
    /** Apertura della lente con la navigazione, fuori dal pilota (0.7.3). */
    private val navOpener: NavLensOpener by lazy { NavLensOpener(scope, SystemClock::elapsedRealtime) }
    /** Apertura appena finita: il prossimo giro ridisegna subito, senza intervallo minimo. */
    @Volatile private var navForceRender = false
    /** Sessione ricreata: le misure di spostamento ripartono (dal pilota). */
    @Volatile private var navFramesResetPending = false
    /** Fine della navigazione: il collegamento veloce resta fino a qui, poi si rilascia. */
    private var navLinkGraceUntil = 0L
    private var navLinkGraceJob: Job? = null
    /** Da quando il collegamento è veloce (0 = non lo è), dal pilota. */
    @Volatile private var navLinkFastSince = 0L
    /** Giro del pilota in corso da (0 = in attesa) e fase, per il log dei giri lunghi. */
    @Volatile private var pilotBusySince = 0L
    /** Inizio dell'ultimo giro del pilota (0 = mai), per il controllo del pilota morto o fermo. */
    @Volatile private var pilotLastLoopAt = 0L
    @Volatile private var pilotPhase = ""
    /** Disegni falliti di fila (eccezioni nel renderer), per il log. */
    private var navRenderErrors = 0
    private var navRendererUsed = false
    @Volatile private var lastDecision: LensArbiterDecision? = null
    private var lastRecoveryLog: String? = null
    private var navWakeJob: Job? = null
    /** Foto in corso (`capturePhoto`): con la navigazione il pilota non manda niente. */
    private val capturing = AtomicInteger()

    private val _navLensNote = MutableStateFlow<String?>(null)
    /** Lente della navigazione contesa o nascosta, per la notifica ("Riprendi lente"); null = niente. */
    val navLensNote: StateFlow<String?> = _navLensNote.asStateFlow()

    private val _navVoiceOnly = MutableStateFlow(false)
    /**
     * "Solo voce" (notifica, home): la mappa non va sulla lente fino a "Riprendi
     * lente" o alla fine della navigazione, nemmeno nelle finestre di manovra. Niente disegno.
     */
    val navVoiceOnly: StateFlow<Boolean> = _navVoiceOnly.asStateFlow()

    /** Anteprima della lente sul telefono: il fotogramma scelto dall'arbitro, copiato dal pilota. */
    class NavPreview(val bitmap: Bitmap, val detail: String, val atMs: Long)

    /**
     * Schermate che chiedono l'anteprima adesso: copie solo se almeno una la vuole (una copia costa).
     * Un contatore e non un interruttore (0.7.3): una seconda schermata che si chiude non la spegne
     * alla prima.
     */
    private val navPreviewUsers = AtomicInteger()
    val navPreviewWanted: Boolean get() = navPreviewUsers.get() > 0

    /** Sviluppo (navigazione) mostra l'anteprima: da accoppiare con [navPreviewRelease]. */
    fun navPreviewAcquire() {
        navPreviewUsers.incrementAndGet()
        lensKick.trySend(Unit)
    }

    fun navPreviewRelease() {
        navPreviewUsers.updateAndGet { (it - 1).coerceAtLeast(0) }
    }
    private val _navPreview = MutableStateFlow<NavPreview?>(null)
    val navPreview: StateFlow<NavPreview?> = _navPreview.asStateFlow()
    /** Solo dal pilota: ultimo fotogramma copiato per l'anteprima. */
    private var navPreviewSeq = -1L

    /** Sveglia il pilota della lente (card nuova, stato della sessione, scadenza): conflated. */
    private val lensKick = Channel<Unit>(Channel.CONFLATED)
    /** Ultimo stato visto: serve "turno o live in corso" quando la lente si spegne. */
    @Volatile private var busyNow = false
    private var offTimer: Job? = null
    private var lensTestJob: Job? = null

    private val mic = MicRecorder()
    private var liveAudio: LocalLiveAudio? = null
    private var loops: List<Job> = emptyList()
    /** Il pilota della lente fra i [loops], per il controllo del pilota morto. */
    @Volatile private var pilotJob: Job? = null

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
        // Diario remoto (versione dell'app, canale Hey Meta, rotta della live) prima di tutto
        RemoteDiary.init(appCtx)
        GlassesSdk.init(appCtx)
        // Canale "Hey Meta, apri Jarvis": aperto appena il DAT è pronto e Jarvis registrata
        HeyMeta.init(appCtx)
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
            onRouteEnter = RemoteDiary::liveAudio,
        ) { f -> c.feedMicFrame(f) }
        liveAudio = la
        c.liveAudio = la
        // Fotocamera degli occhiali: `video` nell'offer solo se è disponibile (permesso in Meta AI,
        // preferenza), e lo `snapshot` dell'hub la apre a richiesta
        val cam = camera
        c.snapshotProvider = { fresh, budgetMs -> cam.snapshot(fresh, budgetMs) }
        c.toolHandler = ::onToolCall
        c.confirmHandler = confirmHooks
        c.liveVideo = {
            // Sul thread dell'hub subito prima dell'offer (non su quello della WebSocket
            // dell'orchestrator): il permesso mai letto si rilegge qui, al più 500 ms
            val on = cam.availableNow()
            if (on) Log.i(TAG, "live con la fotocamera degli occhiali: video:true nell'offer")
            else Log.w(TAG, "live senza fotocamera (video non nell'offer): ${cam.unavailableReason() ?: "permesso non letto in tempo"}")
            on
        }
        scope.launch { cam.refreshPermission() }
        // Posizione del telefono nell'offer (`geo`), sul thread dell'hub: al più 1,5 s dall'inizio
        // della lettura, che di solito è partita già all'ingresso Live ([PhoneGeo.prefetch])
        c.liveGeo = { PhoneGeo.forOffer(appCtx) }
        // Motore della navigazione sul thread principale (Nav.engine lo crea al primo uso): qui se
        // ne leggono solo stato e posizione
        navEngine = runCatching { Nav.engine(appCtx) }
            .onFailure { Log.w(TAG, "motore della navigazione non disponibile: ${it.javaClass.simpleName}") }
            .getOrNull()
        // Riga `stato` della navigazione: collegamento, cadenza, ritardo stimato, modalità ridotta
        NavMetrics.lensStatus = { if (navActive()) navLensStatus() else null }
        // Processo morto a navigazione reale in corso (DESIGN 1.8): "Navigazione interrotta"
        runCatching { if (navEngine?.interrupted() != null) NavNotification.postInterrupted(appCtx) }
        // Comandi arrivati prima (o rimasti da un service precedente) non valgono più
        while (inputQueue.tryReceive().isSuccess) Unit
        taps.reset()
        _attached.value = true
        startLoops()
        consumePendingStart()
    }

    /** Ingresso in attesa del service col microfono (dal tile o dalla home): parte adesso se c'è tutto. */
    private fun consumePendingStart() {
        if (!_attached.value) return
        // Il menu Casa non vuole il microfono
        val mode = pendingStart.take { _micArmed.value || it == Mode.HOME } ?: return
        start(mode)
    }

    /**
     * Azione "Occhiali: parla" o "Occhiali: live" della notifica (o "tocca per avviare"). Il riarmo
     * del service che la precede può aver appena avviato un ingresso in attesa: in quel caso è la
     * stessa intenzione e non vale come tocco (che chiuderebbe quello appena partito).
     */
    fun startFromNotification(mode: Mode): Boolean {
        if (mode == Mode.HOME) return openHome("notifica")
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
        c.liveGeo = null
        c.toolHandler = null
        c.confirmHandler = null
        confirm = null
        homeFlow.close("service fermato")
        refreshWide()
        clearContent("service fermato")
        // La scelta della navigazione a voce senza servizio non si vede più
        NavVoiceFlow.peek()?.onCancel(HubClient.VIA_REMOTE, "service fermato")
        _healthWarning.value = null
        camera.stop()
        // Apertura della navigazione in corso: interrotta (GlassesSession smonta quello che aveva aperto)
        navOpener.cancel()
        session.close()
        // Il collegamento veloce lo rilascia il pilota, che qui è appena stato fermato: con la
        // navigazione attiva o nell'attesa dopo la fine resterebbe chiesto fino al prossimo avvio
        val pilot = pilotJob
        scope.launch {
            pilot?.join()
            if (!_attached.value && GlassesLinkBoost.active) releaseNavLink(SystemClock.elapsedRealtime(), "service fermato")
        }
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
        } else {
            c.dropQuickCommand()   // a riposo, ma la live chiesta prima potrebbe ancora aprirsi
        }
    }

    /**
     * Avvia un turno o una live dagli occhiali (bottone, notifica, tile, telecomando, tasto di
     * cattura). Se c'è già un turno o una live, vale come un tap (la chiude o la fa avanzare).
     * false = service non attivo, oppure service senza il tipo microphone: un turno o una live
     * nuovi non partono, perché a telefono bloccato Android silenzierebbe la registrazione e dopo
     * 6-12 s toglierebbe la rotta HFP (fase 0, T3). [askTapIfNoMic] = in quel caso mostra la
     * notifica "tocca per avviare", il cui tocco dà il microfono anche da bloccato (T6b). [via] =
     * da dove parte una live ([LiveWake.VIA_TAP], [LiveWake.VIA_HEY_META], [LiveWake.VIA_WEBAPP]):
     * finisce nel live_start, nell'offer e nel diario.
     */
    fun start(mode: Mode, askTapIfNoMic: Boolean = false, via: String = LiveWake.VIA_TAP): Boolean {
        if (mode == Mode.HOME) return openHome("app o tile")
        // Il controller solo con il service attaccato (cioè con JarvisRuntime già pronto)
        val noMic = when {
            !_attached.value -> "service non attivo"
            !isBusy() && !_micArmed.value -> "service senza microfono"
            else -> null
        }
        if (noMic != null) {
            Log.w(TAG, "ingresso occhiali $mode non avviato: $noMic")
            RemoteDiary.log("start", "mode" to mode, "via" to via, "started" to false, "why" to noMic)
            if (askTapIfNoMic && ::appCtx.isInitialized) GlassesActions.notifyTapToStart(appCtx, mode)
            return false
        }
        // Avviato: un ingresso in attesa non deve ripartire al prossimo riarmo
        pendingStart.onStarted()
        // Con la navigazione la lente può essere in attesa di ripresa o contesa: Marco la vuole adesso
        if (navActive()) navRecovery.onUserOpen(SystemClock.elapsedRealtime())
        val c = controller
        val idle = !isBusy()
        // Un turno o una live nuovi partirebbero nascosti sotto il menu Casa
        if (idle) homeFlow.close("avvio di Jarvis")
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
        // Posizione del telefono letta mentre l'orchestrator risponde: l'offer la trova pronta
        if (idle && mode == Mode.LIVE) PhoneGeo.prefetch(appCtx)
        Log.i(TAG, "ingresso occhiali $mode (idle=$idle, via $via)")
        RemoteDiary.log("start", "mode" to mode, "via" to via, "started" to true, "idle" to idle)
        // Chiedi (telecomando, notifica, tile) = SEMPRE il turno classico, anche con live_on_wake
        // acceso per il device; la live solo da un ingresso Live esplicito
        if (mode == Mode.LIVE) c.requestLive(via) else c.ask()
        return true
    }

    /**
     * Turno o live degli occhiali in corso (un ingresso adesso varrebbe come un tap). NON conta la
     * navigazione: lo usano l'avvio a voce, il telecomando e lo stato verso glasses-remote, per cui
     * "occupato" vuol dire che una live nuova non parte. Per "il service serve ancora" c'è
     * [isBusyOrNavigating].
     */
    fun isBusy(): Boolean {
        val c = controller
        return c.liveHub.value || (c.state.value != HeadState.IDLE && c.state.value != HeadState.ERROR)
    }

    /** Navigazione attiva (guida, calcolo del percorso, arrivo, errore appena successo). */
    fun navActive(): Boolean = navActiveAt(SystemClock.elapsedRealtime())

    /**
     * Turno, live o navigazione in corso: il foreground service non va fermato (compito 12,
     * `onRearmFailed` di DatGlassesBridge, finestra calda del telecomando).
     */
    fun isBusyOrNavigating(): Boolean = isBusy() || navActive() || NavVoiceFlow.peek()?.active() == true || homeFlow.active()

    /** "Riprendi lente" (notifica, Web App): via contesa e lente nascosta, si riapre appena si può. */
    fun resumeNavLens() {
        NavLog.i(NAV_TAG, "riprendi lente della navigazione")
        _navVoiceOnly.value = false
        navRecovery.onResumeRequested(SystemClock.elapsedRealtime())
        navLinkHintUntil = SystemClock.elapsedRealtime() + NAV_LINK_HINT_MS
        lensKick.trySend(Unit)
    }

    /**
     * Testo della notifica del servizio a navigazione attiva (titolo, riga), null = nessuna
     * navigazione. Senza destinazione: la notifica si vede sulla schermata di blocco.
     */
    fun navNotificationText(): Pair<String, String>? {
        if (!_attached.value || !navActive()) return null
        val title = when (val st = navState) {
            NavState.Idle -> return null
            is NavState.Routing -> "JARVIS: calcolo il percorso"
            is NavState.Guiding -> if (st.rerouting) "JARVIS: ricalcolo il percorso" else "JARVIS: navigazione attiva"
            is NavState.Arrived -> "JARVIS: arrivato"
            is NavState.Error -> "JARVIS: navigazione non riuscita"
        }
        val line = when {
            _navVoiceOnly.value -> "Solo voce: mappa tolta dalla lente"
            _navLensNote.value != null -> _navLensNote.value!!
            navPrefs.lensMode == LensNavMode.MANEUVERS_ONLY -> "Mappa sulla lente vicino alle manovre"
            else -> "Mappa sulla lente"
        }
        return title to line
    }

    /** "Solo voce": via la mappa dalla lente per il resto della navigazione (la voce continua). */
    fun navVoiceOnlyOn() {
        if (!navActive()) return
        NavLog.i(NAV_TAG, "navigazione solo voce: mappa tolta dalla lente fino a \"Riprendi lente\"")
        _navVoiceOnly.value = true
        lensKick.trySend(Unit)
    }

    /** Nasconde la navigazione dalla lente fino alla prossima manovra (la voce continua). */
    fun hideNavLens(why: String = "telefono") {
        if (!navActive()) return
        NavLog.i(NAV_TAG, "navigazione nascosta dalla lente fino alla prossima manovra ($why)")
        navRecovery.onHideRequested(SystemClock.elapsedRealtime())
        navPeekUntil = 0L
        lensKick.trySend(Unit)
    }

    /**
     * Navigazione attiva, nessun turno né live, e la mappa NON è sulla lente: spenta o nera fra le
     * manovre ("solo vicino alle manovre"), nascosta (medio), "Solo voce", contesa, o non ancora
     * aperta. "Hey Meta, avvia Jarvis" allora la riporta ([showNavMap]); la live parte solo se la
     * mappa piena, piccola o "Sei arrivato" erano davvero sulla lente (0.7.4, P2 del 15/12: alle
     * 18:08 e 18:09 la live è partita con la lente nera o spenta perché si guardava la decisione
     * dell'arbitro, "livello NAV", non la lente). Si guarda l'ultima card mandata con la sessione
     * pronta ([NavLensVisibility]); una mappa tolta da fuori mentre la volevamo (Meta AI prende la
     * lente appena sente "Hey Meta") vale come vista per [NAV_HEY_META_LOOKBACK_MS]. HeyMeta lo
     * legge una volta, al primo segnale.
     */
    fun navMapHidden(): Boolean {
        if (!navActive()) return false
        val now = SystemClock.elapsedRealtime()
        // In tutti e due i casi la lente si riapre (mappa o banda della live): collegamento veloce
        // chiesto da adesso, mentre Meta AI tiene ancora la lente (review della 0.7.4, punto 1)
        navLinkHintUntil = now + NAV_LINK_HINT_MS
        lensKick.trySend(Unit)
        val askLive = navAsk?.takeIf { now < it.until }?.kind == NavAskKind.LIVE
        val why = navMapHiddenWhy(now)
        val lost = navVisibility.lostAgoMs(now)
        // Una riga per ogni "Hey Meta" con la navigazione (review della 0.7.3, punto 10); quanto
        // prima Meta AI ha tolto la mappa anche quando torna la mappa, per tarare il margine
        NavLog.i(NAV_TAG, "Hey Meta con la navigazione: " + (why?.let {
            "mappa non sulla lente ($it" + (lost?.let { ms -> ", mappa tolta da fuori $ms ms fa" } ?: "") + "), la riporto"
        } ?: when {
            isBusy() -> "turno o live in corso, avvio Jarvis"
            askLive -> "domanda \"avvio Jarvis Live?\" sulla lente, vale come sì: avvio Jarvis"
            navVisibility.mapNow() -> "mappa sulla lente, avvio Jarvis"
            else -> "mappa sulla lente fino a $lost ms fa (tolta da fuori), avvio Jarvis"
        }))
        return why != null
    }

    /** Perché la mappa non è sulla lente, null = c'è (o c'era un attimo fa), oppure turno o live. */
    private fun navMapHiddenWhy(now: Long): String? {
        if (isBusy()) return null
        // Domanda sulla mappa (review della 0.7.4, punto 7): "Avvio Jarvis Live?" vale come sì,
        // "Fermo la navigazione?" si toglie e torna la mappa. Prima restava sopra la mappa riportata
        navAsk?.takeIf { now < it.until }?.let { a ->
            navAsk = null
            lensKick.trySend(Unit)
            return if (a.kind == NavAskKind.LIVE) null else "domanda di stop sulla lente, la tolgo"
        }
        if (navVisibility.mapRecently(now, NAV_HEY_META_LOOKBACK_MS)) return null
        val d = lastDecision
        return when {
            navState is NavState.Arrived -> if (navRecovery.hidden) "arrivo chiuso col medio" else "arrivo non ancora sulla lente"
            navRecovery.hidden -> "chiusa col medio fino alla prossima manovra"
            _navVoiceOnly.value && now >= navPeekUntil -> "solo voce"
            navRecovery.contested(now) -> "lente usata da un'altra funzione"
            navVisibility.darkNow() || d?.card?.tag == NAV_DARK_TAG -> "lente nera fra le manovre"
            session.status.value != GlassesSession.Status.READY ->
                if (navPrefs.lensMode == LensNavMode.MANEUVERS_ONLY) "lente spenta, solo vicino alle manovre" else "lente spenta"
            else -> "sulla lente c'è altro (${d?.layer ?: "?"})"
        }
    }

    /**
     * Riporta la mappa sulla lente adesso ("Hey Meta, avvia Jarvis" con la mappa nascosta, [via] per
     * il log): via nascosta e contesa, riapertura senza l'attesa e senza il blocco "Hey Meta" (la
     * risposta a Meta AI è appena partita), e per [NAV_PEEK_MS] la mappa resta anche fuori dalle
     * manovre ("solo vicino alle manovre") e con "Solo voce", che resta acceso (solo "Riprendi
     * lente" lo spegne).
     */
    fun showNavMap(via: String) {
        if (!navActive()) return
        homeFlow.close("mappa a richiesta")
        val now = SystemClock.elapsedRealtime()
        NavLog.i(NAV_TAG, "mappa sulla lente a richiesta ($via)" + if (_navVoiceOnly.value) ", per ${NAV_PEEK_MS / 1000} s (resta \"Solo voce\")" else "")
        navRecovery.onResumeRequested(now, force = true)
        navPeekUntil = now + NAV_PEEK_MS
        navLinkHintUntil = maxOf(navLinkHintUntil, now + NAV_LINK_HINT_MS)
        lensKick.trySend(Unit)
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
        homeFlow.close("Chiudi di Jarvis")
        autoOff.dismiss()
        val c = controller
        val wasBusy = isBusy()
        when {
            c.liveHub.value -> c.endLiveSession()
            c.state.value != HeadState.IDLE -> c.stopEverything()
            else -> c.dropQuickCommand()   // a riposo: un comando veloce ancora senza esito non deve aprire la live
        }
        if (navActive()) {
            // La navigazione resta: chiude live o turno, e senza nessuno dei due nasconde la mappa
            // fino alla prossima manovra. La sessione la decide il pilota (NAV, oppure chiusa).
            if (!wasBusy) hideNavLens("Chiudi")
        } else {
            session.close()
        }
        lensKick.trySend(Unit)
    }

    /**
     * Tasto "Chiudi" della card sulla lente (onClick del Display). Fase 0 (T8): Select e onClick
     * non arrivano mai entrambi per lo stesso gesto (con Inputs attiva e touchpad chiesto l'onClick
     * non scatta), quindi niente deduplica.
     */
    private fun onCardButton(card: LensCard) {
        // "Chiudi" della lista della navigazione a voce: annulla la scelta
        if (NavPickCards.pickOf(card.tag) != null) {
            NavLog.i(NavVoiceFlow.TAG, "tasto Chiudi della scelta")
            NavVoiceFlow.peek()?.onCancel(HubClient.VIA_LENS_CLICK, "chiudi")
            return
        }
        // Menu Casa: "Indietro", o "Chiudi" alla radice
        if (HomeCards.isHome(card)) {
            homeFlow.onItem(card, card.items.size)
            return
        }
        // La mappa piena non ha più tasti dalla 0.7.3 (niente "Nascondi"): un onClick vecchio non fa niente
        if (card.kind == LensCard.Kind.NAV) {
            NavLog.i(NAV_INPUT_TAG, "tasto della mappa: niente (la mappa si chiude col medio)")
            return
        }
        if (card.kind == LensCard.Kind.NAV_STRIP && !isBusy()) {
            // Banda con la risposta finale a riposo: via la risposta, resta la navigazione
            Log.i(TAG, "tasto Chiudi della banda: risposta tolta, resta la navigazione")
            autoOff.dismiss()
            lensKick.trySend(Unit)
            return
        }
        if (card.kind == LensCard.Kind.CARD || card.kind == LensCard.Kind.LIST) {
            Log.i(TAG, "tasto Chiudi del contenuto ${card.tag}")
            clearContent("Chiudi", card.tag)
            return
        }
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
        // Scelta della navigazione a voce sulla lente: il medio annulla solo lei (DESIGN-nav-voce.md
        // 3.4.4), la live o il turno continuano e con "Cambio destinazione?" anche la navigazione
        if (navPickVisible() && NavVoiceFlow.peek()?.onCancel(HubClient.VIA_NEURAL_BAND, "medio") == true) {
            NavLog.i(NavVoiceFlow.TAG, "sessione chiusa dagli occhiali con la scelta sulla lente: scelta annullata, resta il resto")
            lensKick.trySend(Unit)
            return
        }
        // Menu Casa sulla lente: il medio chiude solo lui, live e navigazione restano. Coperto dalla
        // manovra il medio era per la mappa: si chiude il menu e il resto va come sempre
        if (homeFlow.active()) {
            val covered = homeCovered()
            homeFlow.onWearerClose()
            if (!covered) {
                lensKick.trySend(Unit)
                return
            }
        }
        if (navActive() && navDarkLost("chiusa dagli occhiali")) return
        if (navActive()) {
            // DESIGN 2, punto 5: chiude la live come sempre, la navigazione passa a "lente nascosta
            // fino alla prossima finestra di manovra" (va bene sia se è stato Marco sia Meta AI)
            NavLog.i(NAV_TAG, "sessione chiusa dagli occhiali con la navigazione attiva: chiudo live o turno, mappa nascosta fino alla prossima manovra")
            navRecovery.onLensLost(SystemClock.elapsedRealtime(), LensLossCause.WEARER)
            autoOff.dismiss()
            val c = controller
            when {
                c.liveHub.value -> c.endLiveSession()
                c.state.value != HeadState.IDLE -> c.stopEverything()
                else -> c.dropQuickCommand()   // come closeFromLens
            }
            lensKick.trySend(Unit)
            return
        }
        Log.i(TAG, "sessione chiusa dagli occhiali: chiudo live o turno senza riaggancio")
        closeFromLens()
    }

    /**
     * Sessione finita mentre la lente era nera fra due manovre: era già spenta, quindi non è la
     * chiusura della mappa (né della live in silenzio, che prima in quei tratti non aveva una
     * sessione da perdere). Niente "nascosta", contesa o attesa: la mappa torna alla prossima
     * manovra e la sessione non si riapre per il nero, quindi il medio chiude davvero. true = era
     * questo caso.
     */
    private fun navDarkLost(why: String): Boolean {
        if (!navKeepDark() || !navVisibility.darkNowOrLost()) return false
        NavLog.i(NAV_TAG, "sessione finita con la lente nera ($why): era già spenta, la mappa torna alla prossima manovra")
        navRecovery.onDarkLost(SystemClock.elapsedRealtime())
        lensKick.trySend(Unit)
        return true
    }

    /** Back con la lente nera: gli occhiali tornano a Meta come col medio, la mappa torna alla prossima manovra. */
    private fun releaseNavDark() {
        NavLog.i(NAV_TAG, "lente nera lasciata col Back: la mappa torna alla prossima manovra")
        navRecovery.onDarkLost(SystemClock.elapsedRealtime())
        scope.launch { lensOff(session, navOn = true) }
    }

    /** Lente persa a navigazione attiva (GlassesSession non la riaggancia): decide NavLensRecovery. */
    private fun onNavLensLost(cause: LensLossCause) {
        if (navDarkLost("$cause")) return
        NavLog.i(NAV_TAG, "lente persa con la navigazione attiva ($cause): ripresa secondo la regola comune")
        navRecovery.onLensLost(SystemClock.elapsedRealtime(), cause)
        lensKick.trySend(Unit)
    }

    // ── comandi degli occhiali (Inputs) ─────────────────────────────────────

    /** Interruttore "Usa i comandi degli occhiali": vale subito sulla sessione aperta. */
    fun setGlassesControls(enabled: Boolean) {
        prefs.glassesControls = enabled
        session.refreshInputs()
        if (!enabled) {
            taps.reset()
            homeAims.clear()
            appMuted.value = false
        }
    }

    private fun handleCmd(cmd: Cmd) {
        when (cmd) {
            is Cmd.Input -> handleInput(cmd.input)
            is Cmd.SingleTap -> {
                val aim = homeAims.remove(cmd.token)
                if (cmd.token == TAP_FROM_CARD || taps.expire(cmd.token)) {
                    if (cmd.token == TAP_FROM_CARD) runTap(GlassesControls.Tap.SINGLE, "tasto della card", null)
                    else runTap(GlassesControls.Tap.SINGLE, "tocco singolo", SelectClassifier.TOUCHPAD, aim)
                }
            }
        }
    }

    private fun handleInput(input: GlassesInput) {
        if (input is GlassesInput.Drag) return   // ignorato (e non chiesto): niente log per campione
        if (!prefs.glassesControls) {
            Log.i(TAG, "comando occhiali $input ignorato: comandi spenti nelle impostazioni")
            return
        }
        if (input is GlassesInput.Nav && navOnOverlay(input.direction)) return
        // Back (medio come tasto, touchpad) sulla scelta della navigazione a voce: annulla solo lei
        if (input is GlassesInput.Back && navPickVisible() &&
            NavVoiceFlow.peek()?.onCancel(ConfirmFocus.sourceOf(input.source), "back") == true
        ) {
            lensKick.trySend(Unit)
            return
        }
        if (homeFlow.active()) {
            if (input is GlassesInput.Capture) {
                NavLog.i(HomeMenuFlow.TAG, "tasto di cattura ignorato: menu aperto")
                return
            }
            if (input is GlassesInput.Back && !homeCovered()) {
                homeFlow.onDoubleTap()
                return
            }
        }
        if (input is GlassesInput.Nav && navActive()) {
            val c = controller
            val a = GlassesControls.decideNavSwipe(
                input.direction, lastDecision?.layer, isBusy(), session.status.value == GlassesSession.Status.READY,
                home = prefs.home,
            )
            if (a != null) {
                NavLog.i(NAV_INPUT_TAG, "swipe ${input.direction} (${input.source}) sulla mappa: $a")
                runAction(a)
                return
            }
            NavLog.i(NAV_INPUT_TAG, "swipe ${input.direction} (${input.source}) con la navigazione, livello ${lastDecision?.layer}: come senza (live ${c.liveHub.value})")
        }
        if (input is GlassesInput.Back && navActive()) {
            val a = GlassesControls.decideNavBack(
                lastDecision?.layer, isBusy(), controller.liveHub.value, dark = navKeepDark() && navVisibility.darkNow(),
            )
            if (a != null) {
                NavLog.i(NAV_INPUT_TAG, "Back (${input.source}) sulla mappa: $a")
                runAction(a)
                return
            }
        }
        if (input is GlassesInput.Select) {
            // Menu Casa: la riga toccata è quella sulla lente adesso, non quella di quando il tocco
            // del touchpad viene riconosciuto (530 ms dopo, magari con uno swipe in mezzo)
            val aim = if (homeFlow.active()) homeFlow.mira(homeSeen()) else null
            when (val r = taps.onSelect(input.source, input.timestampMs)) {
                SelectClassifier.Result.Single -> runTap(GlassesControls.Tap.SINGLE, "Select ${input.source}", input.source, aim)
                SelectClassifier.Result.Double -> runTap(GlassesControls.Tap.DOUBLE, "doppio tocco", input.source)
                SelectClassifier.Result.Ignored -> Log.i(TAG, "Select dopo un doppio tocco: ignorato")
                is SelectClassifier.Result.Pending -> {
                    if (aim != null) homeAims[r.token] = aim
                    scope.launch {
                        delay(taps.pendingDelayMs)
                        inputQueue.trySend(Cmd.SingleTap(r.token))
                    }
                }
            }
            return
        }
        val c = controller
        // In live il tasto di cattura scatta solo se l'hub di questa live usa la fotocamera
        // (offer con video, accept che non l'ha rifiutata): altrimenti la foto non servirebbe
        val action = GlassesControls.decide(
            input, c.liveHub.value, c.state.value, camera.available() && c.liveVideoActive, homeSwipe = homeSwipeReady(),
        )
        Log.i(TAG, "comando occhiali $input: $action")
        runAction(action)
    }

    /** [source] = InputSource del gesto (CAPTOUCH, NEURAL_BAND), null = tasto della card. */
    private fun runTap(tap: GlassesControls.Tap, what: String, source: String?, aim: HomeMenuFlow.Mira? = null) {
        if (tapOnOverlay(tap, what, source, aim)) return
        // Eco del gesto che ha appena risposto a una conferma (il pinch della band che arriva anche
        // come onClick, o il secondo tocco di un doppio lento): non deve spegnere il microfono né,
        // con la navigazione, nascondere la mappa dopo "Annulla" (review della 0.7.1, punto 13)
        val sinceAnswer = SystemClock.elapsedRealtime() - confirmAnsweredAt
        if (tap == GlassesControls.Tap.SINGLE && sinceAnswer in 0 until ConfirmFocus.ECHO_MS) {
            Log.i(TAG, "$what $sinceAnswer ms dopo la risposta alla conferma: ignorato")
            return
        }
        // Navigazione con la mappa sulla lente, senza live né turno: il pinch dell'indice (o il tocco)
        // chiede "Avvio Jarvis Live?" (0.7.4, richiesta di Marco), il doppio tocco non fa niente; la
        // mappa si chiude col medio (Back di sistema) e torna alla manovra dopo. Sulla lente nera e
        // su "Sei arrivato" il pinch non fa niente. Conferme, domande sulla mappa e contenuti li ha già presi
        // tapOnOverlay; con la live i gesti restano quelli della live (il doppio tocco chiude la
        // live, non la navigazione).
        if (navActive()) {
            val c = controller
            val ready = session.status.value == GlassesSession.Status.READY
            val a = GlassesControls.decideNavTap(
                tap, lastDecision?.layer, isBusy(), ready, c.liveHub.value, c.state.value,
                // "Sei arrivato" non è la mappa: all'arrivo il pinch non chiede la live (la navigazione finisce)
                mapVisible = navVisibility.mapNow() && navState !is NavState.Arrived,
            )
            NavLog.i(NAV_INPUT_TAG, "$what ($tap, ${source ?: "tasto"}) con la navigazione, livello ${lastDecision?.layer}: $a")
            runAction(a)
            return
        }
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
                    scope.launch { capture() }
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
            GlassesControls.Action.HIDE_NAV -> hideNavLens("gesto")
            GlassesControls.Action.RELEASE_DARK -> releaseNavDark()
            GlassesControls.Action.ASK_STOP_NAV -> askStopNav()
            GlassesControls.Action.ASK_START_LIVE -> askStartLive()
            GlassesControls.Action.OPEN_HOME -> openHome("swipe")
            GlassesControls.Action.NONE -> {}
        }
    }

    /**
     * Tasto di cattura in live o nel turno: foto nitida (capturePhoto, HEIC scalato a 1024 px) che
     * il prossimo `guarda` dell'hub usa al posto del fotogramma dello stream. C4: con `look` preso
     * dall'hub la foto va subito a Gemini (l'hub gli fa chiamare `guarda` e commentare); con un hub
     * che non lo conosce resta l'avviso di chiedere.
     */
    private fun look() {
        showNotice("Scatto la foto...", NOTICE_MS * 3)
        scope.launch {
            val ok = capture()
            // In pausa (muto o sessione in pausa) l'hub direbbe a Gemini solo "in pausa": niente look
            val paused = appMuted.value || session.pausedWithoutLens.value
            when {
                !ok -> showNotice(GlassesControls.NO_CAMERA_NOTICE)
                paused -> showNotice("Foto pronta: riattiva con un tocco e chiedimi cosa vedi")
                controller.sendLook() -> showNotice("Foto a Jarvis: guardo")
                else -> showNotice("Foto pronta: chiedimi cosa vedi")
            }
        }
    }

    /**
     * Foto nitida ([GlassesCamera.detailPhoto], cioè `capturePhoto`). Durante il trasferimento il
     * DAT trattiene gli aggiornamenti della lente e li applica a raffica dopo (known issues): con
     * la navigazione il pilota non manda niente finché dura, e alla fine riparte con l'ultimo
     * fotogramma.
     */
    private suspend fun capture(): Boolean {
        capturing.incrementAndGet()
        try {
            return camera.detailPhoto()
        } finally {
            capturing.decrementAndGet()
            lensKick.trySend(Unit)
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
        // Con la navigazione un contenuto in coda per la manovra non si vede: Back non lo butta
        if (content != null && contentVisible()) {
            clearContent("Back")
            return
        }
        val c = controller
        val busy = c.liveHub.value || (c.state.value != HeadState.IDLE && c.state.value != HeadState.ERROR)
        if (busy) {
            autoOff.hide()
        } else {
            autoOff.dismiss()
            c.dropQuickCommand()   // come closeFromLens
            // Con la navigazione la sessione la decide il pilota (resta la mappa)
            if (navActive()) Log.i(TAG, "tocco o Back a riposo con la navigazione: resta la mappa")
            else session.close()
        }
        lensKick.trySend(Unit)
    }

    /** Swipe: pagina precedente o successiva di una card lunga; il tempo di lettura riparte. */
    private fun page(delta: Int) {
        val cnt = content?.takeIf { contentVisible() }
        val card = if (cnt != null && !cnt.choose) {
            cnt.until = SystemClock.elapsedRealtime() + cnt.ttlMs
            cnt.card
        } else {
            autoOff.current() ?: return
        }
        autoOff.extend()
        val n = LensStatus.pageCount(card)
        if (n > 1) {
            val next = (pageIndex + delta).coerceIn(0, n - 1)
            if (next != pageIndex) pageChangedAt = SystemClock.elapsedRealtime()
            pageIndex = next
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
        // `video{on, paused, reason}` all'hub lo decide CameraHold (evaluateCamera)
        cameraKick.trySend(Unit)
    }

    /**
     * Card da tenere sulla lente adesso. Con i comandi attivi alla pagina scelta (Nav su e giù) e
     * con l'eventuale avviso nel meta; senza, la card tagliata com'è (come nella 0.5.0).
     */
    private fun currentCard(): LensCard? {
        val now = SystemClock.elapsedRealtime()
        val alertCard = alert?.takeIf { now < it.second }?.first
        val conf = confirm?.takeIf { now < it.until }
        val cnt = content?.takeIf { now < it.until }
        val contentCard = cnt?.let { c ->
            when {
                c.choose -> c.card.copy(focus = c.focus)
                controlsActive() -> LensStatus.page(c.card, pageIndex)
                else -> c.card
            }
        }
        val nav = navLensInput(now)
        // Niente navigazione o arrivo: la domanda sparisce ("Sei arrivato" non resta coperto per
        // tutta la sua durata, review della 0.7.4 punto 7)
        if (nav == null || (navState is NavState.Arrived && navAsk != null)) {
            if (navAsk != null && nav != null) NavLog.i(NAV_INPUT_TAG, "domanda \"${navAsk?.kind?.what}\" tolta: arrivo")
            navAsk = null
        }
        val ask = navAsk?.takeIf { now < it.until }
        // Scelta della navigazione a voce: al livello conferma se non c'è una conferma L3 (la
        // sicurezza vince e la scelta aspetta dietro), DESIGN-nav-voce.md 3.4.5
        val pickCard = if (conf == null) navPickCard else null
        val input = LensArbiterInput(
            nowMs = now,
            nav = nav,
            alert = alertCard,
            confirm = conf?.let { LensStatus.confirm(it.id, it.text, it.focus, controlsActive()) } ?: pickCard,
            confirmSinceMs = conf?.at ?: if (pickCard != null) navPickSince else 0L,
            // Il menu Casa copre un contenuto, che intanto aspetta o scade come sempre
            content = homeCard ?: contentCard,
            contentChoose = homeCard != null || cnt?.choose == true,
            live = statusCard(now),
            liveActive = isBusy(),
            urgent = ask?.card(),
        )
        var d = arbiter.decide(input)
        // Manovra nuova, finestra che si apre o arrivo: la mappa nascosta torna (sezione 9: nascosta
        // dentro la finestra torna al passo dopo anche se la finestra non si chiude mai). "Solo voce"
        // resta: la manovra non la riporta (l'arrivo sì, vedi navLensInput).
        val st = navState
        if (nav != null && navRecovery.onManeuver(now, NavManeuverKey.of(st), d.maneuverWindow, st is NavState.Arrived) &&
            !_navVoiceOnly.value
        ) {
            NavLog.i(NAV_TAG, if (st is NavState.Arrived) "arrivo: la mappa nascosta torna sulla lente" else "manovra: la mappa nascosta torna sulla lente")
            d = arbiter.decide(input.copy(nav = navLensInput(now)))
        }
        val before = lastDecision
        lastDecision = d
        // Tenuti dietro la manovra: la scadenza non corre finché aspettano (contenuto "in coda: lo
        // mostro dopo la svolta", avviso di 8 s), così compaiono davvero dopo
        val dt = now - lastDecisionAt
        lastDecisionAt = now
        if (nav != null && before != null && dt in 1..NAV_DEFER_STEP_MAX_MS) {
            if (before.contentDeferred) {
                if (homeCard != null) homeFlow.holdTtl(dt) else content?.let { c -> c.until += dt }
            }
            // La scelta dietro la manovra non scade intanto (come gli avvisi trattenuti)
            if (before.confirmDeferred && conf == null && pickCard != null) NavVoiceFlow.peek()?.holdTtl(dt)
            if (before.alertDeferred) alert?.let { a -> if (now < a.second + dt) alert = a.first to a.second + dt }
        }
        // Nota della notifica: nascosta o contesa, ricalcolata a ogni decisione (non solo all'apertura)
        _navLensNote.value = when {
            nav == null -> null
            navRecovery.contested(now) -> NOTE_CONTESTED
            navRecovery.hidden -> NOTE_HIDDEN
            else -> null
        }
        if (nav != null && (before?.layer != d.layer || before.maneuverWindow != d.maneuverWindow)) {
            NavLog.i(NAV_TAG, "lente: ${d.layer}, finestra di manovra ${if (d.maneuverWindow) "aperta" else "chiusa"} " +
                "(${arbiter.lastWindow.reason}${if (arbiter.lastWindow.released) ", rilasciata" else ""})" +
                (if (d.contentDeferred) ", contenuto in coda" else "") + (if (d.confirmDeferred) ", conferma in attesa" else ""))
        }
        // Contenuto rimasto il suo tempo con la navigazione: torna la mappa e tocchi e swipe non
        // vanno più a lui
        cnt?.let { c -> if (arbiter.isContentRetired(c.card.tag)) clearContent("${LayeredLensArbiter.CONTENT_MAX_MS / 1000} s con la navigazione", c.card.tag) }
        return d.card
    }

    /** Card di stato (turno, live, risposta finale) come la dava currentCard() della 0.6.7. */
    private fun statusCard(now: Long): LensCard? {
        val status = autoOff.current()
        // Live col microfono spento dagli occhiali: la card resta accesa (il silenzio è limitato
        // dall'hub: dopo 45 s Gemini chiede, dopo 120 s chiude) e dice come riaccenderlo
        val base = if (appMuted.value && controller.liveHub.value) LensStatus.muted(status) else status ?: return null
        if (!controlsActive()) return base
        val paged = LensStatus.page(base, pageIndex)
        val n = notice?.takeIf { now < it.second } ?: return paged
        return paged.copy(meta = n.first)
    }

    /** Cambi della rotta audio: un avviso in attesa ([RouteGuard.alertDelayMs]) vale solo se è ancora l'ultimo. */
    private val routeChanges = AtomicInteger()

    /**
     * Cambio della rotta audio della live ([LiveAudioRouting], thread principale o del controller),
     * con il motivo nel diario. Un [RouteGuard.Health.BLOCKED] da zeri digitali va avanti solo se
     * dura [RouteGuard.BLOCKED_ALERT_DELAY_MS] (0.6.6: l'AEC dava falsi allarmi, DIAGNOSI-066.md
     * sezione 4); quello detto da Android subito, anche quando arriva durante l'attesa di uno da
     * zeri ([RouteGuard.isChange]).
     */
    private fun onRouteHealth(ch: LiveAudioRouting.HealthChange) {
        RemoteDiary.route(ch)
        val n = routeChanges.incrementAndGet()
        val wait = if (ch.health == RouteGuard.Health.BLOCKED) RouteGuard.alertDelayMs(ch.cause) else 0L
        if (wait <= 0L) {
            applyRouteHealth(ch.health)
            return
        }
        Log.i(TAG, "audio della live: ${ch.health} (${ch.cause}, modello ${ch.modelPlaying}), avviso solo se dura $wait ms")
        scope.launch {
            delay(wait)
            if (routeChanges.get() == n) applyRouteHealth(ch.health)
            else Log.i(TAG, "audio della live: ${ch.health} (${ch.cause}) cambiato prima di $wait ms, avviso non dovuto a questo")
        }
    }

    /**
     * Stato della rotta audio della live, dopo l'eventuale attesa di [onRouteHealth]. Un problema
     * va nella home e, per [ALERT_MS], su una card della lente che si accende apposta: con il
     * telefono in tasca è l'unico modo di saperlo. Il ritorno a posto toglie l'avviso.
     */
    private fun applyRouteHealth(h: RouteGuard.Health) {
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

    /** Card d'avviso sulla lente per [ms] (supervisore della live), davanti alla card di stato. */
    private fun showAlert(text: String, body: String, ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        val action = autoOff.current()?.actionLabel ?: ""
        alert = LensCard(text, body, icon = LensIcon.ERROR, actionLabel = action) to until
        lensKick.trySend(Unit)
        scope.launch {
            delay(ms)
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
        combine(c.state, c.liveHub, c.liveLine, c.statusMessage, c.history.combine(c.quickPending, ::Pair)) { st, live, line, err, (hist, quick) ->
            val last = hist.lastOrNull()
            lensFrames.next(st, live, line?.text, line?.fromUser == true, err, last, last?.jarvis,
                lineTag = line?.takeIf { it.turn >= 0 }?.let { LensStatus.turnTag(it.turn) } ?: "", cancels = quick)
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
            scope.launch { driveLens(s) }.also { pilotJob = it },
            scope.launch { for (cmd in inputQueue) handleCmd(cmd) },
            scope.launch {
                combine(appMuted, s.pausedWithoutLens, c.liveHub) { m, p, live -> Triple(m, p, live) }
                    .distinctUntilChanged()
                    .collect { (m, p, live) -> applyMute(m, p, live) }
            },
            // Live finita: muto tolto, fotocamera chiusa (LED spento), contenuti della live e
            // conferma tolti, supervisore azzerato
            scope.launch {
                c.liveHub.collect { live ->
                    if (!live) {
                        appMuted.value = false
                        camera.stop()
                        confirm = null
                        refreshWide()
                        if (content?.fromTool == true) clearContent("fine della live")
                        health.reset().forEach { applyHealth("fine della live", it) }
                        lastVideo = null
                    }
                    cameraKick.trySend(Unit)
                }
            },
            // Navigazione: stato e posizione del motore svegliano il pilota della lente; a
            // navigazione attiva anche gli occhiali (ripresa) e un tick al secondo (finestra di
            // manovra, attese della ripresa, fotogrammi in movimento)
            scope.launch {
                val eng = navEngine ?: return@launch
                // Stato E numero (review della 0.7.3, punto 2): la stessa destinazione riavviata
                // durante il calcolo, o due errori uguali, sono una navigazione nuova anche se lo
                // stato è uguale
                navStatesWithId(eng.state, eng.navId).collect { (st, id) ->
                    onNavState(st, id)
                    NavVoiceFlow.peek()?.onEngineState(st, id)
                    _navNotifyKey.value = if (st is NavState.Guiding) "Guiding${st.rerouting}" else st.javaClass.simpleName
                    lensKick.trySend(Unit)
                }
            },
            scope.launch { navEngine?.location?.collect { f -> navFix = f; if (navActive()) lensKick.trySend(Unit) } },
            scope.launch { GlassesSdk.devices.collect { if (navActive()) lensKick.trySend(Unit) } },
            // Notifica del servizio con le azioni della navigazione ("Ferma", "Solo voce" o
            // "Riprendi lente"): rifatta a inizio e fine, a ogni nota della lente e a "Solo voce".
            // La chiave del motore arriva dal collector qui sopra DOPO onNavState: lo stato letto
            // da navNotificationText è già quello nuovo.
            scope.launch {
                combine(_navNotifyKey, _navLensNote, _navVoiceOnly) { k, note, voice -> Triple(k, note, voice) }
                    .distinctUntilChanged().collectLatest { (k, _, _) ->
                        if (k.isEmpty()) return@collectLatest
                        JarvisForegroundService.refreshNotification()
                        if (k == NavState.Error::class.java.simpleName) {
                            delay(NAV_ERROR_SHOW_MS)
                            JarvisForegroundService.refreshNotification()
                        }
                    }
            },
            // Inizio e fine della navigazione: notifica "interrotta" via, tipo location restituito
            scope.launch {
                val eng = navEngine ?: return@launch
                eng.state.map { NavGuidance.isActive(it) }.distinctUntilChanged().collect { on ->
                    if (on) NavNotification.cancelInterrupted(appCtx)
                    else DatGlassesBridge.onNavigationEnded(appCtx)
                }
            },
            // Tick al secondo solo mentre la navigazione c'è (finestra di manovra, attese della
            // ripresa, fotogrammi in movimento), più l'ultimo giro per la pulizia. Ripartito a ogni
            // navigazione nuova (numero del motore): prima un errore seguito da un avvio non lo
            // riaccendeva, perché "non Idle" restava uguale (0.7.3)
            scope.launch {
                val eng = navEngine ?: return@launch
                combine(eng.state.map { it !is NavState.Idle }, eng.navId) { on, id -> on to id }
                    .distinctUntilChanged().collectLatest { (on, _) ->
                        if (!on) {
                            lensKick.trySend(Unit)
                            return@collectLatest
                        }
                        do {
                            delay(NAV_TICK_MS)
                            lensKick.trySend(Unit)
                        } while (navActive() || navLifecycle.current != null)
                    }
            },
            // Pilota fermo, apertura lunga, thread principale bloccato: nel log esportabile (P1 bis:
            // l'app si è bloccata alla terza navigazione e del momento non c'era traccia)
            scope.launch { navWatchdog() },
            // Posizione del telefono durante la live accettata: `geo` all'hub dopo 300 m o 5 minuti
            scope.launch { c.liveAccepted.collectLatest { accepted -> if (accepted) geoDuringLive(c) } },
            // Fotocamera pronta (2.1): ricalcolo a ogni cambio che conta e ogni tanto nella live
            scope.launch { for (k in cameraKick) evaluateCamera() },
            scope.launch {
                combine(c.liveAccepted, s.status, s.pausedWithoutLens) { a, st, p -> Triple(a, st, p) }
                    .distinctUntilChanged()
                    .collect { cameraKick.trySend(Unit) }
            },
            scope.launch {
                GlassesSdk.devices.collect {
                    if (!c.liveHub.value) return@collect
                    val g = GlassesSdk.firstGlasses() ?: return@collect
                    runHealth(LiveGlassesHealth.Event.Glasses(g.link, g.hingeOpen, g.thermal))
                    cameraKick.trySend(Unit)
                }
            },
            // Tempo della live: timer del supervisore (piega, collegamento, lente) e della fotocamera
            scope.launch {
                var n = 0
                while (true) {
                    delay(HEALTH_TICK_MS)
                    if (!c.liveHub.value) continue
                    val g = GlassesSdk.firstGlasses()
                    runHealth(LiveGlassesHealth.Event.Tick(g?.hingeOpen, g?.link))
                    if (++n % CAMERA_TICKS == 0) cameraKick.trySend(Unit)
                }
            },
        )
    }

    // ── posizione del telefono nella live ──────────────────────────────────────

    /**
     * Finché la live resta accettata: ogni [PhoneGeo.LIVE_CHECK_MS] una lettura a consumo
     * bilanciato, e `geo` all'hub se [GeoUpdates] lo chiede (primo fix se l'offer non l'aveva,
     * spostamento oltre 300 m, 5 minuti). La prima lettura parte subito: se l'offer è partita
     * senza fix, il fix arriva appena c'è. Cancellata dalla fine della live.
     */
    private suspend fun geoDuringLive(c: JarvisController) {
        val updates = GeoUpdates()
        c.liveOfferGeo?.let { updates.noteSent(it, SystemClock.elapsedRealtime()) }
        while (true) {
            if (PhoneGeo.wanted(appCtx)) {
                val fix = PhoneGeo.current(appCtx, allowLast = updates.lastSent == null)
                val now = SystemClock.elapsedRealtime()
                if (fix != null && updates.shouldSend(fix, now) && c.sendLiveGeo(fix)) updates.noteSent(fix, now)
            }
            delay(PhoneGeo.LIVE_CHECK_MS)
        }
    }

    // ── A: fotocamera pronta nella live ───────────────────────────────────────

    /**
     * Decisione di [CameraHold] applicata: stream tenuto aperto o chiuso, `video{on, paused,
     * reason}` all'hub quando cambia. Solo dal loop di [cameraKick].
     */
    private suspend fun evaluateCamera() {
        val c = controller
        val live = c.liveHub.value && c.liveAccepted.value && c.liveVideoActive
        val g = GlassesSdk.firstGlasses()
        val paused = session.pausedWithoutLens.value && prefs.glassesControls
        val d = cameraHold.evaluate(
            CameraHold.Inputs(
                live = live,
                prefOn = prefs.cameraReadyInLive,
                available = camera.available(),
                muted = appMuted.value && live,
                sessionPaused = paused,
                hingeOpen = g?.hingeOpen,
                thermal = g?.thermal ?: "",
            )
        )
        holdSuspended = live && d.release == CameraHold.REASON_SESSION_PAUSED
        if (live) {
            val v = d.video
            if (v != null && v != (lastVideo ?: CameraHold.Video(on = true, paused = false))) {
                c.sendLiveVideoState(v.on, v.paused, v.reason)
            }
            if (v != null) lastVideo = v
        } else {
            lastVideo = null
        }
        if (!d.hold) {
            if (camera.holding) {
                camera.release(d.release)
                // la ripresa (muto tolto, sessione ripresa) non aspetta la pausa tra i tentativi
                holdTryAt = 0L
            }
            return
        }
        if (camera.holding && camera.streaming) return
        val st = session.status.value
        if (st != GlassesSession.Status.CLOSED && st != GlassesSession.Status.READY && st != GlassesSession.Status.LENS_OFF) return
        val now = SystemClock.elapsedRealtime()
        if (now - holdTryAt < HOLD_RETRY_MS) return
        holdTryAt = now
        val ok = camera.hold("live", c.liveCallId ?: "")
        if (!ok && c.liveHub.value) {
            // Errore della fotocamera solo con la sessione aperta e gli occhiali collegati: senza
            // sessione (link perso un attimo, sessione in apertura) si riprova tra HOLD_RETRY_MS
            // senza bruciare l'unico nuovo tentativo di CameraHold (review 13/12)
            val after = session.status.value
            val linked = GlassesSdk.firstGlasses()?.link == GlassesLinkState.CONNECTED
            if (linked && (after == GlassesSession.Status.READY || after == GlassesSession.Status.LENS_OFF)) {
                Log.w(TAG, "fotocamera pronta non aperta: nuovo tentativo tra ${CameraHold.ERROR_RETRY_MS / 1000} s")
                cameraHold.onStreamError(CameraHold.OPEN_FAILED)
                cameraKick.trySend(Unit)
            } else {
                Log.i(TAG, "fotocamera pronta non aperta (sessione $after, collegati=$linked): riprovo tra ${HOLD_RETRY_MS / 1000} s")
            }
        }
    }

    /** Preferenza "Fotocamera pronta durante la live" cambiata: vale subito. */
    fun setCameraReadyInLive(on: Boolean) {
        prefs.cameraReadyInLive = on
        cameraKick.trySend(Unit)
    }

    // ── E: supervisore della live ─────────────────────────────────────────────

    private fun runHealth(e: LiveGlassesHealth.Event) {
        health.onEvent(e, SystemClock.elapsedRealtime()).forEach { applyHealth(e.toString(), it) }
    }

    private fun applyHealth(event: String, a: LiveGlassesHealth.Action) {
        Log.i(TAG, "health evento=$event azione=$a")
        when (a) {
            is LiveGlassesHealth.Action.FoldStarted, LiveGlassesHealth.Action.FoldCancelled -> {}
            is LiveGlassesHealth.Action.EndLive -> scope.launch {
                Log.i(TAG, "live chiusa: ${a.why}")
                closeFromLens()
            }
            is LiveGlassesHealth.Action.LensAlert -> showAlert(a.text, "Riprova tra qualche minuto.", a.ms)
            is LiveGlassesHealth.Action.PhoneWarning -> _healthWarning.value = a.text
            LiveGlassesHealth.Action.RetryLens -> {
                lensRetryNow = true
                lensKick.trySend(Unit)
            }
        }
    }

    // ── C2 e D: contenuti sulla lente ─────────────────────────────────────────

    /**
     * Strumento della lente chiamato dall'hub (thread del HubClient): card, lista o clear. La
     * risposta parte quando la card è sulla lente, al più dopo [TOOL_SHOW_WAIT_MS].
     */
    private fun onToolCall(reqId: String, name: String, args: JSONObject): HubClient.ToolOutcome {
        if (name in HubClient.NAV_PEER_TOOLS) return navTool(name, args)
        if (!prefs.lensFromJarvis) return HubClient.ToolOutcome.error(HubClient.ToolOutcome.DISABLED)
        val tool = LensContent.fromTool(name, args) ?: return HubClient.ToolOutcome.error(HubClient.ToolOutcome.BAD_ARGS)
        val card: LensCard
        val output: String
        when (tool) {
            LensContent.Tool.Clear -> {
                if (content?.fromTool == true) clearContent("glasses_clear")
                // Un contenuto di Hermes (D) non è del modello e resta: la lente non è libera
                return HubClient.ToolOutcome.ok(if (content != null) OUT_CLEAR_OTHER else OUT_CLEAR)
            }
            is LensContent.Tool.Card -> {
                card = LensContent(LensContent.Kind.CARD, tool.title, tool.text, icon = tool.icon).toCard(reqId)
                output = OUT_SHOWN
            }
            is LensContent.Tool.ListOf -> if (tool.choose) {
                card = LensCard(
                    title = tool.title,
                    meta = "Scorri e tocca per scegliere",
                    kind = LensCard.Kind.LIST,
                    items = tool.items,
                    selectable = true,
                    tag = reqId,
                    iconKey = LensContent.DEFAULT_ICON,
                )
                output = OUT_SHOWN_CHOOSE
            } else {
                card = LensContent(LensContent.Kind.LIST, tool.title, items = tool.items).toCard(reqId)
                output = OUT_SHOWN
            }
        }
        if (!lensUsable()) return HubClient.ToolOutcome.error(HubClient.ToolOutcome.NO_LENS)
        val shown = showAndWait(card, fromTool = true, ttlMs = prefs.lensContentS * 1_000L, waitMs = TOOL_SHOW_WAIT_MS)
        if (!shown) {
            // In coda per la manovra (DESIGN 1.5): resta, e compare dopo la svolta
            if (contentDeferred(card.tag)) {
                Log.i(TAG, "contenuto ${card.tag} in coda per la manovra")
                return HubClient.ToolOutcome.ok(OUT_DEFERRED)
            }
            clearContent("lente non pronta", card.tag)
            return HubClient.ToolOutcome.error(HubClient.ToolOutcome.NO_LENS)
        }
        return HubClient.ToolOutcome.ok(output)
    }

    /**
     * D: contenuto di Hermes fuori dalla live (o durante: passa davanti alla card di stato). Apre la
     * sessione se serve e aspetta la card sulla lente al più [waitMs]. Bloccante: mai dal thread
     * principale. true = mostrato; resta [LensContent.ttlS], o finché Marco lo chiude.
     */
    fun pushContent(c: LensContent, tag: String, waitMs: Long = LENS_SHOW_WAIT_MS): Boolean {
        if (!_attached.value) return false
        val shown = showAndWait(c.toCard(tag), fromTool = false, ttlMs = c.ttlS * 1_000L, waitMs = waitMs)
        // In coda per la manovra: resta e compare dopo la svolta, ma l'ack dice "non mostrato"
        // (l'esito `deferred` per glasses-remote è di N2)
        val deferred = !shown && contentDeferred(tag)
        if (!shown && !deferred) clearContent("lente non pronta", tag)
        Log.i(TAG, "contenuto $tag (${c.kind.wire}, ${c.title.take(30)}): " +
            if (shown) "sulla lente" else if (deferred) "in coda per la manovra" else "lente non pronta")
        return shown
    }

    /**
     * Il contenuto è quello che Marco vede: sempre senza navigazione (com'era), con la navigazione
     * solo se l'arbitro l'ha messo sulla lente (in coda per la manovra tocchi e swipe vanno alla
     * mappa).
     */
    private fun contentVisible(): Boolean = !navActive() || lastDecision?.layer == LensLayer.CONTENT

    /** Il contenuto [tag] è ancora quello in corso e l'arbitro lo tiene in coda per la manovra. */
    private fun contentDeferred(tag: String): Boolean =
        navActive() && homeCard == null && content?.card?.tag == tag && lastDecision?.contentDeferred == true

    /** Occhiali registrati e non scollegati (link sconosciuto = si prova). */
    private fun lensUsable(): Boolean {
        if (GlassesSdk.registration.value != Registration.REGISTERED) return false
        val links = GlassesSdk.devices.value.values.map { it.link }
        return links.isEmpty() || links.any { it != com.jarvis.voice.glasses.GlassesLinkState.DISCONNECTED }
    }

    private fun showAndWait(card: LensCard, fromTool: Boolean, ttlMs: Long, waitMs: Long): Boolean {
        val waiter = CompletableDeferred<Boolean>()
        shownWaiters.put(card.tag, waiter)?.complete(false)
        setContent(card, fromTool, ttlMs)
        val ok = runBlocking { withTimeoutOrNull(waitMs) { waiter.await() } } == true
        shownWaiters.remove(card.tag, waiter)
        return ok
    }

    private fun setContent(card: LensCard, fromTool: Boolean, ttlMs: Long) {
        val c = Content(card, fromTool, ttlMs, SystemClock.elapsedRealtime() + ttlMs)
        content?.let { old -> if (old.card.tag != card.tag) shownWaiters.remove(old.card.tag)?.complete(false) }
        content = c
        refreshLensContentActive()
        pageIndex = 0
        lensKick.trySend(Unit)
        scope.launch {
            while (true) {
                val left = c.until - SystemClock.elapsedRealtime()
                if (left <= 0) break
                delay(left)
            }
            if (content === c) clearContent("${c.ttlMs / 1000} s senza novità")
        }
    }

    /** Toglie il contenuto ([tag] vuoto = qualsiasi). */
    private fun clearContent(why: String, tag: String = "") {
        val c = content ?: return
        if (tag.isNotEmpty() && c.card.tag != tag) return
        content = null
        refreshLensContentActive()
        pageIndex = 0
        shownWaiters.remove(c.card.tag)?.complete(false)
        Log.i(TAG, "contenuto ${c.card.tag} tolto dalla lente ($why)")
        lensKick.trySend(Unit)
    }

    // ── navigazione a voce (DESIGN-nav-voce.md 3.4) ─────────────────────────────

    /**
     * Strumenti `nav_*` dichiarabili nell'offer (3.2.1): preferenza "Navigazione a voce", chiave
     * Maps nella build, termini Google accettati, permesso di posizione **precisa**: il motore la
     * vuole (`GoogleNavEngine.hasLocationPermission`), con la sola approssimativa la ricerca andrebbe
     * ma ogni avvio fallirebbe (review del 15/12, punto 3). Sul thread dell'offer.
     */
    fun navVoiceAvailable(): Boolean {
        if (!::appCtx.isInitialized || !prefs.navVoice) return false
        if (!NavKeys.hasMapsApiKey(appCtx)) return false
        if (PhoneGeo.permission(appCtx) != PhoneGeo.Permission.PRECISE) return false
        return runCatching { navEngine?.termsAccepted() == true }.getOrDefault(false)
    }

    /**
     * Strumento `nav_*` della live (thread del HubClient): [NavVoiceFlow] cerca, mostra e risponde con
     * il blocco `nav`. Lente non usabile (non registrati, scollegati, piegati, non indossati,
     * "Contenuti di Jarvis sulla lente" spenta): la ricerca va lo stesso, `lens:"none"`.
     */
    private fun navTool(name: String, args: JSONObject): HubClient.ToolOutcome {
        val show = NavVoiceFlow.Show(live = true, lensWaitMs = NavVoiceFlow.LENS_WAIT_MS, gate = ::navLensGate)
        return NavVoiceFlow.get(appCtx).runTool(name, args, show)
    }

    /** null = la scelta si può mostrare sulla lente, altrimenti perché no (solo per il log e `lens:none`). */
    private fun navLensGate(): String? {
        if (!_attached.value || !lensUsable()) return "no_lens"
        val g = GlassesSdk.firstGlasses()
        return when {
            g?.hingeOpen == false -> "folded"
            g?.worn == false -> "not_worn"
            !prefs.lensFromJarvis -> "disabled"
            else -> null
        }
    }

    /** Da [NavVoiceFlow]: card della scelta nello slot (null = via). Thread qualsiasi. */
    fun setNavPick(card: LensCard?) {
        val old = navPickCard
        if (card != null && old?.tag != card.tag) navPickSince = SystemClock.elapsedRealtime()
        navPickCard = card
        // Stesso tag e altra domanda ("Navigazione verso X" diventata "Cambio destinazione?"): il sì vale
        // di nuovo solo dopo che è comparsa, non per un pinch in ritardo
        if (card == null || (old != null && old.tag == card.tag && NavPickCards.isGoTag(card.tag) && old.title != card.title)) navPickOnLensTag = null
        refreshLensContentActive()
        lensKick.trySend(Unit)
    }

    /** Dov'è adesso la card della scelta [tag] (per la risposta allo strumento e l'ack). */
    fun navPickLensState(tag: String): NavVoiceFlow.Lens {
        if (!_attached.value || !lensUsable()) return NavVoiceFlow.Lens.NONE
        if (navPickOnLensTag == tag && session.status.value == GlassesSession.Status.READY) return NavVoiceFlow.Lens.SHOWN
        val d = lastDecision
        if (navActive() && confirm == null && navPickCard?.tag == tag && d?.confirmDeferred == true) return NavVoiceFlow.Lens.DEFERRED
        return NavVoiceFlow.Lens.PENDING
    }

    /** La scelta è la card che l'arbitro ha messo sulla lente: tocchi e swipe vanno a lei. */
    private fun navPickVisible(): Boolean {
        val pc = navPickCard ?: return false
        return confirm?.takeIf { SystemClock.elapsedRealtime() < it.until } == null && lastDecision?.card?.tag == pc.tag
    }

    /** Comandi degli occhiali attivi: testi delle card della scelta. */
    fun navPickControls(): Boolean = ::appCtx.isInitialized && controlsActive()

    /** Avviso breve della navigazione a voce ("Si parte", "Navigazione non partita"). */
    fun navVoiceNotice(title: String, ms: Long) {
        if (!_attached.value) return
        val until = SystemClock.elapsedRealtime() + ms
        val icon = if (title == NavVoiceFlow.NOTICE_STARTED || title == NavVoiceFlow.NOTICE_COMPUTING) LensIcon.CHECK else LensIcon.ERROR
        alert = LensCard(title, "", icon = icon, actionLabel = autoOff.current()?.actionLabel ?: "") to until
        lensKick.trySend(Unit)
        scope.launch {
            delay(ms)
            if (alert?.second == until) alert = null
            lensKick.trySend(Unit)
        }
    }

    /** `nav_event` all'hub (solo con la capacità `nav` presa). */
    fun sendNavEvent(e: NavEvent) {
        if (!::appCtx.isInitialized) return
        controller.sendNavEvent(e.event, e.pick, e.n, e.mode?.let(NavModeRule::wire), e.via, e.status)
    }

    // ── menu Casa (DESIGN-casa-occhiali.md, 6.3 e 11) ───────────────────────────

    /**
     * Apre il menu Casa sulla lente. Niente microfono: un turno o una live in corso continuano sotto.
     * false = service non attivo, occhiali non collegati o menu spento nelle impostazioni.
     */
    fun openHome(via: String): Boolean {
        val no = when {
            !_attached.value -> "service non attivo"
            !prefs.home -> "spento nelle impostazioni"
            !lensUsable() -> "occhiali non collegati"
            else -> null
        }
        RemoteDiary.log("start", "mode" to Mode.HOME, "via" to via, "started" to (no == null), "why" to no)
        if (no != null) {
            NavLog.i(HomeMenuFlow.TAG, "non aperto (via $via): $no")
            return false
        }
        // Con la navigazione la lente può essere in attesa di ripresa o contesa: Marco la vuole adesso
        if (navActive()) navRecovery.onUserOpen(SystemClock.elapsedRealtime())
        homeFlow.open(via, lensOn = session.status.value == GlassesSession.Status.READY && lastDecision?.card != null)
        refreshLensContentActive()
        // Una lente appena fallita con questa stessa card si riprova: Marco l'ha chiesta adesso
        lensRetryNow = true
        lensKick.trySend(Unit)
        return true
    }

    /** Come [openHome], ma aspetta il menu sulla lente ([RemoteHome]). Mai dal thread principale. */
    fun openHomeAndWait(via: String, waitMs: Long): String? = RemoteHome(object : RemoteHome.Env {
        override fun now() = SystemClock.elapsedRealtime()
        override fun sleep(ms: Long) = Thread.sleep(ms)
        override fun enabled() = prefs.home
        override fun usable() = lensUsable()
        override fun connected() = GlassesSdk.devices.value.values.any { it.link == GlassesLinkState.CONNECTED }
        override fun active() = homeFlow.active()
        override fun onLens() = homeFlow.active() && session.status.value == GlassesSession.Status.READY &&
            (homeSeen() != null || homeCovered())
        override fun open() = openHome(via)
        override fun close(why: String) = homeFlow.close(why)
    }).open(waitMs)

    /** Interruttore "Casa sugli occhiali". */
    fun setHome(enabled: Boolean) {
        prefs.home = enabled
        if (!enabled) homeFlow.close("spento nelle impostazioni")
        JarvisForegroundService.refreshNotification()
    }

    /** Interruttore "Casa di prova" (area Sviluppo): si riparte da capo con l'altra casa. */
    fun setHomeProva(enabled: Boolean) {
        homeFlow.forget()
        prefs.homeProva = enabled
    }

    /** Da [HomeMenuFlow]: card del menu nello slot (null = via). Thread qualsiasi. */
    fun setHomeCard(card: LensCard?) {
        homeCard = card
        // Si rinnova a ogni card; la scadenza vale solo se la chiusura non arrivasse
        runCatching { if (card != null) homeWake.acquire(HOME_WAKE_MS) else if (homeWake.isHeld) homeWake.release() }
        refreshWide()
        refreshLensContentActive()
        lensKick.trySend(Unit)
    }

    /**
     * Da [HomeMenuFlow]: menu chiuso o conferma risposta. Un secondo pinch subito dopo è l'eco (non
     * deve spegnere il microfono né aprire domande sulla mappa), e la card della live, scaduta
     * sotto il menu, riparte: se no la lente si spegnerebbe.
     */
    fun homeEcho() {
        confirmAnsweredAt = SystemClock.elapsedRealtime()
        if (controller.liveHub.value) autoOff.extend()
    }

    /** Card del menu che Marco vede adesso, null = c'è altro o la lente non è pronta. */
    private fun homeSeen(): LensCard? =
        homeOnLens?.takeIf { !homeCovered() && session.status.value == GlassesSession.Status.READY }

    /** Il menu è aperto ma davanti c'è altro (manovra, avviso, conferma): i gesti non fanno niente. */
    private fun homeCovered(): Boolean =
        when (lastDecision?.layer) { LensLayer.MANEUVER, LensLayer.ALERT, LensLayer.CONFIRM -> true; else -> false }

    /** Swipe a destra in live: apre la casa ([GlassesControls.homeSwipe]) o volta pagina. */
    private fun homeSwipeReady(): Boolean {
        val card = content?.takeIf { contentVisible() }?.card ?: autoOff.current()
        val pages = card?.let { LensStatus.pageCount(it) } ?: 1
        return GlassesControls.homeSwipe(prefs.home, pageIndex, pages, SystemClock.elapsedRealtime() - pageChangedAt)
    }

    /** Finestra larga del doppio tocco finché è aperta una conferma, dell'hub o del menu Casa. */
    private fun refreshWide() {
        taps.wide = confirm != null || homeCard?.kind == LensCard.Kind.CONFIRM
    }

    /** Sulla lente non c'è più niente (spenta, in apertura, fotogramma vuoto). */
    private fun noneOnLens() {
        lensConfirmId = null
        if (homeOnLens != null) {
            homeOnLens = null
            homeFlow.onHidden()
        }
    }

    // ── C3: conferma a tocco ────────────────────────────────────────────────────

    /** Dall'hub o dall'orchestrator (thread di lettura): solo stato e sveglia della lente. */
    private val confirmHooks = object : JarvisController.ConfirmHandler {
        override fun onRequest(id: String, text: String, ttlS: Int) {
            val now = SystemClock.elapsedRealtime()
            val until = now + ttlS * 1_000L
            // Rinnovo (sollecito): la card è già sulla lente, cambia solo la scadenza
            val renewed = confirm?.takeIf { it.id == id && it.text == text }
            if (renewed != null) renewed.until = until
            else {
                lensConfirmId = null   // la comparsa si conta da questa card
                confirm = Confirm(id, text, until, now)
            }
            refreshWide()
            Log.i(TAG, "conferma $id sulla lente per $ttlS s")
            lensKick.trySend(Unit)
            scope.launch {
                delay(ttlS * 1_000L)
                if (confirm?.id == id && confirm?.until == until) {
                    Log.i(TAG, "conferma $id scaduta sulla lente")
                    removeConfirm()
                }
            }
        }

        override fun onDone(id: String, outcome: String) {
            if (confirm?.id != id) return
            Log.i(TAG, "conferma $id chiusa: $outcome")
            removeConfirm()
        }

        private fun removeConfirm() {
            confirm = null
            // Fuori dalla live un pinch partito verso la card appena sparita fermerebbe il turno
            if (!controller.liveHub.value) confirmAnsweredAt = SystemClock.elapsedRealtime()
            refreshWide()
            lensKick.trySend(Unit)
        }
    }

    private fun replyConfirm(yes: Boolean, inputSource: String?) {
        val c = confirm ?: return
        val sent = controller.sendConfirmReply(c.id, if (yes) "yes" else "no", ConfirmFocus.sourceOf(inputSource))
        Log.i(TAG, "conferma ${c.id}: ${if (yes) "Conferma" else "Annulla"} dalla lente" + if (sent) "" else " (non inviata)")
        if (!sent) {
            // Sessione chiusa o coda piena: la card resta (vale ancora il sì a voce), niente "Confermato"
            showAlert("Non inviato", "Rispondi a voce: sì o no.", NOT_SENT_ALERT_MS)
            return
        }
        if (confirm === c) {
            confirm = null
            refreshWide()
        }
        confirmAnsweredAt = SystemClock.elapsedRealtime()
        lensKick.trySend(Unit)
        showNotice(if (yes) "Confermato" else "Annullato")
    }

    private fun onConfirmTapped(card: LensCard, yes: Boolean) {
        if (NavPickCards.isGoTag(card.tag)) {
            // Avvia dal tasto: come il pinch, non nei primi 800 ms dalla comparsa
            val now = SystemClock.elapsedRealtime()
            if (yes && !ConfirmFocus.acceptsSingleTap(navPickOnLensTag == card.tag, navPickShownAt, now)) {
                NavLog.i(NavVoiceFlow.TAG, "tasto Avvia della conferma ignorato: troppo presto")
                return
            }
            confirmAnsweredAt = now
            NavVoiceFlow.peek()?.onConfirmButton(card.tag, yes, HubClient.VIA_LENS_CLICK)
            return
        }
        if (HomeCards.isHome(card)) {
            homeFlow.onConfirmButton(card, yes)
            return
        }
        if (card.tag == LensStatus.NAV_STOP_TAG || card.tag == LensStatus.NAV_LIVE_TAG) {
            val a = navAsk?.takeIf { it.kind.tag == card.tag } ?: return
            // Il sì dal tasto aspetta come il pinch i primi 800 ms dalla comparsa (review della 0.7.4,
            // punto 8): col fuoco su Avvia un click arrivato subito avvierebbe la live
            val now = SystemClock.elapsedRealtime()
            if (yes && !ConfirmFocus.acceptsSingleTap(true, a.shownAt, now)) {
                NavLog.i(NAV_INPUT_TAG, "tasto della card sulla domanda \"${a.kind.what}\" ignorato: troppo presto")
                return
            }
            answerNavAsk(yes, "tasto della card")
            return
        }
        if (confirm?.id != card.tag) return
        replyConfirm(yes, null)
    }

    private fun onItemTapped(card: LensCard, index: Int) {
        if (NavPickCards.isListTag(card.tag)) {
            confirmAnsweredAt = SystemClock.elapsedRealtime()
            NavVoiceFlow.peek()?.onItem(card.tag, index, HubClient.VIA_LENS_CLICK)
            return
        }
        if (HomeCards.isHome(card)) {
            homeFlow.onItem(card, index)
            return
        }
        val c = content ?: return
        if (c.card.tag != card.tag || !c.choose) return
        choose(c, index)
    }

    /** Voce scelta da una lista con `scegli` (una sola volta): nota all'hub, lista tolta. */
    private fun choose(c: Content, index: Int) {
        val voce = c.card.items.getOrNull(index) ?: return
        clearContent("scelta", c.card.tag)
        if (c.fromTool) controller.sendLensSelect(c.card.tag, index, voce)
        showNotice("Scelto: ${voce.take(40)}")
    }

    /**
     * Swipe giù sulla mappa (DESIGN-navigazione.md 1.8 e sezione 9): domanda locale "Fermo la
     * navigazione?" col fuoco su Annulla, per [NAV_STOP_ASK_MS]. Fermarla vuole un secondo gesto.
     */
    private fun askStopNav() = askNav(NavAskKind.STOP, ConfirmFocus.CANCEL, NAV_STOP_ASK_MS)

    /**
     * Pinch dell'indice sulla mappa (richiesta di Marco del 15/12, 0.7.4): domanda locale "Avvio
     * Jarvis Live?" col fuoco su Avvia, per [NAV_LIVE_ASK_MS]; un pinch avvia (un gesto solo, come
     * le conferme), lo swipe sposta il fuoco su Annulla, alla scadenza torna la mappa.
     */
    private fun askStartLive() = askNav(NavAskKind.LIVE, ConfirmFocus.CONFIRM, NAV_LIVE_ASK_MS)

    private fun askNav(kind: NavAskKind, focus: Int, ttlMs: Long) {
        if (!navActive()) return
        val ask = NavAsk(kind, SystemClock.elapsedRealtime() + ttlMs, focus)
        navAsk = ask
        NavLog.i(NAV_INPUT_TAG, "domanda sulla lente: ${kind.what}")
        lensKick.trySend(Unit)
        scope.launch {
            delay(ttlMs)
            if (navAsk === ask) {
                navAsk = null
                NavLog.i(NAV_INPUT_TAG, "domanda \"${kind.what}\" scaduta: " +
                    if (kind == NavAskKind.STOP) "la navigazione continua" else "torna la mappa")
                lensKick.trySend(Unit)
            }
        }
    }

    /** Risposta alla domanda sulla mappa: [yes] = ferma la navigazione, oppure avvia la live. */
    private fun answerNavAsk(yes: Boolean, what: String) {
        val ask = navAsk ?: return
        navAsk = null
        // Il pinch arriva due volte (Select e onClick): il secondo non deve nascondere la mappa né
        // diventare il microfono muto della live appena partita
        confirmAnsweredAt = SystemClock.elapsedRealtime()
        when (ask.kind) {
            NavAskKind.STOP -> {
                NavLog.i(NAV_INPUT_TAG, if (yes) "navigazione fermata dalla lente ($what)" else "fermo la navigazione: annullato ($what)")
                if (yes) {
                    scope.launch(Dispatchers.Main) { runCatching { navEngine?.stop() } }
                } else {
                    showNotice("La navigazione continua")
                }
            }
            NavAskKind.LIVE -> {
                NavLog.i(NAV_INPUT_TAG, if (yes) "Jarvis Live avviata dalla lente ($what), la navigazione continua" else "avvio Jarvis Live: annullato ($what)")
                if (yes && !start(Mode.LIVE, askTapIfNoMic = true, via = LiveWake.VIA_TAP)) {
                    NavLog.i(NAV_INPUT_TAG, "Jarvis Live non avviata (service assente o senza microfono)")
                    showNotice(TAP_PHONE_NOTICE)
                }
            }
        }
        lensKick.trySend(Unit)
    }

    /** Swipe su conferma o lista con scelta: sposta il fuoco. true = gestito. */
    private fun navOnOverlay(direction: GlassesInput.Direction): Boolean {
        if (!prefs.glassesControls) return false
        val now = SystemClock.elapsedRealtime()
        navAsk?.let { a ->
            if (now < a.until) {
                a.focus = ConfirmFocus.onNav(a.focus, direction)
                val yesLabel = if (a.kind == NavAskKind.STOP) LensStatus.NAV_STOP_ACTION else LensStatus.NAV_LIVE_ACTION
                NavLog.i(NAV_INPUT_TAG, "${a.kind.what} fuoco su ${if (a.focus == ConfirmFocus.CONFIRM) yesLabel else "Annulla"}")
                lensKick.trySend(Unit)
                return true
            }
        }
        confirm?.let { c ->
            if (now < c.until) {
                c.focus = ConfirmFocus.onNav(c.focus, direction)
                Log.i(TAG, "conferma ${c.id}: fuoco su ${if (c.focus == ConfirmFocus.CONFIRM) "Conferma" else "Annulla"}")
                lensKick.trySend(Unit)
                return true
            }
        }
        // Scelta della navigazione a voce: fuoco della lista o mezzo della conferma (3.4.4)
        if (navPickVisible() && NavVoiceFlow.peek()?.onFocus(direction) == true) return true
        // Menu Casa: fuoco, avanti e indietro. Coperto dalla manovra o da un avviso il gesto si perde
        if (homeFlow.active()) {
            if (homeCovered()) NavLog.i(HomeMenuFlow.TAG, "swipe $direction ignorato: menu coperto (${lastDecision?.layer})")
            else homeFlow.onNav(direction)
            return true
        }
        content?.let { c ->
            if (c.choose && now < c.until && contentVisible()) {
                c.focus = ListFocus.onNav(c.focus, direction, c.card.items.size)
                c.until = now + c.ttlMs
                lensKick.trySend(Unit)
                return true
            }
        }
        return false
    }

    /** Tocco con una conferma o un contenuto sulla lente: valgono per loro. true = gestito. */
    private fun tapOnOverlay(tap: GlassesControls.Tap, what: String, source: String?, aim: HomeMenuFlow.Mira?): Boolean {
        val now = SystemClock.elapsedRealtime()
        navAsk?.let { a ->
            if (now < a.until) {
                if (tap == GlassesControls.Tap.DOUBLE) {
                    answerNavAsk(false, what)
                    return true
                }
                val onLens = lastDecision?.card?.tag == a.kind.tag &&
                    session.status.value == GlassesSession.Status.READY
                if (!ConfirmFocus.acceptsSingleTap(onLens, a.shownAt, now)) {
                    NavLog.i(NAV_INPUT_TAG, "$what sulla domanda \"${a.kind.what}\" ignorato: " +
                        if (onLens) "troppo presto" else "la domanda non è sulla lente")
                    return true
                }
                answerNavAsk(a.focus == ConfirmFocus.CONFIRM, what)
                return true
            }
        }
        confirm?.takeIf {
            // Con la navigazione una conferma in attesa dietro la manovra non si vede: il doppio
            // tocco va alla mappa (che non fa niente), non diventa un "no" a una domanda invisibile
            !(tap == GlassesControls.Tap.DOUBLE && navActive() && lastDecision?.layer != LensLayer.CONFIRM)
        }?.let { c ->
            if (now < c.until) {
                // Un solo gesto conferma, ma solo sulla card che Marco vede: non con un avviso davanti,
                // con la lente in apertura, spenta o fallita, né nei primi ARM_MS dalla comparsa (era
                // un gesto per la card di prima). Il doppio tocco, cioè "no", vale sempre; il sì a
                // voce resta.
                if (tap != GlassesControls.Tap.DOUBLE) {
                    val onLens = lensConfirmId == c.id && alert?.let { now < it.second } != true &&
                        session.status.value == GlassesSession.Status.READY
                    if (!ConfirmFocus.acceptsSingleTap(onLens, c.shownAt, now)) {
                        Log.i(TAG, "$what sulla conferma ${c.id} ignorato: " +
                            if (onLens) "troppo presto (${now - c.shownAt} ms dalla comparsa)" else "la card non è sulla lente")
                        return true
                    }
                }
                val yes = if (tap == GlassesControls.Tap.DOUBLE) ConfirmFocus.onDoubleTap() else ConfirmFocus.onSelect(c.focus)
                Log.i(TAG, "$what sulla conferma ${c.id}")
                replyConfirm(yes, source)
                return true
            }
        }
        if (navPickVisible()) {
            val nv = NavVoiceFlow.peek()
            val pc = navPickCard
            if (nv != null && pc != null) {
                val via = ConfirmFocus.sourceOf(source)
                if (tap == GlassesControls.Tap.DOUBLE) {
                    nv.onCancel(via, "doppio tocco")
                    confirmAnsweredAt = now
                    lensKick.trySend(Unit)
                    return true
                }
                val sinceAnswer = now - confirmAnsweredAt
                if (sinceAnswer in 0 until ConfirmFocus.ECHO_MS) {
                    NavLog.i(NavVoiceFlow.TAG, "$what $sinceAnswer ms dopo la scelta: eco, ignorato")
                    return true
                }
                val onLens = navPickOnLensTag == pc.tag && alert?.let { now < it.second } != true &&
                    session.status.value == GlassesSession.Status.READY
                // La conferma vuole la card sulla lente da almeno 800 ms: il pinch che ha scelto
                // nella lista non avvia anche lei
                val accepted = if (NavPickCards.isGoTag(pc.tag)) ConfirmFocus.acceptsSingleTap(onLens, navPickShownAt, now) else onLens
                if (!accepted) {
                    NavLog.i(NavVoiceFlow.TAG, "$what sulla scelta ignorato: " + if (onLens) "troppo presto" else "la scelta non è sulla lente")
                    return true
                }
                if (nv.onSelect(via)) {
                    confirmAnsweredAt = now
                    lensKick.trySend(Unit)
                    return true
                }
            }
        }
        if (homeFlow.active()) {
            val via = source ?: "tasto"
            when {
                // Coperto: un pinch per una luce aprirebbe "Avvio Jarvis Live?" sulla mappa
                homeCovered() -> NavLog.i(HomeMenuFlow.TAG, "$what ignorato: menu coperto (${lastDecision?.layer})")
                tap == GlassesControls.Tap.DOUBLE -> homeFlow.onDoubleTap()
                aim == null -> NavLog.i(HomeMenuFlow.TAG, "$what ignorato: cominciato prima del menu")
                else -> homeFlow.onSelect(aim, via)
            }
            return true
        }
        content?.let { c ->
            if (now < c.until && contentVisible()) {
                Log.i(TAG, "$what sul contenuto ${c.card.tag}")
                if (c.choose && tap == GlassesControls.Tap.SINGLE) choose(c, c.focus) else clearContent(what, c.card.tag)
                return true
            }
        }
        return false
    }

    /** Stato del pilota fra un giro e l'altro. */
    private class PilotState {
        var shown: LensCard? = null
        var failedFor: LensCard? = null
        var failedAt = 0L
        /** Sessione in pausa da (0 = non lo è), per la lente nera ([LensPolicy.whenDark]). */
        var pausedAt = 0L
        /** La pausa è iniziata con la lente nera: non può tenere fuori la mappa ([LensPolicy.resumePaused]). */
        var pausedInDark = false
        /** Serve la mappa ma c'era solo il nero: giro in più già chiesto. */
        var frameKicked = false
    }

    /**
     * Pilota della lente: a ogni sveglia accende (apre sessione e lente, 0,8-0,9 s da chiusa) e
     * aggiorna la card, al più una ogni [MIN_SEND_INTERVAL_MS] (prima di un contenuto nuovo che
     * cambia solo il testo, un fotogramma vuoto di [LensEmphasis.FLASH_MS]), oppure la spegne
     * ([lensOff]). Una sessione FAILED si riapre con una card nuova, dopo [FAILED_RETRY_MS].
     *
     * Con la navigazione attiva: prima disegna il fotogramma ([navTick], qui e solo qui, così una
     * bitmap non si ridisegna mai mentre è in volo); durante una foto non manda niente; aprire la
     * lente lo decide [DefaultNavLensRecovery] (niente [FAILED_RETRY_MS]) e l'apertura gira fuori
     * dal pilota ([NavLensOpener]); l'intervallo minimo tra due invii parte dall'inizio dell'invio
     * precedente (con una bitmap l'invio stesso dura centinaia di ms). Un'eccezione in un giro
     * finisce nel log e il pilota continua (0.7.3).
     */
    private suspend fun driveLens(s: GlassesSession) {
        val p = PilotState()
        var errors = 0
        while (true) {
            lensKick.receive()
            // Guardia dei giri (0.7.4): una sveglia che si rimette "fra 0 ms" a ogni giro non fa più
            // girare il pilota senza sosta (P2 del 15/12: circa 6000 giri al secondo)
            val t0 = SystemClock.elapsedRealtime()
            if (!pilotGuard.tryAcquire(t0)) {
                if (!pilotBrakeLogged) {
                    pilotBrakeLogged = true
                    NavLog.i(NAV_TAG, "pilota della lente: più di $PILOT_LOOPS_PER_S giri al secondo, rallento " +
                        "(sveglie a vuoto: fase precedente $pilotPhase, sessione ${s.status.value})")
                }
                delay((pilotGuard.nextAllowedAt(t0) - t0).coerceAtLeast(1))
                pilotGuard.tryAcquire(SystemClock.elapsedRealtime())
            }
            pilotLoops++
            pilotBusySince = SystemClock.elapsedRealtime()
            pilotLastLoopAt = pilotBusySince
            try {
                driveLensOnce(s, p)
                if (errors > 0) {
                    NavLog.i(NAV_TAG, "pilota della lente di nuovo a posto dopo $errors errori di fila")
                    errors = 0
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Un'eccezione in un giro non ferma più il pilota (prima moriva fino al riavvio del
                // servizio: la voce guidava e la lente restava sull'ultimo fotogramma). Anche un
                // Error (OutOfMemoryError da Bitmap o Canvas, review della 0.7.3 punto 5). Nel log
                // la prima e poi una ogni 20 di fila
                errors++
                if (errors == 1 || errors % 20 == 0) {
                    NavLog.i(NAV_TAG, "pilota della lente: ${e.javaClass.simpleName} " +
                        "(${e.stackTrace.firstOrNull()?.let { "${it.fileName}:${it.lineNumber}" } ?: "?"}, fase $pilotPhase, " +
                        "${errors}a volta di fila), continuo")
                }
                p.shown = null
                delay(500)
                lensKick.trySend(Unit)
            } finally {
                pilotBusySince = 0L
                pilotPhase = ""
            }
        }
    }

    /** Un giro del pilota (vedi [driveLens]). */
    private suspend fun driveLensOnce(s: GlassesSession, p: PilotState) {
        offTimer?.cancel()
        if (lensTest) return
        pilotPhase = "disegno"
        val navOn = navTick(SystemClock.elapsedRealtime(), s)
        if (navOn && capturing.get() > 0) return   // la fine della foto sveglia di nuovo
        var card = currentCard()
        if (navOn) publishNavPreview(card)
        val status = s.status.value
        // Navigazione finita: la lente resta nera ancora un poco invece di tornare subito alla home di
        // Meta. Solo se non c'è altro da mostrare, mai riaprendo la sessione
        if (!navOn && navDark.tail(SystemClock.elapsedRealtime(), lensUp = status == GlassesSession.Status.READY) && card == null) {
            card = navDarkCard
        }
        if (status != GlassesSession.Status.PAUSED) p.pausedAt = 0L
        else if (p.pausedAt == 0L) {
            p.pausedAt = SystemClock.elapsedRealtime()
            p.pausedInDark = navOn && navVisibility.darkNow()
        }
        if (status == GlassesSession.Status.CLOSED || status == GlassesSession.Status.FAILED ||
            status == GlassesSession.Status.LENS_OFF || status == GlassesSession.Status.RECONNECTING
        ) {
            navDarkMeter.onSessionDown(SystemClock.elapsedRealtime())?.let { NavLog.i(NAV_TAG, it) }
        }
        if (s.status.value != GlassesSession.Status.READY) {
            // Lente giù: se la mappa c'era e la volevamo ancora, l'ha tolta qualcun altro (Meta AI)
            if (navOn) navVisibility.onLensDown(SystemClock.elapsedRealtime(), mapStillWanted = card.isMapCard())
            p.shown = null
            noneOnLens()
        }
        if (card == null) {
            if (navOn) navVisibility.onLensDown(SystemClock.elapsedRealtime(), mapStillWanted = false)
            p.shown = null
            noneOnLens()
            pilotPhase = "lente spenta"
            navDark.notDark()
            navDarkEnd("lente_spenta")
            lensOff(s, navOn)
            return
        }
        val darkKept = card.tag == NAV_DARK_TAG && (!navOn || navKeepDark())
        if (darkKept) {
            val now = SystemClock.elapsedRealtime()
            navDark.cancelHold()
            navDarkMeter.onMapNotWanted()
            // Fermi da minuti o occhiali tolti: il nero non serve a nessuno. Si guarda anche a sessione
            // chiusa: quando si riparte l'anticipo del collegamento veloce deve tornare
            val wasIdle = navDark.idle
            val idle = navOn && navDark.idle(now, GlassesSdk.firstGlasses()?.worn, navFix?.point)
            if (idle && !wasIdle) NavLog.i(NAV_TAG, "lente nera senza nessuno che guarda (fermi da minuti o occhiali tolti): " +
                "lascio la sessione, la mappa torna alla prossima manovra")
            // Mai aprire una sessione per il nero: già chiusa va bene così, a metà si lascia
            if (idle || LensPolicy.whenDark(s.status.value, if (p.pausedAt > 0) now - p.pausedAt else 0L) == LensPolicy.DarkAction.OFF) {
                p.shown = null
                noneOnLens()
                pilotPhase = "lente spenta"
                lensOff(s, navOn)
                return
            }
            // La finestra si è aperta senza preavviso (stima saltata) e nel nero la mappa non si
            // disegna: un giro subito, non al prossimo tick
            val w = arbiter.lastWindow
            if (navOn && navFull == null && (w.open || w.reopening)) {
                if (!p.frameKicked) {
                    p.frameKicked = true
                    navForceRender = true
                    lensKick.trySend(Unit)
                }
            } else {
                p.frameKicked = false
            }
        } else {
            navDark.notDark()
            if (card.isMapCard()) navDarkMeter.onMapWanted(SystemClock.elapsedRealtime())
        }
        if (lensRetryNow) {
            // Supervisore: caldo passato, la lente fallita si riprova una volta
            lensRetryNow = false
            p.failedFor = null
            p.failedAt = 0L
        }
        val sinceFail = SystemClock.elapsedRealtime() - p.failedAt
        val retryFailed = card != p.failedFor && sinceFail >= FAILED_RETRY_MS
        if (darkKept) {
            // Mai aprire per il nero, nemmeno se la sessione è caduta dopo il controllo qui sopra
        } else if (navOn) {
            // Con la navigazione l'apertura gira fuori dal pilota (NavLensOpener): intanto il
            // pilota disegna, pubblica l'anteprima e manda appena la lente è pronta (0.7.3)
            val resume = LensPolicy.resumePaused(s.status.value, p.pausedInDark,
                if (p.pausedAt > 0) SystemClock.elapsedRealtime() - p.pausedAt else 0L)
            if (!navOpener.busy && navShouldOpen(s, resume)) launchNavOpen(s)
        } else if (LensPolicy.whenOn(s.status.value, retryFailed) == LensPolicy.OnAction.OPEN) {
            pilotPhase = "apertura"
            if (s.open()) {
                p.failedFor = null
            } else {
                p.failedFor = card
                p.failedAt = SystemClock.elapsedRealtime()
            }
            // L'apertura può durare decine di secondi: la card può essere scaduta, oppure
            // "Chiudi" o la prova della lente sono arrivati nel frattempo
            if (lensTest) return
            card = currentCard()
            if (card == null) {
                p.shown = null
                noneOnLens()
                pilotPhase = "lente spenta"
                lensOff(s, navOn)
                return
            }
        } else if (s.status.value == GlassesSession.Status.FAILED && card != p.failedFor) {
            // Card nuova durante la pausa dopo un errore: si riprova alla fine della pausa
            val wait = FAILED_RETRY_MS - sinceFail
            scope.launch { delay(wait.coerceAtLeast(0)); lensKick.trySend(Unit) }
        }
        // Mappa dopo mappa: il ritmo lo dà la misura degli invii (NavLensPacer), non un secondo
        // fisso; la banda della live ha il suo, e con un testo nuovo il ritmo delle card. Una
        // card diversa (conferma, contenuto) parte subito.
        val paceAt = if (navOn && card.isNav) navPaceAt(card, p.shown) else 0L
        val paceWait = paceAt - SystemClock.elapsedRealtime()
        if (s.status.value == GlassesSession.Status.READY && card != p.shown && paceWait > 0) {
            wakeForPace(paceAt)
        } else if (navOn && s.status.value == GlassesSession.Status.READY && card.kind == LensCard.Kind.NAV &&
            card.isMapCard() && p.shown?.tag == NAV_DARK_TAG && navHoldMap()
        ) {
            // Dal nero alla mappa col collegamento ancora lento: al più un paio di secondi
            wakeForPace(SystemClock.elapsedRealtime() + NAV_DARK_HOLD_POLL_MS)
        } else if (card.tag == NAV_DARK_TAG && !navDark.canSendDark(SystemClock.elapsedRealtime())) {
            wakeForPace(SystemClock.elapsedRealtime() + NAV_DARK_HOLD_POLL_MS)
        } else if (s.status.value == GlassesSession.Status.READY && card != p.shown) {
            val shown = p.shown
            val flash = LensEmphasis.needsFlash(shown, card, noveltyPending, userScroll,
                continuation = LensEmphasis.isContinuation(shown, card))
            noveltyPending = false
            userScroll = false
            pilotPhase = "invio"
            if (flash && s.show(LensStatus.blank(card))) {
                noneOnLens()  // fotogramma vuoto: la domanda non si legge
                delay(LensEmphasis.FLASH_MS)
            }
            val sendAt = SystemClock.elapsedRealtime()
            if (s.show(card)) {
                val now = SystemClock.elapsedRealtime()
                if (navOn && shown == null) navRecovery.onLensShown(now)
                if (navOn) navVisibility.onShown(now, when {
                    card.tag == NAV_DARK_TAG -> NavLensVisibility.Shown.DARK
                    card.isNav -> NavLensVisibility.Shown.MAP
                    else -> NavLensVisibility.Shown.OTHER
                })
                onLensSent(card, now)
                p.shown = card
                markConfirmShown(card)
                homeOnLens = card.takeIf { HomeCards.isHome(it) }
                homeFlow.onShown(card, s.lastSendMs)
                if (card.kind != LensCard.Kind.STATUS && card.tag.isNotEmpty() && !card.isNav) {
                    shownWaiters.remove(card.tag)?.complete(true)
                }
                if (card.isNav) onNavSent(card, sendAt, s.lastSendMs, now)
            } else if (card.isNav) {
                onNavSendFailed(card, sendAt, SystemClock.elapsedRealtime() - sendAt, s.lastSendError)
                if (card.tag == NAV_DARK_TAG && navDark.onDarkFailed(SystemClock.elapsedRealtime()) && darkKept) {
                    // Sotto resterebbe accesa l'ultima mappa: si chiude come prima
                    NavLog.i(NAV_TAG, "lente nera non riuscita più volte di fila: chiudo la sessione")
                    navDark.endTail()
                    p.shown = null
                    lensOff(s, navOn)
                    return
                }
                // Dopo la fine della navigazione non c'è il tick che fa riprovare: "Sei arrivato"
                // resterebbe acceso per tutta la coda
                if (!navOn) wakeForPace(SystemClock.elapsedRealtime() + NAV_DARK_HOLD_POLL_MS)
            } else if (HomeCards.isHome(card)) {
                // Senza un'altra card nessuno riproverebbe: sulla lente resterebbe il fuoco di prima e
                // ogni tocco sarebbe ignorato
                NavLog.i(HomeMenuFlow.TAG, "card non inviata (${s.lastSendError ?: "lente non pronta"}), riprovo")
                wakeForPace(SystemClock.elapsedRealtime() + HOME_RETRY_MS)
            }
            if (navOn && card.isNav) {
                // Invii lenti da troppo: sessione e lente rifatte una volta (sezione 9, esperimento
                // P2), anche questo fuori dal pilota. Solo con la mappa piena e niente live, turno o
                // fotocamera calda: smontare la sessione toglierebbe lo stream e i comandi a metà
                // conversazione (punto 4)
                if (card.kind == LensCard.Kind.NAV && card.tag != NAV_DARK_TAG && !isBusy() && !camera.warm.value && !navOpener.busy &&
                    navPacer.shouldRecreate(SystemClock.elapsedRealtime())
                ) {
                    launchRecreate(s)
                    p.shown = null
                }
                wakeForPace(pacerFor(card).nextSendAt())
            } else {
                // Senza navigazione un secondo fra due card; con la navigazione dall'inizio dell'invio
                val wait = if (HomeCards.isHome(card)) HOME_SEND_GAP_MS
                else if (navOn) MIN_SEND_INTERVAL_MS - (SystemClock.elapsedRealtime() - sendAt) else MIN_SEND_INTERVAL_MS
                if (wait > 0) delay(wait)
            }
        }
        // Solo uno spegnimento ancora da venire (0.7.4): con la risposta finale già scaduta offAt()
        // resta nel passato e la sveglia "fra 0 ms" rifaceva girare il pilota subito, per sempre.
        // Senza navigazione non si vedeva (card nulla, il giro finisce prima); con la navigazione
        // il pilota girava migliaia di volte al secondo dalla prima live (P2 del 15/12)
        PilotWake.offDelayMs(autoOff.offAt(), SystemClock.elapsedRealtime())?.let { wait ->
            offTimer = scope.launch {
                delay(wait)
                lensKick.trySend(Unit)
            }
        }
    }

    /**
     * "Solo vicino alle manovre" con la lente nera a qualunque distanza ([NavPrefs.darkBetweenManeuvers]).
     * false = come fino alla 0.8.0 (nera solo fra manovre vicine, altrimenti sessione chiusa).
     */
    private fun navKeepDark(): Boolean =
        navPrefs.lensMode == LensNavMode.MANEUVERS_ONLY && navPrefs.darkBetweenManeuvers

    /**
     * Tratto nero lontano dalle manovre: la mappa non va sulla lente, quindi non si disegna (la
     * sessione aperta da sola non basta più a volerla). Riparte poco prima che la mappa torni.
     */
    private fun navDarkStretch(now: Long): Boolean =
        navKeepDark() && navState is NavState.Guiding && now >= navPeekUntil && lastDecision?.maneuverWindow != true &&
            !navManeuverSoon(now) && NavDarkPolicy.mapFar(arbiter.lastWindow.untilOpenS, arbiter.reopenLeadS)

    /** C'è un testo della live o del turno da mettere sotto la banda: allora si disegna anche nel nero. */
    private fun navStripWanted(): Boolean =
        autoOff.current() != null || (appMuted.value && controller.liveHub.value)

    /** Prima mappa dopo il nero: aspettare il collegamento veloce? ([NavDarkPolicy.holdMap]). */
    private fun navHoldMap(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val possible = navKeepDark() && navPrefs.linkBoost && now >= navLinkRetryAt && navState !is NavState.Arrived
        val hold = navDark.holdMap(now, navLinkFastSince, possible)
        // Senza anticipo (ricalcolo, stima saltata) non l'ha ancora chiesto nessuno
        if (hold && !GlassesLinkBoost.active) navLinkHintUntil = maxOf(navLinkHintUntil, now + NAV_LINK_HINT_MS)
        return hold
    }

    /** Card arrivata sulla lente: inizio o fine di un tratto nero, nel log con batteria e collegamento. */
    private fun onLensSent(card: LensCard, now: Long) {
        navDark.onShown()
        if (card.tag == NAV_DARK_TAG) {
            navDarkMeter.onDark(now, GlassesSdk.firstGlasses()?.batteryPct, GlassesLinkBoost.state())?.let { NavLog.i(NAV_TAG, it) }
        } else {
            navDarkEnd(if (card.isMapCard()) "mappa" else card.kind.name.lowercase(), map = card.isMapCard())
        }
    }

    /** Fine del tratto nero in corso, se c'è ([NavDarkMeter]). */
    private fun navDarkEnd(why: String, map: Boolean = false) {
        if (!navDarkMeter.running) return
        navDarkMeter.onEnd(SystemClock.elapsedRealtime(), why, GlassesSdk.firstGlasses()?.batteryPct, GlassesLinkBoost.state(), map)
            ?.let { NavLog.i(NAV_TAG, it) }
    }

    /** Mappa della navigazione da vedere (piena, piccola, banda, arrivo), non la lente nera. */
    private fun LensCard?.isMapCard(): Boolean = this != null && isNav && tag != NAV_DARK_TAG

    /**
     * Ultima card mandata alla lente: se è la conferma in corso, da adesso un gesto la può
     * confermare (dopo [ConfirmFocus.ARM_MS]); la comparsa si conta una volta sola, non a ogni
     * cambio di fuoco. Qualsiasi altra card la toglie dalla vista.
     */
    private fun markConfirmShown(card: LensCard) {
        if (NavPickCards.pickOf(card.tag) != null) {
            // Scelta della navigazione a voce: la comparsa si conta al primo invio di quel tag (il
            // cambio di mezzo o di fuoco non la riarma)
            if (navPickOnLensTag != card.tag) navPickShownAt = SystemClock.elapsedRealtime()
            navPickOnLensTag = card.tag
            lensConfirmId = null
            return
        }
        navPickOnLensTag = null
        if (card.tag == LensStatus.NAV_STOP_TAG || card.tag == LensStatus.NAV_LIVE_TAG) {
            navAsk?.takeIf { it.kind.tag == card.tag }?.let { if (it.shownAt == 0L) it.shownAt = SystemClock.elapsedRealtime() }
            lensConfirmId = null
            return
        }
        val c = confirm
        if (card.kind == LensCard.Kind.CONFIRM && c != null && card.tag == c.id) {
            if (lensConfirmId != c.id) {
                c.shownAt = SystemClock.elapsedRealtime()
                Log.i(TAG, "conferma ${c.id} sulla lente dopo ${c.shownAt - c.at} ms")
            }
            lensConfirmId = c.id
        } else {
            lensConfirmId = null
        }
    }

    /** Niente da mostrare: sessione chiusa, o solo il Display tolto se un'altra capability la usa. */
    private suspend fun lensOff(s: GlassesSession, navOn: Boolean) {
        // Decisione (a)9 (DAT-FASE0.md): dopo il silenzio anche la live chiude la sessione, e
        // touchpad e tasto di cattura tornano a Meta AI. La tiene aperta solo la fotocamera calda
        // (stream della sessione). L'HFP non la usa (Bluetooth classico). Con la navigazione
        // ("solo manovre" tra una manovra e l'altra, mappa nascosta) vale lo stesso.
        val keepSession = camera.warm.value || holdSuspended
        when (LensPolicy.whenOff(s.status.value, busyNow, keepSession, navActive = navOn)) {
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

    // ── navigazione: stato, fotogrammi, ripresa ─────────────────────────────

    /** Navigazione attiva a [now]: tutto tranne Idle, e un errore solo per [NAV_ERROR_SHOW_MS]. */
    private fun navActiveAt(now: Long): Boolean = when (navState) {
        NavState.Idle -> false
        is NavState.Error -> now - navErrorAt < NAV_ERROR_SHOW_MS
        else -> true
    }

    /**
     * Nuovo stato del motore (collector) con il numero della navigazione [id]: solo i tempi di
     * comparsa, il resto lo fa il pilota. Un numero nuovo è una navigazione nuova anche se lo stato
     * resta della stessa classe (errore dopo errore, calcolo dopo calcolo).
     */
    private fun onNavState(st: NavState, id: Long) {
        val prev = navState
        val now = SystemClock.elapsedRealtime()
        val newNav = id != navStateId
        if (st is NavState.Routing && (prev !is NavState.Routing || newNav)) navRoutingAt = now
        if (st is NavState.Error && (prev !is NavState.Error || newNav)) navErrorAt = now
        navStateId = id
        navState = st
        if (st::class != prev::class || newNav) NavLog.i(NAV_TAG, "navigazione #$id: ${st.javaClass.simpleName}")
    }

    /**
     * Inizio e fine della navigazione per la lente, e fotogrammi. Solo dal pilota della lente.
     * true = navigazione attiva.
     */
    private fun navTick(now: Long, s: GlassesSession): Boolean {
        val active = navActiveAt(now)
        // Confine fra due navigazioni dal numero del motore, non dall'Idle (0.7.3): una pulizia per
        // ogni navigazione anche se dalla guida si passa al calcolo senza Idle o il pilota era fermo
        when (val ch = navLifecycle.observe(navStateId, active)) {
            is NavLensLifecycle.Change.Started -> {
                navCleanup()
                navDarkEnd("navigazione_nuova")
                navDark.reset()
                navDarkMeter.reset()
                navLinkGraceUntil = 0L
                navLinkGraceJob?.cancel()
                navStartedAt = now
                navLinkHeldMs = 0L
                // Giri e disegni contati per navigazione (riga `stato` e riepilogo alla fine)
                pilotLoops = 0L
                navRenders = 0L
                pilotGuard.reset()
                navRenderGuard.reset()
                statLoops = 0L
                statRenders = 0L
                statPilotDenied = 0L
                statRenderDenied = 0L
                NavLog.i(NAV_TAG, "navigazione #${ch.id} attiva" +
                    (ch.previous?.let { " (la #$it non era finita per la lente: pulita adesso)" } ?: "") +
                    ": lente in modalità ${navPrefs.lensMode}, vista ${if (navPrefs.view3d) "3D" else "2D"}, " +
                    "strade x${navPrefs.roadGain}, fascia piccola ${if (navPrefs.smallBand) "accesa" else "spenta"}, " +
                    "collegamento veloce ${if (navPrefs.linkBoost) "chiesto" else "spento"}, " +
                    "fra le manovre ${if (navKeepDark()) "lente nera" else if (navPrefs.lensMode == LensNavMode.ALWAYS) "mappa" else "sessione chiusa"}")
                // Il motore è già partito (calcolo del percorso): ascoltatori=4 e navinfo/guida a 0 sono normali qui
                NavLog.i(NAV_TAG, "contatori all'avvio della #${ch.id} (motore già in calcolo): ${navCounters()}")
            }
            is NavLensLifecycle.Change.Ended -> {
                // Prima della pulizia: quanto collegamento veloce e quanti giri e disegni (batteria, cicli stretti)
                val durS = if (navStartedAt > 0) (now - navStartedAt) / 1000 else 0
                NavLog.i(NAV_TAG, "navigazione #${ch.id}: collegamento veloce tenuto ${navLinkHeldS(now)} s su $durS s, " +
                    "giri del pilota $pilotLoops (frenati ${pilotGuard.denied}), disegni $navRenders (fermati ${navRenderGuard.denied})")
                navDarkMeter.summary(now)?.let { NavLog.i(NAV_TAG, it) }
                val tailUntil = navDark.onNavEnded(
                    now, enabled = navKeepDark() && !_navVoiceOnly.value,
                    lensUp = s.status.value == GlassesSession.Status.READY,
                    arrivalShown = navWasArrived && navVisibility.mapNow(), dark = navVisibility.darkNow(),
                )
                navCleanup()
                navStartedAt = 0L
                startLinkGrace(now)
                NavLog.i(NAV_TAG, "navigazione #${ch.id} finita: " + if (tailUntil == null) "lente come senza navigazione"
                    else "lente nera ancora ${(tailUntil - now) / 1000} s, poi come senza navigazione")
                tailUntil?.let { wakeAt(it) }
                navEndAwake(now, tailUntil)
                // I contatori qualche secondo dopo: il pilota ha già chiuso la lente (P2 del 15/12: a fine
                // #1 "sessione READY lente=1", letti nello stesso giro prima della chiusura)
                val id = ch.id
                scope.launch {
                    delay(NAV_END_COUNTERS_DELAY_MS)
                    NavLog.i(NAV_TAG, "contatori ${NAV_END_COUNTERS_DELAY_MS / 1000} s dopo la fine della #$id: ${navCounters()}")
                }
            }
            NavLensLifecycle.Change.None -> {}
        }
        if (!active) {
            linkGraceTick(now)
            return false
        }
        navWasArrived = navState is NavState.Arrived
        if (navFramesResetPending) {
            navFramesResetPending = false
            navFrames.reset()
        }
        val wanted = navRenderWanted(now, s)
        navLinkTick(now, s)
        // Due fotogrammi al secondo solo dove servono (finestra di manovra, peek, arrivo, calcolo):
        // fuori uno al secondo anche col collegamento veloce, per la batteria degli occhiali
        navPacer.fastAllowed = navState !is NavState.Guiding || lastDecision?.maneuverWindow == true || now < navPeekUntil
        navSizeTick(now)
        navArrivalTick(now, wanted)
        // Apertura appena finita: fotogramma nuovo subito, così la lente non parte con quello
        // disegnato prima dell'apertura ("Calcolo il percorso" a guida partita, P1 bis del 15/12)
        val force = navForceRender
        navForceRender = false
        if (wanted) {
            renderNavFrames(now, s, force)
        } else if (navFull != null || navStrip != null) {
            // Niente disegno (e niente tile) finché la mappa non serve; il fotogramma vecchio non
            // deve ricomparire dopo: si ridisegna quando torna a servire
            navFull = null
            navStrip = null
            navFullInfo = null
            navStripInfo = null
        }
        return true
    }

    /**
     * Disegnare adesso? Solo se la mappa può andare sulla lente a breve: "Solo voce" mai;
     * l'anteprima della schermata sempre; occhiali scollegati, piegati o tolti no; con la lente su
     * (READY o in apertura) sì; altrimenti se la finestra di manovra è aperta o sta per aprirsi, o
     * con "mappa sempre" se la lente non è nascosta né contesa. Così con nessuno che guarda non
     * si consumano telefono e quota dei tile (review del 14/12, M1). Con la lente nera fra le
     * manovre la sessione è sempre pronta: lì si disegna solo per la banda della live e poco prima
     * che la mappa torni ([navDarkStretch]).
     */
    private fun navRenderWanted(now: Long, s: GlassesSession): Boolean {
        // L'arrivo va sulla lente anche con "Solo voce"; chiuso da chi indossa dopo la comparsa resta
        // chiuso (0.7.3): niente disegno se non per l'anteprima
        val arrived = navState is NavState.Arrived
        if (_navVoiceOnly.value && !arrived && now >= navPeekUntil) return false
        if (navPreviewWanted) return true
        if (arrived && navRecovery.hidden && now >= navPeekUntil) return false
        val g = GlassesSdk.firstGlasses()
        val usable = g == null || (g.link == GlassesLinkState.CONNECTED && g.hingeOpen != false && g.worn != false)
        if (!usable) return false
        val st = s.status.value
        val up = st == GlassesSession.Status.READY || st == GlassesSession.Status.OPENING
        if (navDarkStretch(now)) return up && navStripWanted()
        if (up) return true
        if (arrived || now < navPeekUntil) return true
        if (lastDecision?.maneuverWindow == true || navManeuverSoon(now) || arbiter.lastWindow.keepLens) return true
        return navPrefs.lensMode == LensNavMode.ALWAYS && !navRecovery.hidden && !navRecovery.contested(now)
    }

    /**
     * Collegamento con gli occhiali durante la navigazione (sezione 9): il livello si legge a ogni
     * giro (cambio nel log e nella riga `stato`, misure del ritmo da capo). La richiesta del
     * collegamento veloce dalla 0.7.4 la decide [NavLinkPolicy]: solo con la mappa davvero sulla
     * lente, durante l'apertura per la mappa, 4 s prima che la mappa torni e 3 s dopo che è sparita;
     * mai con la lente nera o spenta fra le manovre (P2 del 15/12: chiesto per minuti con la lente
     * spenta, occhiali al 30% di batteria all'ora). Mappa nascosta, "Solo voce" o fine: rilasciata.
     */
    private fun navLinkTick(now: Long, s: GlassesSession) {
        val st = GlassesLinkBoost.state()
        if (GlassesLinkBoost.fast(st)) {
            if (navLinkFastSince == 0L) navLinkFastSince = now
        } else {
            navLinkFastSince = 0L
        }
        if (st != navLink) {
            val before = navLink
            navLink = st
            if (before != null || st != null) NavLog.i(NAV_TAG, "collegamento ${before ?: "?"} -> ${st ?: "?"}" +
                if (GlassesLinkBoost.active) " (collegamento veloce chiesto, ${GlassesLinkBoost.requestState ?: "in attesa"})" else "")
            val fast = when {
                st == null -> null
                GlassesLinkBoost.fast(st) -> true
                st == "LOW" -> false
                else -> null
            }
            // Le misure di prima valevano per l'altro collegamento
            if (before != null && GlassesLinkBoost.fast(before) != GlassesLinkBoost.fast(st)) {
                navPacer.onLinkChanged(fast)
                navStripPacer.onLinkChanged(fast)
            }
        }
        val g = GlassesSdk.firstGlasses()
        val usable = g == null || (g.link == GlassesLinkState.CONNECTED && g.hingeOpen != false && g.worn != false)
        val voiceOnly = _navVoiceOnly.value && now >= navPeekUntil && navState !is NavState.Arrived
        val status = s.status.value
        val ready = status == GlassesSession.Status.READY
        val wantsMap = lastDecision?.card.isMapCard()
        val why = navLinkPolicy.decide(
            NavLinkPolicy.Input(
                nowMs = now,
                allowed = navPrefs.linkBoost && usable && !voiceOnly,
                mapOnLens = ready && navVisibility.mapNow(),
                opening = wantsMap && (navOpener.busy || status == GlassesSession.Status.OPENING),
                mapDueInS = navMapDueInS(now),
                // Anche con la sessione aperta (lente nera): con la mappa sulla lente vale già lei
                requested = now < navLinkHintUntil,
                overlayOnMap = ready && navVisibility.otherNow() && navMapUnderOverlay(now),
            )
        )
        val changed = why != navLinkWhy
        navLinkWhy = why
        val want = why != NavLinkPolicy.Why.NONE
        if (GlassesLinkBoost.terminated) {
            // Revocata dal DAT (TERMINATED): non vale più; si richiede dopo una pausa (punto 6)
            releaseNavLink(now, "revocato dal DAT (TERMINATED), adesso ${st ?: "?"}: " +
                if (want) "lo richiedo tra ${NAV_LINK_RETRY_MS / 1000} s" else "non serve")
            navLinkRetryAt = now + NAV_LINK_RETRY_MS
        } else if (GlassesLinkBoost.active && (!want || GlassesLinkBoost.staleDevice())) {
            releaseNavLink(now, if (want) "occhiali cambiati" else "niente mappa sulla lente da almeno ${NAV_LINK_TAIL_S} s e niente mappa in arrivo a breve: lente nera, spenta o nascosta")
        } else if (want && !GlassesLinkBoost.active && now >= navLinkRetryAt) {
            val ok = GlassesLinkBoost.acquire("JarvisNav.lens")
            // Non disponibile: niente richiesta (e niente riga nel log) a ogni giro, si riprova dopo la pausa
            if (!ok) navLinkRetryAt = now + NAV_LINK_RETRY_MS
            NavLog.i(NAV_TAG, if (ok) "collegamento veloce chiesto (MEDIUM, come la fotocamera): ${why.log}, adesso ${st ?: "?"}"
            else "collegamento veloce non disponibile (occhiali non trovati o API del DAT cambiata), riprovo tra ${NAV_LINK_RETRY_MS / 1000} s")
        } else if (changed && GlassesLinkBoost.active && want) {
            // Motivo nuovo con la richiesta aperta (mappa in arrivo -> mappa sulla lente, coda): solo nel log
            NavLog.i(NAV_TAG, "collegamento veloce tenuto: ${why.log}")
        }
    }

    /**
     * Secondi al ritorno della mappa da sola ("solo vicino alle manovre": la mappa torna
     * [LayeredLensArbiter.reopenLeadS] prima della finestra di manovra). null = non si sa, oppure
     * "mappa sempre" (la mappa c'è già), nascosta o contesa (non torna con la finestra).
     */
    private fun navMapDueInS(now: Long): Int? {
        if (navPrefs.lensMode != LensNavMode.MANEUVERS_ONLY) return null
        if (navRecovery.hidden || navRecovery.contested(now)) return null
        if (navState !is NavState.Guiding) return null
        val w = arbiter.lastWindow
        // Fermi da minuti nel nero, o occhiali tolti: niente anticipo tenuto per ore da un'auto parcheggiata
        if (navDark.idle) return null
        // Finestra "rilasciata" dopo la durata massima: la mappa non torna finché non si riapre
        if (w.released) return null
        val until = w.untilOpenS ?: return null
        val due = (until - arbiter.reopenLeadS).coerceAtLeast(0)
        // Ripresa bloccata (chiamata, foto): la lente resta spenta anche dentro la finestra, niente
        // collegamento veloce per tutta la chiamata (review della 0.7.4, punto 5). AudioManager solo
        // vicino al ritorno della mappa, non a ogni giro
        if (due <= NAV_LINK_BLOCK_CHECK_S && (capturing.get() > 0 || phoneCallNow())) return null
        return due
    }

    /**
     * Sotto la card sulla lente (domanda, conferma, avviso) la mappa c'è ancora e torna appena la
     * card se ne va: domanda sulla mappa, finestra di manovra, peek, "mappa sempre" non nascosta né
     * contesa. "Solo vicino alle manovre" fuori dalla finestra no: dopo la card la lente si spegne
     * (review della 0.7.4, punto 4).
     */
    private fun navMapUnderOverlay(now: Long): Boolean {
        if (navAsk?.let { now < it.until } == true) return true
        if (lastDecision?.maneuverWindow == true || now < navPeekUntil) return true
        return navPrefs.lensMode == LensNavMode.ALWAYS && !navRecovery.hidden && !navRecovery.contested(now)
    }

    /** Rilascia il collegamento veloce e conta quanto è stato tenuto (riga `stato`, contatori). */
    private fun releaseNavLink(now: Long, why: String) {
        val since = GlassesLinkBoost.activeSinceMs
        val held = if (since > 0) now - since else 0L
        if (navStartedAt > 0 && since > 0) navLinkHeldMs += (now - maxOf(since, navStartedAt)).coerceAtLeast(0)
        GlassesLinkBoost.release()
        navLinkWaited = false
        NavLog.i(NAV_TAG, "collegamento veloce rilasciato ($why), tenuto ${held / 1000} s")
    }

    /** Collegamento veloce tenuto nella navigazione in corso fino a [now], in secondi. */
    private fun navLinkHeldS(now: Long): Long {
        val since = GlassesLinkBoost.activeSinceMs
        val open = if (GlassesLinkBoost.active && since > 0 && navStartedAt > 0) now - maxOf(since, navStartedAt) else 0L
        return (navLinkHeldMs + open) / 1000
    }

    /**
     * Misura della mappa piena (decisione di Marco del 15/12, [NavBandPolicy]): piccola nei tratti
     * dritti, piena con la manovra in arrivo, di nuovo piccola qualche secondo dopo la manovra.
     * Calcolo, errore e arrivo sempre pieni. Il ritmo risponde per la misura scelta (misure separate
     * in [NavLensPacer]).
     *
     * Segnale: la finestra di manovra dell'ultima decisione dell'arbitro OPPURE [navManeuverSoon]
     * (40 s o 450/1000/100 m, avvio e ricalcolo), che contiene la finestra e la anticipa di circa
     * 15 s (review di `e1b17576`, punti 1 e 5). L'ultima decisione è del giro prima: col solo suo
     * segnale la lente riaperta all'apertura della finestra ("Solo vicino alle manovre", mappa
     * nascosta o contesa) partiva con la piccola già disegnata e si allargava un intervallo dopo;
     * e il rilascio della finestra per un contenuto in coda la stringeva a meno di 300 m dalla
     * svolta. Così il fotogramma pieno è già pronto quando la finestra si apre.
     */
    private fun navSizeTick(now: Long) {
        val compact = navBand.update(
            now, navPrefs.smallBand, navState is NavState.Guiding,
            window = lastDecision?.maneuverWindow == true, soon = navManeuverSoon(now),
        )
        if (compact != navCompact) {
            navCompact = compact
            NavLog.i(NAV_TAG, if (compact) "mappa piccola (tratto dritto, p50 ${navPacer.p50(true) ?: "-"} ms)"
            else "mappa piena (${if (navState is NavState.Guiding) "manovra vicina" else "fuori dalla guida"}, p50 ${navPacer.p50(false) ?: "-"} ms)")
        }
        navPacer.compact = compact
    }

    /**
     * Arrivo (punto 8 della review della 0.7.1): con la lente da riaprire il motore tiene "Sei
     * arrivato" un po' più a lungo a ogni giro, e dalla prima comparsa sulla lente ancora
     * [NavGuidance.ARRIVED_HOLD_MS] (al più [NavGuidance.ARRIVED_MAX_HOLD_MS] dall'arrivo). Senza
     * nessuno che guarda (occhiali tolti, piegati, scollegati) niente attesa.
     */
    private fun navArrivalTick(now: Long, wanted: Boolean) {
        if (navState !is NavState.Arrived) {
            navArrivalShown = false
            return
        }
        // Chiuso da chi indossa: niente attesa, il motore chiude l'arrivo 8 s dopo la comparsa
        if (!navArrivalShown && wanted && !navRecovery.hidden && GlassesSdk.firstGlasses() != null) {
            navEngine?.extendArrival(now + NAV_ARRIVAL_PENDING_MS)
        }
    }

    /**
     * Finestra di manovra in arrivo entro [NAV_BAND_LEAD_S] (stima della finestra, sezione 10),
     * primi secondi dopo avvio o ricalcolo, oppure non in guida.
     */
    private fun navManeuverSoon(now: Long): Boolean {
        val g = navState as? NavState.Guiding ?: return true
        if (g.rerouting || now - g.startedAtMs < NAV_FRESH_MS) return true
        if (g.reroutedAtMs?.let { now - it < NAV_FRESH_MS } == true) return true
        val until = arbiter.lastWindow.untilOpenS ?: return false
        // Mappa che torna in anticipo ("solo vicino alle manovre", lente da riaprire): piena da
        // subito, non prima la piccola e poi la piena 2 s dopo (review della 0.7.3, punto 7)
        val reopening = navPrefs.lensMode == LensNavMode.MANEUVERS_ONLY ||
            session.status.value != GlassesSession.Status.READY
        return until <= if (reopening) maxOf(NAV_BAND_LEAD_S, arbiter.reopenLeadS) else NAV_BAND_LEAD_S
    }

    private fun navCleanup() {
        arbiter.reset()
        navRecovery.reset()
        navVisibility.reset()
        navLinkPolicy.reset()
        navLinkWhy = NavLinkPolicy.Why.NONE
        navArrivalRenderedId = -1L
        pilotBrakeLogged = false
        renderBrakeLogged = false
        navFrames.reset()
        navSendStats.reset()
        navPacer.reset()
        navStripPacer.reset()
        navBand.reset()
        navCompact = false
        navLinkRetryAt = 0L
        navView3dShown = null
        navArrivalShown = false
        navPaceJob?.cancel()
        navPeekUntil = 0L
        navAsk = null
        navLastJpegKiB = null
        navLinkWaited = false
        navLinkHintUntil = 0L
        // Il collegamento veloce resta per [NAV_LINK_GRACE_MS] dopo la fine (startLinkGrace): due
        // navigazioni di fila non lo fanno scendere e risalire proprio durante l'apertura della lente
        navLinkFastSince = 0L
        navForceRender = false
        navFramesResetPending = false
        navRenderErrors = 0
        navLink = null
        navFull = null
        navStrip = null
        navFullInfo = null
        navStripInfo = null
        navRenderedAt = 0L
        lastRecoveryLog = null
        _navLensNote.value = null
        _navVoiceOnly.value = false
        _navPreview.value = null
        navPreviewSeq = -1L
        navWakeJob?.cancel()
        if (navRendererUsed) {
            navRendererUsed = false
            runCatching { Nav.renderer(appCtx).release() }
        }
    }

    /**
     * Disegna la mappa piena e, con un turno o una live in corso, la banda. Un fotogramma diventa
     * la card di navigazione solo se [NavLensFrames.shouldAdopt]; altrimenti resta la card di prima
     * (stesso navSeq: il pilota non la rimanda).
     */
    private fun renderNavFrames(now: Long, s: GlassesSession, force: Boolean = false) {
        // "Sei arrivato" si disegna subito una volta, poi al ritmo normale (0.7.4): prima l'arrivo
        // saltava intervallo minimo e ritmo a ogni giro, e col pilota in ciclo stretto erano 50.000
        // disegni negli 8 s dell'arrivo (P2 del 15/12, "disegno 0 ms")
        val arrivalPending = navState is NavState.Arrived && navArrivalRenderedId != navStateId
        if (!force && now - navRenderedAt < NAV_RENDER_MIN_MS && !arrivalPending) return
        // Lente su con un fotogramma già pronto: si disegna solo quando il prossimo può partire,
        // così l'anticipo vale davvero per l'invio (con 0,5 fotogrammi al secondo niente disegni a
        // vuoto). Con una live o un turno va sulla lente la banda: conta il suo ritmo
        val stripOn = isBusy() || autoOff.current() != null
        val paceAt = if (stripOn) navStripPacer.nextSendAt() else navPacer.nextSendAt()
        // Pronto solo se della misura giusta: al cambio fra piccola e piena il fotogramma nuovo si
        // disegna subito, non dopo un intervallo intero con quello vecchio (review, punto 1)
        val ready = if (stripOn) navStrip != null else navFull != null && navFullInfo?.mode == navLensMode(navState)
        if (!force && s.status.value == GlassesSession.Status.READY && ready && !navPreviewWanted &&
            now < paceAt - NAV_RENDER_AHEAD_MS && !arrivalPending
        ) {
            wakeForPace(paceAt - NAV_RENDER_AHEAD_MS)
            return
        }
        // Guardia globale (0.7.4): al più NAV_RENDERS_PER_S disegni al secondo, anche forzati. Il
        // tick al secondo riporta il pilota qui
        if (!navRenderGuard.tryAcquire(now)) {
            if (!renderBrakeLogged) {
                renderBrakeLogged = true
                NavLog.i(NAV_TAG, "disegni della navigazione oltre $NAV_RENDERS_PER_S al secondo: fermati " +
                    "(stato ${navState.javaClass.simpleName}, forzato ${if (force) 1 else 0})")
            }
            return
        }
        navRenders++
        navRenderedAt = now
        val st = navState
        val fix = navFix
        val r = try {
            Nav.renderer(appCtx).also { navRendererUsed = true }
        } catch (e: Exception) {
            Log.w(NAV_TAG, "disegno della navigazione non disponibile: ${e.javaClass.simpleName}")
            return
        }
        // Anticipo: ritardo stimato dell'invio più metà del periodo (sezione 9), vicino alla manovra
        // solo il ritardo; strade dalle preferenze; vista 3D se scelta (dalla sezione 9.8 la 3D non
        // pesa più della 2D: il ripiego sulla 2D di NavLensPacer è spento per difetto e scatta solo
        // con Config.lightFallback); fotogramma ridotto solo in modalità ridotta
        val near = (st as? NavState.Guiding)?.distanceToStepM?.let { it <= NAV_LEAD_NEAR_M } == true
        // Una sola scelta della vista per piccola e piena (review di `e1b17576`, punto 4): leggera se
        // lo è una delle due, così all'apertura della finestra non cambiano insieme misura e vista,
        // né la vista torna 3D a metà manovra
        val view3d = navPrefs.view3d && !(navPacer.lightOf(false) || (navPrefs.smallBand && navPacer.lightOf(true)))
        if (navPrefs.view3d && navView3dShown != view3d) {
            NavLog.i(NAV_TAG, if (view3d) "vista 3D (invii p50 ${navPacer.p50() ?: "-"} ms, collegamento ${navLink ?: "?"})"
            else "vista 2D al posto della 3D: invii al limite del timeout (p50 ${navPacer.p50() ?: "-"} ms, collegamento ${navLink ?: "?"})")
        }
        navView3dShown = view3d
        val options = NavRenderOptions(
            leadMs = navPacer.leadMs(near),
            style = NavMapStyle(view3d = view3d, roadGain = navPrefs.roadGain),
            scale = if (navPacer.reduced && navPrefs.reducedFrame) NAV_REDUCED_SCALE else 1f,
        )
        val full = navLensMode(st)
        renderMode(r, st, fix, full, now, options)?.let { (card, info) ->
            navFull = card
            navFullInfo = info
            if (st is NavState.Arrived) navArrivalRenderedId = navStateId
        }
        if (stripOn) {
            renderMode(r, st, fix, NavFrameMode.STRIP, now, options.copy(scale = 1f, leadMs = navStripPacer.leadMs(near)))?.let { (card, info) -> navStrip = card; navStripInfo = info }
        } else {
            navStrip = null
            navStripInfo = null
        }
    }

    /**
     * Modo del fotogramma della lente: mappa piccola nei tratti dritti solo in guida (con [st]
     * letto una volta sola: "Sei arrivato" arrivato fra due letture andrebbe nella piccola, review
     * punto 7), stessa misura della piena: 600x600, senza il tasto "Nascondi" dalla 0.7.3.
     */
    private fun navLensMode(st: NavState): NavFrameMode =
        NavFrameMode.lens(small = navCompact && st is NavState.Guiding, button = false)

    private fun renderMode(
        r: com.jarvis.voice.mobile.glasses.nav.NavFrameSource,
        st: NavState,
        fix: NavFix?,
        mode: NavFrameMode,
        now: Long,
        options: NavRenderOptions,
    ): Pair<LensCard, NavFrameInfo>? {
        val frame: NavFrame = try {
            r.render(st, fix, mode, now, options)
        } catch (e: Exception) {
            // Nel log esportabile (0.7.3): un disegno che fallisce a ogni giro lascia la lente sul
            // fotogramma di prima. La prima volta e poi ogni 20
            navRenderErrors++
            if (navRenderErrors == 1 || navRenderErrors % 20 == 0) {
                NavLog.i(NAV_TAG, "fotogramma $mode non disegnato (${navRenderErrors}a volta di fila): ${e.javaClass.simpleName} " +
                    (e.stackTrace.firstOrNull()?.let { "${it.fileName}:${it.lineNumber}" } ?: ""))
            }
            null
        } ?: return null
        if (navRenderErrors > 0) {
            NavLog.i(NAV_TAG, "fotogramma $mode di nuovo disegnato dopo $navRenderErrors errori")
            navRenderErrors = 0
        }
        val isFull = mode != NavFrameMode.STRIP
        val current = if (isFull) navFull else navStrip
        // Cambio fra FULL, FULL_BUTTON e BAND (tasto, mappa piccola) o di scala: il fotogramma nuovo va adottato
        val prev = if (isFull) navFullInfo else navStripInfo
        val sameMode = prev?.mode == mode && prev.scale == frame.info.scale
        if (current != null && sameMode && !navFrames.shouldAdopt(frame.info, now)) return null
        // Adottato: il renderer non ridisegna più la sua bitmap finché non ne arriva un altro
        runCatching { r.adopt(frame.info) }
        val card = LensCard(
            title = "",
            kind = if (isFull) LensCard.Kind.NAV else LensCard.Kind.NAV_STRIP,
            navFrame = frame.bitmap,
            navSeq = frame.info.seq,
            navSmall = frame.info.mode.small,
            tag = "nav",
        )
        return card to frame.info
    }

    /**
     * Ingressi dell'arbitro per la navigazione, null se non è attiva. Niente coordinate: distanze,
     * tempi, velocità.
     */
    private fun navLensInput(now: Long): NavLensInput? {
        if (!navActiveAt(now)) return null
        val st = navState
        val speed = navFix?.speedMps
        val mode = navPrefs.lensMode
        // "Sei arrivato" va sempre sulla lente, anche con la mappa nascosta o "Solo voce"
        val peek = now < navPeekUntil
        // "Hey Meta" con "Solo voce": la mappa per i 20 s del peek, poi di nuovo solo voce. All'arrivo
        // "Solo voce" non vale ("Sei arrivato" va sempre sulla lente), la chiusura di chi indossa sì:
        // la ripresa la toglie una volta sola, alla comparsa dell'arrivo (0.7.3)
        val hidden = navRecovery.hidden || (_navVoiceOnly.value && !peek && st !is NavState.Arrived)
        val line = NavLensFrames.navLine(st)
        val key = NavManeuverKey.of(st)
        return when (st) {
            NavState.Idle -> null
            is NavState.Guiding -> NavLensInput(
                full = navFull, strip = navStrip,
                distanceToStepM = st.distanceToStepM, timeToStepS = st.timeToStepS, speedMps = speed,
                walking = st.travelMode == NavTravelMode.WALKING,
                startedAtMs = st.startedAtMs, reroutedAtMs = st.reroutedAtMs, rerouting = st.rerouting,
                arrived = false, mode = mode, hiddenUntilWindow = hidden, navLine = line, peek = peek,
                maneuverKey = key, dark = navDarkCard, keepDark = navKeepDark(),
            )
            // Calcolo del percorso ed errore: come i primi 10 s di una guida (mappa o testo pieni).
            // Un calcolo più lungo (17 s nella prova del 16/12) resta nero, non torna alla home di Meta
            is NavState.Routing -> NavLensInput(
                full = navFull, strip = navStrip, distanceToStepM = null, timeToStepS = null, speedMps = speed,
                walking = st.travelMode == NavTravelMode.WALKING, startedAtMs = navRoutingAt, reroutedAtMs = null,
                rerouting = false, arrived = false, mode = mode, hiddenUntilWindow = hidden, navLine = line, peek = peek,
                maneuverKey = key, dark = navDarkCard, keepDark = navKeepDark(),
            )
            is NavState.Error -> NavLensInput(
                full = navFull, strip = navStrip, distanceToStepM = null, timeToStepS = null, speedMps = speed,
                walking = false, startedAtMs = navErrorAt, reroutedAtMs = null,
                rerouting = false, arrived = false, mode = mode, hiddenUntilWindow = hidden, navLine = line, peek = peek,
                maneuverKey = key,
            )
            is NavState.Arrived -> NavLensInput(
                full = navFull, strip = navStrip, distanceToStepM = null, timeToStepS = null, speedMps = speed,
                walking = false, startedAtMs = st.atMs, reroutedAtMs = null,
                rerouting = false, arrived = true, mode = mode, hiddenUntilWindow = hidden, navLine = line, peek = peek,
                maneuverKey = key, dark = navDarkCard, keepDark = navKeepDark(),
            )
        }
    }

    /**
     * Con la navigazione: la lente non è pronta e c'è qualcosa da mostrare. true = aprire adesso,
     * secondo [DefaultNavLensRecovery]; altrimenti una sveglia quando l'attesa finisce. [resumePaused]
     * = sessione rimasta in pausa dal nero ([LensPolicy.resumePaused]): vale come una lente da riaprire.
     */
    private fun navShouldOpen(s: GlassesSession, resumePaused: Boolean = false): Boolean {
        val st = s.status.value
        if (st != GlassesSession.Status.CLOSED && st != GlassesSession.Status.LENS_OFF && st != GlassesSession.Status.FAILED &&
            !resumePaused
        ) {
            return false
        }
        val now = SystemClock.elapsedRealtime()
        val g = GlassesSdk.firstGlasses()
        val action = navRecovery.next(
            NavRecoveryInput(
                nowMs = now,
                navActive = true,
                lensUp = false,
                wanted = true,
                glassesOpen = g?.hingeOpen != false,
                donned = g?.worn != false,
                linkConnected = g == null || g.link == GlassesLinkState.CONNECTED,
                phoneCall = phoneCallNow(),
                heyMetaGrace = HeyMeta.inVoiceGrace(),
                capturing = capturing.get() > 0,
                maneuverWindow = lastDecision?.maneuverWindow == true,
                maneuverKey = NavManeuverKey.of(navState),
                arrived = navState is NavState.Arrived,
            )
        )
        // Una conferma, un contenuto o un avviso non sono la mappa: l'attesa della ripresa (2 o
        // 8 s, pensata per non litigare con Meta sulla mappa) non li fa aspettare. Blocchi
        // (chiamata, occhiali, foto, "Hey Meta") e contesa valgono anche per loro.
        val layer = lastDecision?.layer
        if (action is NavRecoveryAction.WaitUntil &&
            (layer == LensLayer.CONFIRM || layer == LensLayer.CONTENT || layer == LensLayer.ALERT)
        ) {
            NavLog.i(NAV_TAG, "ripresa della lente: $layer non aspetta la ripresa della mappa, apro subito")
            return true
        }
        val logKey = when (action) {
            is NavRecoveryAction.WaitUntil -> "attesa"
            else -> action.toString()
        }
        if (logKey != lastRecoveryLog) {
            lastRecoveryLog = logKey
            val detail = when (action) {
                is NavRecoveryAction.WaitUntil -> "riapro tra ${action.atMs - now} ms"
                is NavRecoveryAction.Contested -> "lente contesa, riprovo tra ${(action.untilMs - now) / 1000} s o alla prossima manovra"
                else -> action.toString()
            }
            NavLog.i(NAV_TAG, "ripresa della lente: $detail")
        }
        when (action) {
            NavRecoveryAction.Reopen, NavRecoveryAction.None -> return true
            is NavRecoveryAction.WaitUntil -> wakeAt(action.atMs)
            is NavRecoveryAction.Contested -> wakeAt(action.untilMs)
            is NavRecoveryAction.Blocked, NavRecoveryAction.HiddenUntilWindow -> {}
        }
        return false
    }

    /** Sveglia il pilota a [atMs] (oltre al tick di [NAV_TICK_MS]). */
    private fun wakeAt(atMs: Long) {
        navWakeJob?.cancel()
        navWakeJob = scope.launch {
            delay((atMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            lensKick.trySend(Unit)
        }
    }

    /**
     * Squillo o chiamata (anche inoltrata), oppure IN_COMMUNICATION senza la nostra live: un'altra
     * app (WhatsApp) usa il microfono (DESIGN 2, punto 2; stesso criterio di RouteGuard).
     */
    private fun phoneCallNow(): Boolean {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return when (am.mode) {
            AudioManager.MODE_NORMAL -> false
            AudioManager.MODE_IN_COMMUNICATION -> !controller.liveHub.value
            else -> true
        }
    }

    /**
     * Anteprima per l'area Sviluppo della navigazione: copia del fotogramma che l'arbitro manda alla lente
     * (anche con gli occhiali spenti: il pilota decide lo stesso), solo se qualcuno la guarda. La
     * copia si fa qui, sul pilota, quindi mai su una bitmap che il renderer sta ridisegnando.
     */
    private fun publishNavPreview(lens: LensCard?) {
        if (!navPreviewWanted) return
        // Lente nera fra due manovre: l'anteprima mostra la mappa che c'è sotto, con la nota
        val dark = lens?.tag == NAV_DARK_TAG
        val card = if (dark) navFull else lens
        val bmp = card?.takeIf { it.isNav }?.navFrame ?: return
        if (card.navSeq == navPreviewSeq) return
        navPreviewSeq = card.navSeq
        val copy = try {
            bmp.copy(Bitmap.Config.ARGB_8888, false)
        } catch (e: Throwable) {
            null
        } ?: return
        val info = if (card.kind == LensCard.Kind.NAV) navFullInfo else navStripInfo
        val detail = "${if (card.kind != LensCard.Kind.NAV) "banda della live" else if (navSmallCard(card)) "mappa piccola" else "mappa piena"}, " +
            "fotogramma ${card.navSeq}" + (info?.takeIf { it.seq == card.navSeq }?.let {
                ", disegno ${it.drawMs} ms, tile mancanti ${it.tilesMissing}"
            } ?: "") + ", livello ${lastDecision?.layer ?: "?"}" + (if (dark) ", sulla lente nera (fra due manovre)" else "")
        _navPreview.value = NavPreview(copy, detail, SystemClock.elapsedRealtime())
    }

    private fun pacerFor(card: LensCard): NavLensPacer =
        if (card.kind == LensCard.Kind.NAV_STRIP) navStripPacer else navPacer

    /**
     * La card è la mappa piccola? Dalla card mandata ([LensCard.navSmall]), non dalla misura scelta
     * nel frattempo: per le misure del ritmo, che sono separate fra piccola e piena.
     */
    private fun navSmallCard(card: LensCard): Boolean = card.kind == LensCard.Kind.NAV && card.navSmall

    /**
     * Primo istante per mandare [card] dopo [shown]: la mappa al ritmo misurato, la banda della
     * live al suo, e con un testo nuovo della live al ritmo delle card ([MIN_SEND_INTERVAL_MS]):
     * prima della 0.7.1 il testo arrivava in circa 1 s, non al passo della mappa lenta.
     */
    private fun navPaceAt(card: LensCard, shown: LensCard?): Long {
        if (card.kind != LensCard.Kind.NAV_STRIP) return navPacer.nextSendAt()
        val newText = shown?.kind != LensCard.Kind.NAV_STRIP || shown.title != card.title || shown.body != card.body
        return if (newText) navStripPacer.nextSendAt(MIN_SEND_INTERVAL_MS) else navStripPacer.nextSendAt()
    }

    /** Sveglia il pilota a [atMs] per il prossimo fotogramma della mappa (sostituisce la precedente). */
    private fun wakeForPace(atMs: Long) {
        navPaceJob?.cancel()
        navPaceJob = scope.launch {
            delay((atMs - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            lensKick.trySend(Unit)
        }
    }

    /**
     * Collegamento veloce chiesto (GlassesLinkBoost) ma non ancora pronto: prima di aprire la lente
     * si aspetta al più [NAV_LINK_WAIT_MS], una volta per richiesta, che sia veloce con la richiesta
     * ACTIVE da almeno [NAV_LINK_STABLE_MS]. Prima bastava il livello di quell'istante: alla seconda
     * navigazione il collegamento era ancora MEDIUM dalla prima, la lente si apriva subito e la
     * discesa a LOW con la risalita (mezzo secondo di scollegamento ciascuna) cadevano dentro
     * l'apertura (P1 bis del 15/12). Gira nell'apertura ([NavLensOpener]), non nel pilota.
     */
    private suspend fun awaitFastLink(maxWaitMs: Long = NAV_LINK_WAIT_MS) {
        if (!GlassesLinkBoost.active || navLinkWaited) return
        navLinkWaited = true
        val t0 = SystemClock.elapsedRealtime()
        var stableSince = navLinkFastSince.takeIf { it > 0 && GlassesLinkBoost.requestState == LINK_ACTIVE } ?: 0L
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val fast = GlassesLinkBoost.fast(GlassesLinkBoost.state()) && GlassesLinkBoost.requestState == LINK_ACTIVE
            if (!fast) stableSince = 0L else if (stableSince == 0L) stableSince = now
            if (stableSince > 0 && now - stableSince >= NAV_LINK_STABLE_MS) break
            if (now - t0 >= maxWaitMs) break
            delay(100)
        }
        val now = SystemClock.elapsedRealtime()
        NavLog.i(NAV_TAG, "collegamento prima della lente: ${GlassesLinkBoost.state() ?: "?"} dopo ${now - t0} ms " +
            "(richiesta ${GlassesLinkBoost.requestState ?: "in attesa"}" +
            (if (stableSince > 0) ", veloce da ${now - stableSince} ms" else ", non stabile") + ")")
    }

    /**
     * Apre sessione e lente con la navigazione, fuori dal pilota ([NavLensOpener]): prima il
     * collegamento veloce (non all'arrivo né su richiesta: "Riprendi lente", "Hey Meta", live, dove
     * conta arrivare subito), poi `open`. Finita, il pilota ridisegna subito e manda.
     */
    private fun launchNavOpen(s: GlassesSession) {
        val waitLink = navState !is NavState.Arrived
        // Su richiesta ("Riprendi lente", "Hey Meta", live, turno) conta arrivare presto: si aspetta
        // al più 2 s. Prima non si aspettava affatto perché il MEDIUM era già chiesto; dalla 0.7.4
        // con la lente spenta non lo è, e la salita cadeva dentro l'apertura (review, punto 1)
        val maxWait = if (navRecovery.reopenRequested) NAV_LINK_WAIT_REQUESTED_MS else NAV_LINK_WAIT_MS
        // Collegamento veloce chiesto qui, prima dell'attesa: con la lente spenta non c'era (0.7.4,
        // NavLinkPolicy), e senza richiesta awaitFastLink non aspetterebbe niente
        val voiceOnly = _navVoiceOnly.value && SystemClock.elapsedRealtime() >= navPeekUntil
        if (waitLink && navPrefs.linkBoost && !voiceOnly && !GlassesLinkBoost.active && SystemClock.elapsedRealtime() >= navLinkRetryAt) {
            if (GlassesLinkBoost.acquire("JarvisNav.lens")) {
                NavLog.i(NAV_TAG, "collegamento veloce chiesto (MEDIUM, come la fotocamera): ${NavLinkPolicy.Why.OPENING.log}, adesso ${GlassesLinkBoost.state() ?: "?"}")
            }
        }
        val id = navStateId
        navOpener.launch("apertura", block = {
            if (waitLink) awaitFastLink(maxWait)
            s.open()
        }) { r ->
            if (id != navStateId) {
                // Apertura partita con la navigazione prima (review della 0.7.3, punto 6): il suo
                // esito non tocca la ripresa della navigazione nuova, che riparte pulita
                NavLog.i(NAV_TAG, "apertura della lente della navigazione #$id finita durante la #$navStateId " +
                    "(${if (r.ok) "riuscita" else "non riuscita"} in ${r.ms} ms): esito non applicato")
            } else if (r.ok) {
                navVisibility.onOpened()
                NavLog.i(NAV_TAG, "lente aperta in ${r.ms} ms (navigazione #$id, collegamento ${GlassesLinkBoost.state() ?: "?"})")
            } else {
                NavLog.i(NAV_TAG, "apertura della lente non riuscita in ${r.ms} ms (navigazione #$id" +
                    (r.error?.let { ", $it" } ?: "") + ", sessione ${s.status.value}): ripresa secondo la regola comune")
                navRecovery.onLensLost(SystemClock.elapsedRealtime(), LensLossCause.ERROR)
            }
            navForceRender = true
            lensKick.trySend(Unit)
        }
    }

    /**
     * Invii della mappa lenti da [NavLensPacer.Config.recreateAfterMs]: sessione e lente rifatte una
     * volta (P1: dopo "Riprendi lente", cioè sessione nuova, gli invii sono passati da 4-5 s a
     * 0,5-0,9 s; la causa più probabile resta il collegamento). Fuori dal pilota, come l'apertura.
     */
    private fun launchRecreate(s: GlassesSession) {
        val now = SystemClock.elapsedRealtime()
        val p50 = navPacer.p50()
        navPacer.onRecreated(now)
        NavLog.i(NAV_TAG, "invii lenti (p50 ${p50 ?: "-"} ms, collegamento ${navLink ?: "?"}): ricreo la sessione " +
            "(${navPacer.recreations}a volta)")
        // Collegamento veloce di nuovo prima della lente nuova (richiesta dal pilota, un thread solo)
        navLinkWaited = false
        if (navPrefs.linkBoost) GlassesLinkBoost.acquire("JarvisNav.lens")
        val id = navStateId
        navOpener.launch("ricreazione", block = {
            awaitFastLink()
            s.recreate()
        }) { r ->
            NavLog.i(NAV_TAG, "sessione ricreata: ${if (r.ok) "pronta" else "non riuscita${r.error?.let { " ($it)" } ?: ""}"} in ${r.ms} ms, " +
                "collegamento ${GlassesLinkBoost.state() ?: "?"}" + if (id != navStateId) " (navigazione #$id, adesso #$navStateId: esito non applicato)" else "")
            if (!r.ok && id == navStateId) navRecovery.onLensLost(SystemClock.elapsedRealtime(), LensLossCause.ERROR)
            navFramesResetPending = true
            navForceRender = true
            lensKick.trySend(Unit)
        }
    }

    /** Fine della navigazione: il collegamento veloce resta [NAV_LINK_GRACE_MS], poi il pilota lo rilascia. */
    private fun startLinkGrace(now: Long) {
        navLinkGraceJob?.cancel()
        if (!GlassesLinkBoost.active) {
            navLinkGraceUntil = 0L
            return
        }
        navLinkGraceUntil = now + NAV_LINK_GRACE_MS
        NavLog.i(NAV_TAG, "collegamento veloce tenuto ${NAV_LINK_GRACE_MS / 1000} s dopo la fine della navigazione")
        navLinkGraceJob = scope.launch {
            delay(NAV_LINK_GRACE_MS)
            lensKick.trySend(Unit)
        }
    }

    /**
     * Processo sveglio fino alla fine della coda nera ([tailUntil]) e dell'attesa del collegamento
     * veloce. Finita la guida la posizione non sveglia più il telefono: a schermo spento i timer si
     * fermano con la CPU e la sessione nera (e il collegamento) resterebbe aperta per minuti. Scade da solo.
     */
    private fun navEndAwake(now: Long, tailUntil: Long?) {
        val until = maxOf(tailUntil ?: 0L, navLinkGraceUntil)
        if (until > now) runCatching { navEndWake.acquire(until - now + NAV_END_WAKE_MARGIN_MS) }
    }

    /** Senza navigazione: collegamento veloce rilasciato a fine attesa (o subito se revocato). */
    private fun linkGraceTick(now: Long) {
        if (!GlassesLinkBoost.active) return
        if (now >= navLinkGraceUntil || GlassesLinkBoost.terminated || GlassesLinkBoost.staleDevice()) {
            navLinkGraceUntil = 0L
            releaseNavLink(now, "nessuna navigazione")
        }
    }

    /**
     * Contatori per il log a ogni inizio e fine di navigazione (0.7.3, per riconoscere una perdita
     * sul campo): motore (ascoltatori, servizio dei NavInfo, guida, voce, timer), lavori e cicli
     * degli occhiali, aperture, sessione DAT, bitmap del disegno, tile. A navigazione finita i
     * numeri del motore devono essere a zero, e gli altri uguali da una navigazione all'altra.
     */
    private fun navCounters(): String {
        val jobs = scope.coroutineContext[Job]?.children?.count { it.isActive } ?: -1
        val renderer = runCatching { Nav.renderer(appCtx).debugCounters() }.getOrDefault("-")
        val tiles = runCatching { Nav.tiles(appCtx).stats() }.getOrNull()
        return "${navEngine?.debugCounters() ?: "motore -"} | occhiali: lavori=$jobs cicli=${loops.count { it.isActive }} " +
            "aperture=${navOpener.launched}/${navOpener.done} pulizie=${navLifecycle.cleanups} anteprime=${navPreviewUsers.get()} " +
            "collegamento=${if (GlassesLinkBoost.active) 1 else 0} giri=$pilotLoops disegni=$navRenders | ${session.debugCounters()} | $renderer | " +
            "tile ${tiles?.let { "${it.requests}r/${it.downloaded}d/${it.sessions}s" } ?: "-"}"
    }

    /**
     * A navigazione attiva, ogni [NAV_WATCH_MS]: giro del pilota o apertura oltre
     * [NAV_PILOT_STALL_MS], thread principale che non risponde da [NAV_MAIN_STALL_MS] (con dove è
     * fermo: classi e righe, niente dati). Una riga per blocco.
     */
    private suspend fun navWatchdog() {
        val mainHandler = Handler(Looper.getMainLooper())
        var pilotWarnedFor = 0L
        var pilotIdleWarnedFor = 0L
        var openWarnedFor = 0L
        while (true) {
            delay(NAV_WATCH_MS)
            if (!navActive()) continue
            val now = SystemClock.elapsedRealtime()
            val since = pilotBusySince
            if (since > 0 && now - since >= NAV_PILOT_STALL_MS && pilotWarnedFor != since) {
                pilotWarnedFor = since
                NavLog.i(NAV_TAG, "pilota della lente fermo da ${now - since} ms (fase $pilotPhase, sessione ${session.status.value})")
            }
            // Pilota morto o che non si sveglia più (il tick lo sveglia ogni secondo a navigazione
            // attiva): nessun giro da più di NAV_PILOT_IDLE_MS
            val last = pilotLastLoopAt
            if (since == 0L && last > 0 && now - last >= NAV_PILOT_IDLE_MS && pilotIdleWarnedFor != last) {
                pilotIdleWarnedFor = last
                NavLog.i(NAV_TAG, "pilota della lente senza giri da ${now - last} ms (pilota ${if (pilotJob?.isActive == true) "vivo" else "MORTO"}, " +
                    "cicli vivi ${loops.count { it.isActive }}/${loops.size}, sessione ${session.status.value})")
            }
            val opening = navOpener.busyForMs(now)
            if (opening >= NAV_PILOT_STALL_MS && openWarnedFor != navOpener.startedAtMs) {
                openWarnedFor = navOpener.startedAtMs
                NavLog.i(NAV_TAG, "${navOpener.what} della lente in corso da $opening ms (sessione ${session.status.value}, " +
                    "collegamento ${GlassesLinkBoost.state() ?: "?"})")
            }
            val alive = CompletableDeferred<Unit>()
            mainHandler.post { alive.complete(Unit) }
            if (withTimeoutOrNull(NAV_MAIN_STALL_MS) { alive.await() } == null) {
                val stack = runCatching {
                    Looper.getMainLooper().thread.stackTrace.take(8)
                        .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                }.getOrDefault("?")
                NavLog.i(NAV_TAG, "thread principale fermo da più di $NAV_MAIN_STALL_MS ms: $stack")
                alive.await()
                NavLog.i(NAV_TAG, "thread principale di nuovo libero dopo ${SystemClock.elapsedRealtime() - now} ms")
            }
        }
    }

    /**
     * Invio di un fotogramma di navigazione fallito: nel log esportabile errore del DAT, durata,
     * ultimo peso misurato e collegamento (in P1 si vedeva solo "ko"), e pausa del ritmo.
     */
    private fun onNavSendFailed(card: LensCard, sendAt: Long, ms: Long, error: String?) {
        if (card.tag == NAV_DARK_TAG) {
            NavLog.i(NAV_TAG, "lente nera non mandata: ${error ?: "?"}, $ms ms")
            return
        }
        NavMetrics.recordLensSend(ms, false)
        val pacer = pacerFor(card)
        val small = navSmallCard(card)
        val changed = pacer.onSend(sendAt, ms, ok = false, small = small)
        NavLog.i(NAV_TAG, "invio fallito (${if (card.kind != LensCard.Kind.NAV) "banda" else if (small) "mappa piccola" else "mappa"}): ${error ?: "?"}, $ms ms, " +
            "fotogramma ${card.navSeq}, ultimo jpeg85 ${navLastJpegKiB?.let { "$it KiB" } ?: "-"}, collegamento ${navLink ?: "?"}, " +
            "timeout di fila ${pacer.timeouts}")
        if (changed && pacer === navPacer) logReduced(small)
    }

    private fun logReduced(small: Boolean) {
        val what = if (small) "mappa piccola" else "mappa piena"
        NavLog.i(NAV_TAG, if (navPacer.reducedOf(small)) "modalità ridotta ($what): invii lenti (p50 ${navPacer.p50(small)} ms), fotogramma ridotto e cadenza lenta"
        else "modalità ridotta finita ($what, p50 ${navPacer.p50(small)} ms)")
    }

    /**
     * Pezzo della riga `stato` sulla lente: collegamento (`+` = veloce chiesto, `veloce` = secondi
     * tenuti in questa navigazione), `nera` = secondi di lente nera con la sessione aperta, cadenza, ritardo stimato, ridotta, e dalla 0.7.4 giri del
     * pilota e disegni nella finestra di 10 s (normale: giri 10-40, disegni 0-20; un ciclo stretto
     * si vede subito, con `frenati` quando la guardia interviene).
     */
    private fun navLensStatus(): String {
        val now = SystemClock.elapsedRealtime()
        val loops = pilotLoops - statLoops
        val renders = navRenders - statRenders
        val pDenied = pilotGuard.denied - statPilotDenied
        val rDenied = navRenderGuard.denied - statRenderDenied
        statLoops = pilotLoops
        statRenders = navRenders
        statPilotDenied = pilotGuard.denied
        statRenderDenied = navRenderGuard.denied
        return "link=${navLink ?: "-"}${if (GlassesLinkBoost.active) "+" else ""} veloce=${navLinkHeldS(now)}s " +
            "nera=${navDarkMeter.openS(now)}s mappa=${if (navCompact) "piccola" else "piena"} cad=${navPacer.intervalMs()}ms " +
            "rit=${navPacer.latencyMs()}ms rid=${if (navPacer.reduced) 1 else 0}" +
            (if (navPacer.recreations > 0) " ricreata=${navPacer.recreations}" else "") +
            " giri10s=$loops disegni10s=$renders" +
            (if (pDenied > 0 || rDenied > 0) " frenati=$pDenied/$rDenied" else "")
    }

    /**
     * Fotogramma di navigazione arrivato sulla lente: il disegno riparte da qui per spostamento e
     * rotazione, la cadenza pure. Ogni [NavLensFrames.MEASURE_EVERY] fotogrammi nel log tempi di
     * invio (p50, p95), disegno e peso del JPEG a qualità 85 di una copia (M1: il DAT manda
     * proprio quello, in Base64). Niente coordinate.
     */
    private fun onNavSent(card: LensCard, sendAt: Long, sendMs: Long, now: Long) {
        // Card nera: pochi KiB, non dice niente sul ritmo della mappa
        if (card.tag == NAV_DARK_TAG) {
            NavLog.i(NAV_TAG, "lente nera ${if (navActive()) "fra due manovre (\"solo vicino alle manovre\")" else "dopo la fine della navigazione"}, " +
                "invio $sendMs ms")
            return
        }
        val pacer = pacerFor(card)
        val small = navSmallCard(card)
        if (pacer.onSend(sendAt, sendMs, ok = true, small = small) && pacer === navPacer) logReduced(small)
        // "Sei arrivato" sulla lente: 8 s da adesso (punto 8)
        if (navState is NavState.Arrived && !navArrivalShown) {
            navArrivalShown = true
            navEngine?.extendArrival(now + NavGuidance.ARRIVED_HOLD_MS)
            NavLog.i(NAV_TAG, "arrivo sulla lente")
        }
        val info = (if (card.kind == LensCard.Kind.NAV) navFullInfo else navStripInfo)
            ?.takeIf { it.seq == card.navSeq } ?: return
        runCatching { Nav.renderer(appCtx).markSent(info) }
        NavMetrics.recordLensSend(sendMs, true)
        navFrames.onSent(info, now)
        navSendStats.add(sendMs)
        if (!navSendStats.measureNow()) return
        val p50 = navSendStats.percentile(50)
        val p95 = navSendStats.percentile(95)
        val copy = try {
            card.navFrame?.copy(Bitmap.Config.ARGB_8888, false)
        } catch (e: Throwable) {
            null
        }
        scope.launch {
            val jpeg = copy?.let { b ->
                try {
                    ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.size()
                } finally {
                    b.recycle()
                }
            }
            jpeg?.let { navLastJpegKiB = it / 1024 }
            NavLog.i(NAV_TAG, "lente: fotogramma ${info.seq} ${info.mode} ${copy?.let { "${card.navFrame?.width}x${card.navFrame?.height}" } ?: ""} " +
                "(${navSendStats.count} mandati), invio $sendMs ms " +
                "(p50 $p50, p95 $p95 ms), cadenza ${navPacer.intervalMs()} ms, anticipo ${info.advancedM} m, collegamento ${navLink ?: "?"}, " +
                "disegno ${info.drawMs} ms, tile mancanti ${info.tilesMissing}, " +
                "jpeg85 ${jpeg?.let { "${it / 1024} KiB, base64 ${it * 4 / 3 / 1024} KiB" } ?: "non misurato"}")
        }
    }
}
