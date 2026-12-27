package com.jarvis.voice.glasses

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.display.Display
import com.meta.wearable.dat.display.addDisplay
import com.meta.wearable.dat.display.removeDisplay
import com.meta.wearable.dat.display.types.DisplayConfiguration
import com.meta.wearable.dat.display.types.DisplayState
import com.meta.wearable.dat.display.views.ActionRole
import com.meta.wearable.dat.display.views.Alignment
import com.meta.wearable.dat.display.views.ButtonStyle
import com.meta.wearable.dat.display.views.ContentScope
import com.meta.wearable.dat.display.views.Direction
import com.meta.wearable.dat.display.views.FlexBoxBackground
import com.meta.wearable.dat.display.views.IconName
import com.meta.wearable.dat.display.views.ImageSize
import com.meta.wearable.dat.display.views.TextColor
import com.meta.wearable.dat.display.views.TextStyle
import com.meta.wearable.dat.inputs.Inputs
import com.meta.wearable.dat.inputs.addInputs
import com.meta.wearable.dat.inputs.removeInputs
import com.meta.wearable.dat.inputs.types.CapturePressType
import com.meta.wearable.dat.inputs.types.InputEvent
import com.meta.wearable.dat.inputs.types.InputSource
import com.meta.wearable.dat.inputs.types.InputsConfiguration
import com.meta.wearable.dat.inputs.types.InputsState
import com.meta.wearable.dat.inputs.types.NavDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Una sessione DAT con la lente: sessione (AutoDeviceSelector) + capability Display, card a tutto
 * schermo con sendContent. Stesse sequenze della lab di fase 0 e di DisplayAccess 1.1.1:
 *  - sessione: start(), attesa di STARTED; PAUSED (tap singolo sul touchpad senza contenuto
 *    interattivo, cioè a lente spenta) si riprende con resume() senza ricrearla; una sessione
 *    STOPPED non riparte, se ne crea una nuova;
 *  - lente: parte in STOPPED e passa a STARTING solo dopo il ritorno di addDisplay, quindi
 *    STOPPED vale come "fallita" solo dopo essere uscita da STOPPED (hasStarted dell'esempio);
 *  - una lente ferma resta agganciata: removeDisplay prima di un nuovo addDisplay, altrimenti
 *    CAPABILITY_ALREADY_ADDED.
 * Se la sessione cade mentre serve ancora (occhiali piegati e riaperti, scollegati, un'altra app)
 * si riaggancia da sola appena gli occhiali sono di nuovo collegati e aperti, per [RECONNECT_WINDOW_MS].
 * Dopo lo stop di uno stream della fotocamera il link fa DISCONNECTED/CONNECTED in circa 0,5 s
 * senza fermare la sessione (fase 0, T4): attesa del link e [ConnectRetry] lo assorbono.
 *
 * Le sessioni si aprono quando servono e si chiudono subito dopo ([close]): mentre è aperta, il
 * Display è in uso esclusivo e il touchpad mette in pausa invece di servire Meta AI.
 *
 * La lente da sola non si spegne mai (fase 0, T2/T2b): chi la usa la spegne con [close] oppure,
 * se un'altra capability (fotocamera, HFP) usa ancora la sessione, con [releaseDisplay], che toglie
 * solo il Display (stato [Status.LENS_OFF]); [open] la riaccende e, se la lente non riparte sulla
 * sessione già aperta, riapre da zero. Riaprire da sessione chiusa costa 0,8-0,9 s (fase 0: il
 * primo addDisplay di una sessione circa 650 ms; 52 ms solo dopo un altro). Chi decide quando è
 * [LensAutoOff] con [LensPolicy].
 *
 * Comandi degli occhiali ([inputsWanted], capability Inputs, Beta): agganciati a ogni sessione
 * avviata, prima della lente (come BirdSpotter 1.1.1); gli eventi escono come [GlassesInput] da
 * [onInput]. Se Inputs è negata o non c'è, si registra l'errore ([inputsError]) e si va avanti:
 * restano il tasto della card e i comandi del telefono. Con [wearerCloseEnabled] una sessione
 * fermata da chi indossa gli occhiali (gesto di uscita della Neural Band, Meta AI; NON il tocco
 * prolungato, che apre Meta AI senza fermare la sessione) non si riaggancia: [onEndedByWearer].
 * Una pausa con la lente accesa e Inputs ACTIVE vuol dire comandi guasti: si riapre la sessione
 * (al più [MAX_SESSION_REVIVALS] volte), vedi [GlassesControls.pausedMeansBrokenInputs].
 *
 * La fotocamera ([GlassesCamera]) usa la stessa sessione: [withStartedSession] la apre se serve
 * (anche senza lente) e lo smontaggio la avvisa con [onSessionGone].
 *
 * Navigazione (DESIGN-navigazione.md 1.4 e 2): le card [LensCard.Kind.NAV] e [LensCard.Kind.NAV_STRIP]
 * passano la bitmap del fotogramma al DAT così com'è (niente riquadro, padding né scala). Con
 * [navRecovery] vero una sessione caduta NON si riaggancia da sola (niente finestra di
 * [RECONNECT_WINDOW_MS] né attese crescenti): si smonta e [onLensLost] dice perché, e quando
 * riaprire lo decide NavLensRecovery nel pilota della lente.
 */
class GlassesSession(private val scope: CoroutineScope) {

    enum class Status {
        /** Nessuna sessione. */
        CLOSED,
        /**
         * Occhiali non ancora collegati (link CONNECTING, tipico subito dopo la registrazione):
         * si aspetta il link e si ripete createSession (vedi [ConnectRetry]).
         */
        WAITING_DEVICE,
        /** Sessione o lente in apertura. */
        OPENING,
        /** Sessione avviata e lente pronta per sendContent. */
        READY,
        /** Sessione avviata, lente spenta da [releaseDisplay]: [open] la riaccende. */
        LENS_OFF,
        /** Tap singolo sul touchpad: in pausa, gli invii aspettano il resume. */
        PAUSED,
        /** Caduta mentre serviva: si riprova da soli. */
        RECONNECTING,
        /** Non aperta o non riagganciata: vedi [error]. */
        FAILED,
    }

    private val tag = "GlassesSession"
    private val mutex = Mutex()

    private val _status = MutableStateFlow(Status.CLOSED)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    /** Ultimo errore, già in italiano; azzerato a ogni apertura riuscita. */
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Tasto "Chiudi" della card toccato sulla lente (onClick: arriva solo senza Inputs attiva), con la card. */
    @Volatile var onCloseTapped: ((LensCard) -> Unit)? = null

    /** Voce di una lista con scelta toccata sulla lente (onClick): card e indice della voce. */
    @Volatile var onItemTapped: ((LensCard, Int) -> Unit)? = null

    /** Pulsante di una card di conferma toccato sulla lente (onClick): true = Conferma. */
    @Volatile var onConfirmTapped: ((LensCard, Boolean) -> Unit)? = null

    /** Errore di sessione del DAT (nome di DeviceSessionError), per il supervisore della live. */
    @Volatile var onSessionError: ((String) -> Unit)? = null

    /** Tasto dell'azione della card ([LensCard.actionLabel]) toccato sulla lente (onClick, senza Inputs). */
    @Volatile var onActionTapped: (() -> Unit)? = null

    /** Sessione smontata (chiusa, caduta, riaperta): chi la usava (fotocamera) la lascia. Sotto il mutex. */
    @Volatile internal var onSessionGone: (() -> Unit)? = null

    /** Chiedere la capability Inputs alla prossima sessione (preferenza "Usa i comandi degli occhiali"). */
    @Volatile var inputsWanted: () -> Boolean = { false }

    /** Comando dagli occhiali. Gira sul collector del DAT: va solo accodato, niente lavoro pesante. */
    @Volatile var onInput: ((GlassesInput) -> Unit)? = null

    /**
     * Una sessione fermata da chi indossa gli occhiali si chiude invece di riagganciarsi. Letto
     * alla fermata e di nuovo dopo [WEARER_CHECK_DELAY_MS] (un "Hey Meta" lo spegne per qualche
     * secondo, vedi HeyMeta.inVoiceGrace).
     */
    @Volatile var wearerCloseEnabled: () -> Boolean = { false }

    /** Sessione chiusa da chi indossa gli occhiali (gesto di uscita della band, Meta AI, un'altra app). */
    @Volatile var onEndedByWearer: (() -> Unit)? = null

    /**
     * Navigazione attiva: una caduta (sessione STOPPED, lente spenta da fuori) non fa partire il
     * riaggancio di [scheduleReconnect]; la sessione si smonta e [onLensLost] riceve la causa. La
     * chiusura di chi indossa resta quella di [onEndedByWearer]. Letto a ogni caduta.
     */
    @Volatile var navRecovery: () -> Boolean = { false }

    /** Lente persa con [navRecovery] vero, con la causa (per NavLensRecovery). Sessione già CLOSED. */
    @Volatile var onLensLost: ((LensLossCause) -> Unit)? = null

    /**
     * Mappa piena ([LensCard.Kind.NAV]) con il tasto "Nascondi" sotto l'immagine (true) oppure con
     * la sola immagine dentro una flexBox con onClick (false). Dalla 0.7.3 sempre false (decisione
     * di Marco dopo il P1 bis del 15/12: il tasto non serve, la mappa si chiude col medio): la
     * mappa resta 600x600. Resta [NON VERIFICATO] che la flexBox cliccabile conti come contenuto
     * interattivo (Select e Capture arrivano, il tocco non mette in pausa).
     */
    @Volatile var navButton: () -> Boolean = { false }

    /**
     * Card con cui una pausa si lascia com'è, anche con Inputs ACTIVE (lente nera della navigazione):
     * lì la pausa può essere una notifica o una chiamata, e riaprire la sessione ([reviveSession])
     * la toglierebbe e farebbe comparire la home di Meta solo per rimettere il nero. Quanto
     * aspettare lo decide il pilota ([LensPolicy.whenDark], [LensPolicy.resumePaused]).
     */
    @Volatile var leavePaused: (LensCard) -> Boolean = { false }

    /** Durata dell'ultimo sendContent (riuscito o no), in ms. */
    @Volatile var lastSendMs: Long = 0L
        private set

    /**
     * Errore dell'ultimo sendContent fallito (nome DAT e descrizione, oppure l'eccezione), null se
     * è riuscito. Il DAT 1.1.1 chiude l'attesa a 5 s con RENDERING_FAILED "Timeout waiting for
     * display response" (javap, `DisplaySessionImpl.sendDisplayOperation`).
     */
    @Volatile var lastSendError: String? = null
        private set

    private val _inputs = MutableStateFlow(InputsStatus.OFF)
    /** Stato dei comandi degli occhiali sulla sessione aperta. */
    val inputs: StateFlow<InputsStatus> = _inputs.asStateFlow()

    private val _inputsError = MutableStateFlow<String?>(null)
    /** Ultimo errore dei comandi, già in italiano; azzerato a ogni attivazione riuscita. */
    val inputsError: StateFlow<String?> = _inputsError.asStateFlow()

    @Volatile private var inputsCap: Inputs? = null
    private var inputsJobs: List<Job> = emptyList()
    /** Riattivazioni dei comandi su questa sessione (BirdSpotter: dopo una foto tacciono). */
    private var inputsRevivals = 0
    /** Riaperture della sessione per comandi guasti (pausa con la lente accesa), azzerate da [close]. */
    @Volatile private var sessionRevivals = 0
    /** Ultimo errore di sessione (nome DAT): distingue la chiusura di chi indossa da una caduta. */
    @Volatile private var lastSessionError: String? = null
    private var endCheckJob: Job? = null

    @Volatile private var session: DeviceSession? = null
    @Volatile private var display: Display? = null
    @Volatile private var displayState: DisplayState? = null
    private var sessionJobs: List<Job> = emptyList()
    private var displayJob: Job? = null
    private var reconnectJob: Job? = null
    /** true tra open() e close(): una caduta in questo intervallo va riagganciata. */
    @Volatile private var wanted = false
    /** true tra open() e releaseDisplay()/close(): il riaggancio rimette anche la lente. */
    @Volatile private var displayWanted = false
    @Volatile private var lastCard: LensCard? = null

    private val _pausedWithoutLens = MutableStateFlow(false)
    /**
     * Sessione in pausa (tap singolo) senza la lente: l'unica pausa "vera" (con la lente accesa la
     * card è interattiva e il tap dà Select). La live tiene muto il microfono finché dura.
     */
    val pausedWithoutLens: StateFlow<Boolean> = _pausedWithoutLens.asStateFlow()

    /**
     * Apre (o riprende) sessione e lente. true = pronta per [show]. Un'apertura cancellata a metà
     * (servizio fermato, scadenza del chiamante) o finita con un'eccezione del DAT smonta quello che
     * ha aperto e lascia FAILED: prima lo stato restava OPENING e nessuno riapriva più la lente (0.7.3).
     */
    suspend fun open(): Boolean = mutex.withLock {
        displayWanted = true
        opens++
        guardedOpen { openLocked() }
    }

    /**
     * [block] (sotto il mutex) con la pulizia degli esiti a metà: cancellato (servizio fermato,
     * scadenza del chiamante) o finito con un'eccezione del DAT (resume, start, addDisplay) smonta
     * quello che ha aperto e lascia FAILED. Prima l'eccezione usciva lasciando OPENING o
     * WAITING_DEVICE con la sessione a metà, e nessuno riapriva più la lente fino al riavvio
     * (review della 0.7.3, punto 3). Anche per [recreate].
     */
    private suspend fun guardedOpen(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        Log.w(tag, "apertura interrotta: sessione smontata")
        teardown()
        if (_status.value == Status.OPENING || _status.value == Status.WAITING_DEVICE) {
            _error.value = "Apertura della lente interrotta: riprovo."
            _status.value = Status.FAILED
        }
        throw e
    } catch (e: Exception) {
        Log.w(tag, "apertura fallita: ${e.javaClass.simpleName}, sessione smontata")
        runCatching { teardown() }
        _error.value = "Apertura della lente non riuscita (${e.javaClass.simpleName}): riprovo."
        _status.value = Status.FAILED
        false
    }

    /** Aperture chieste da quando esiste la sessione (per il log dei contatori della navigazione). */
    @Volatile private var opens = 0

    /**
     * Contatori per il log della navigazione (0.7.3): se crescono da una navigazione all'altra c'è
     * una perdita. Niente dati personali.
     */
    fun debugCounters(): String =
        "sessione=${if (session != null) 1 else 0} stato=${_status.value} lente=${if (display != null) 1 else 0} " +
            "lavori=${sessionJobs.count { it.isActive }}+${if (displayJob?.isActive == true) 1 else 0}+${inputsJobs.count { it.isActive }}" +
            "${if (reconnectJob?.isActive == true) " riaggancio" else ""} aperture=$opens"


    /** Senza [displayWanted] (riaggancio a lente spenta) riapre solo la sessione: true = sessione pronta. */
    private suspend fun openLocked(): Boolean {
        wanted = true
        if (!GlassesSdk.initialized.value) return fail("Il DAT non è inizializzato: completa la configurazione degli occhiali.")
        if (GlassesSdk.registration.value != Registration.REGISTERED) {
            return fail("Jarvis non è registrata in Meta AI: completa la configurazione degli occhiali.")
        }
        val before = session
        val s = ensureSession() ?: return false
        ensureInputs(s)
        if (!displayWanted) {
            _error.value = null
            _status.value = Status.LENS_OFF
            return true
        }
        if (ensureDisplay(s)) return true
        // Lente non riaccesa sulla sessione già aperta (dopo LENS_OFF, per esempio
        // CAPABILITY_ALREADY_ADDED con la removeDisplay non ancora finita): sessione nuova, il
        // percorso misurato in fase 0 (134 ms la sessione, 52 ms la lente).
        if (s !== before || !wanted || !displayWanted) return false
        Log.w(tag, "lente non riaccesa sulla sessione aperta: riapro la sessione")
        teardown()
        val fresh = ensureSession() ?: return false
        ensureInputs(fresh)
        return ensureDisplay(fresh)
    }

    /**
     * Spegne la lente: rimuove la capability Display e lascia aperta la sessione (serve ancora a
     * un turno o a una live in corso). Senza sessione non fa niente. Idempotente.
     */
    suspend fun releaseDisplay() = mutex.withLock {
        displayWanted = false
        lastCard = null
        val s = session ?: return@withLock
        if (display == null) return@withLock
        // display a null PRIMA di removeDisplay: lo STOPPED che segue non fa partire il riaggancio
        display = null
        displayState = null
        displayJob?.cancel(); displayJob = null
        val t0 = SystemClock.elapsedRealtime()
        runCatching { s.removeDisplay() }.onFailure { Log.w(tag, "removeDisplay: ${it.message}") }
        Log.i(tag, "lente spenta (removeDisplay in ${SystemClock.elapsedRealtime() - t0} ms), sessione aperta")
        if (_status.value == Status.READY || _status.value == Status.OPENING) _status.value = Status.LENS_OFF
    }

    /**
     * Esegue [block] con una sessione avviata, aprendola se serve (senza riaccendere una lente
     * spenta: a lente spenta la sessione resta LENS_OFF). null = sessione non apribile. Per la
     * fotocamera: [block] gira sotto il mutex, quindi deve essere breve (addCamera, start).
     */
    internal suspend fun <T> withStartedSession(block: (DeviceSession) -> T): T? = mutex.withLock {
        val current = session
        val s = if (current != null && wanted && current.state.value == DeviceSessionState.STARTED) {
            current
        } else {
            if (!openLocked()) return@withLock null
            session ?: return@withLock null
        }
        block(s)
    }

    private suspend fun ensureSession(): DeviceSession? {
        session?.let { s ->
            when (s.state.value) {
                DeviceSessionState.STARTED -> return s
                DeviceSessionState.PAUSED -> {
                    Log.i(tag, "sessione in pausa: resume()")
                    s.resume()
                    if (withTimeoutOrNull(RESUME_TIMEOUT_MS) { s.state.first { it == DeviceSessionState.STARTED } } != null) return s
                }
                else -> {}
            }
        }
        teardown()
        awaitEligibleDevice()
        _status.value = Status.OPENING
        val t0 = SystemClock.elapsedRealtime()
        val created = ConnectRetry.retry(
            windowMs = ConnectRetry.RETRY_WINDOW_MS,
            clock = SystemClock::elapsedRealtime,
            sleep = { delay(it) },
            onWait = { n, ms ->
                Log.i(tag, "createSession: occhiali non ancora idonei, tentativo ${n + 2} tra $ms ms")
                _status.value = Status.WAITING_DEVICE
            },
        ) { _ ->
            val r: ConnectRetry.Attempt<DeviceSession> = Wearables.createSession(AutoDeviceSelector()).fold(
                onSuccess = { ConnectRetry.Attempt.Ok(it) },
                onFailure = { e, _ ->
                    Log.w(tag, "createSession: ${e.name} ${e.description}")
                    if (GlassesErrors.isRetryableOpen(e.name)) ConnectRetry.Attempt.Retry(e.name)
                    else ConnectRetry.Attempt.Fail(e.name)
                },
            )
            r
        }
        val s = when (created) {
            is ConnectRetry.Attempt.Ok -> created.value
            is ConnectRetry.Attempt.Retry -> { fail(GlassesErrors.session(created.reason)); return null }
            is ConnectRetry.Attempt.Fail -> { fail(GlassesErrors.session(created.reason)); return null }
        }
        _status.value = Status.OPENING
        session = s
        lastSessionError = null
        inputsRevivals = 0
        // Stato ed errori raccolti PRIMA di start(), come negli esempi
        sessionJobs = listOf(
            scope.launch { s.state.collect { onSessionState(s, it) } },
            scope.launch {
                s.errors.collect { e ->
                    Log.w(tag, "errore di sessione ${e.name}: ${e.description}")
                    if (session === s) lastSessionError = e.name
                    _error.value = GlassesErrors.session(e.name)
                    if (GlassesErrors.isTerminal(e.name)) wanted = false
                    runCatching { onSessionError?.invoke(e.name) }
                }
            },
        )
        s.start()
        val st = withTimeoutOrNull(SESSION_START_TIMEOUT_MS) {
            s.state.first { it == DeviceSessionState.STARTED || it == DeviceSessionState.STOPPED }
        }
        if (st != DeviceSessionState.STARTED) {
            val state = s.state.value
            // Smontata subito: una sessione che parte in ritardo non deve restare aperta (né il
            // touchpad tolto a Meta AI) senza che nessuno la chiuda
            teardown()
            fail(_error.value ?: "Gli occhiali non hanno aperto la sessione (stato $state).")
            return null
        }
        Log.i(tag, "sessione STARTED in ${SystemClock.elapsedRealtime() - t0} ms")
        return s
    }

    /**
     * Subito dopo la registrazione (o l'accensione) il link è ancora CONNECTING e createSession
     * fallirebbe con NO_ELIGIBLE_DEVICE: si aspetta il link CONNECTED per al più
     * [ConnectRetry.DEVICE_WAIT_MS]. Scaduta l'attesa si prova lo stesso: decide il DAT.
     */
    private suspend fun awaitEligibleDevice() {
        if (ConnectRetry.anyEligible(GlassesSdk.devices.value.values)) return
        _status.value = Status.WAITING_DEVICE
        val t0 = SystemClock.elapsedRealtime()
        Log.i(tag, "occhiali non ancora collegati: aspetto il link CONNECTED")
        val ok = withTimeoutOrNull(ConnectRetry.DEVICE_WAIT_MS) {
            GlassesSdk.devices.first { ConnectRetry.anyEligible(it.values) }
        } != null
        val ms = SystemClock.elapsedRealtime() - t0
        if (ok) Log.i(tag, "occhiali collegati dopo $ms ms") else Log.w(tag, "occhiali non collegati dopo $ms ms: provo lo stesso")
    }

    private suspend fun ensureDisplay(s: DeviceSession): Boolean {
        display?.let {
            if (displayState == DisplayState.STARTED) {
                ready()
                return true
            }
            runCatching { s.removeDisplay() }
            displayJob?.cancel()
            display = null
        }
        _status.value = Status.OPENING
        val d = s.addDisplay(DisplayConfiguration()).fold(
            onSuccess = { it },
            onFailure = { e, _ ->
                Log.w(tag, "addDisplay: ${e.name} ${e.description}")
                fail(GlassesErrors.session(e.name))
                null
            },
        ) ?: return false
        display = d
        displayState = d.state.value
        displayJob?.cancel()
        var started = false
        displayJob = scope.launch {
            d.state.collect { st ->
                displayState = st
                if (st == DisplayState.STARTED) started = true
                // Lente spenta da fuori (un'altra app o una funzione di sistema) dopo essere partita
                if (started && (st == DisplayState.STOPPED || st == DisplayState.CLOSED) && display === d && wanted) {
                    // display resta impostato: la lente ferma è ancora agganciata e ensureDisplay
                    // deve toglierla (removeDisplay) prima del nuovo addDisplay, altrimenti
                    // CAPABILITY_ALREADY_ADDED a ogni tentativo. show() non invia: lo stato non è READY.
                    if (navRecovery()) {
                        Log.w(tag, "lente $st mentre serviva, navigazione attiva: decide la ripresa della navigazione")
                        checkNavLoss(s, displayOnly = d)
                    } else {
                        Log.w(tag, "lente $st mentre serviva: riaggancio")
                        scheduleReconnect()
                    }
                }
            }
        }
        // STOPPED iniziale: "fallita" solo dopo essere uscita da STOPPED (vedi sopra)
        var left = false
        val st = withTimeoutOrNull(DISPLAY_START_TIMEOUT_MS) {
            d.state.first {
                if (it != DisplayState.STOPPED) left = true
                it == DisplayState.STARTED || it == DisplayState.CLOSED || (it == DisplayState.STOPPED && left)
            }
        }
        if (st != DisplayState.STARTED) {
            val state = d.state.value
            // Tolta subito: una lente che parte in ritardo resterebbe accesa senza limite
            displayJob?.cancel(); displayJob = null
            display = null
            displayState = null
            runCatching { s.removeDisplay() }
            return fail("La lente non si è accesa (stato $state). Riprova; se continua, controlla il componente DAT sugli occhiali.")
        }
        ready()
        return true
    }

    private fun ready() {
        _error.value = null
        _status.value = Status.READY
    }

    private fun onSessionState(s: DeviceSession, st: DeviceSessionState) {
        if (session !== s) return
        Log.i(tag, "sessione $st")
        when (st) {
            DeviceSessionState.PAUSED -> {
                val lensShown = display != null && displayState == DisplayState.STARTED
                _pausedWithoutLens.value = display == null
                _status.value = Status.PAUSED
                if (lastCard?.let { leavePaused(it) } == true) {
                    Log.i(tag, "sessione in pausa con la lente nera: aspetto")
                } else if (GlassesControls.pausedMeansBrokenInputs(lensShown, _inputs.value == InputsStatus.ACTIVE, lastCard != null)) {
                    reviveSession(s)
                }
            }
            DeviceSessionState.STARTED -> {
                _pausedWithoutLens.value = false
                if (_status.value == Status.PAUSED) _status.value = when {
                    display != null -> Status.READY
                    !displayWanted -> Status.LENS_OFF
                    else -> Status.OPENING
                }
            }
            DeviceSessionState.STOPPED -> if (wanted && _status.value != Status.OPENING) {
                // Occhiali piegati, scollegati, gesto di uscita della band, Meta AI, un'altra app:
                // la sessione non riparte
                when {
                    navRecovery() -> checkNavLoss(s)
                    wearerCloseEnabled() -> checkWearerEnd(s)
                    else -> scheduleReconnect()
                }
            } else if (!wanted) {
                _status.value = if (_error.value != null) Status.FAILED else Status.CLOSED
            }
            else -> {}
        }
    }

    /**
     * PAUSED con la lente accesa, Inputs ACTIVE e una card (sempre con pulsanti): Inputs non
     * funziona più (fase 0, `app (3)` fase A: Inputs ACTIVE ma nessun evento, i tap danno la pausa
     * di sistema). Si riapre la sessione (chiudi, apri, Inputs, lente, ultima card), al più
     * [MAX_SESSION_REVIVALS] volte fino alla prossima [close].
     */
    private fun reviveSession(s: DeviceSession) {
        if (sessionRevivals >= MAX_SESSION_REVIVALS) {
            Log.w(tag, "sessione in pausa con la lente accesa e i comandi attivi: comandi guasti, già riaperta $sessionRevivals volte, lascio stare")
            return
        }
        sessionRevivals++
        Log.w(tag, "sessione in pausa con la lente accesa e i comandi attivi: comandi guasti, riapro la sessione ($sessionRevivals/$MAX_SESSION_REVIVALS)")
        scope.launch {
            val ok = mutex.withLock {
                if (session !== s || !wanted || s.state.value != DeviceSessionState.PAUSED) return@withLock false
                teardown()
                openLocked()
            }
            if (ok) lastCard?.let { show(it) }
        }
    }

    /**
     * Sessione fermata mentre serviva, con i comandi degli occhiali accesi: se l'ha chiusa chi li
     * indossa ([GlassesControls.endedByWearer]: occhiali ancora collegati, aperti e indossati) si
     * chiude tutto e si avvisa [onEndedByWearer]; altrimenti riaggancio come sempre. Cerniera e
     * indossati arrivano fino a 928 ms dopo l'errore (fase 0, piega): si guarda dopo
     * [WEARER_CHECK_DELAY_MS].
     */
    private fun checkWearerEnd(s: DeviceSession) {
        // Un riaggancio già partito (lente STOPPED prima della sessione) aspetta almeno
        // RECONNECT_FIRST_DELAY_MS, più di questa verifica: se è stato chi li indossa, si ferma.
        if (endCheckJob?.isActive == true) return
        _status.value = Status.RECONNECTING
        endCheckJob = scope.launch {
            delay(WEARER_CHECK_DELAY_MS)
            if (!wanted || session !== s) return@launch
            val g = GlassesSdk.firstGlasses()
            val err = lastSessionError
            // Riletto dopo l'attesa: un "Hey Meta" arrivato nel frattempo lo spegne (Meta AI che
            // prende la lente non è il gesto di uscita)
            if (!wearerCloseEnabled()) {
                Log.i(tag, "sessione ferma (errore ${err ?: "-"}), chiusura di chi indossa non attiva adesso: riaggancio")
                scheduleReconnect()
                return@launch
            }
            if (!GlassesControls.endedByWearer(err, g?.link, g?.hingeOpen, g?.worn)) {
                Log.i(tag, "sessione ferma (errore ${err ?: "-"}, link ${g?.link}, cerniera aperta ${g?.hingeOpen}, indossati ${g?.worn}): riaggancio")
                scheduleReconnect()
                return@launch
            }
            Log.i(tag, "sessione chiusa da chi indossa gli occhiali (errore ${err ?: "-"}, link ${g?.link}, indossati ${g?.worn}): niente riaggancio")
            val closed = mutex.withLock {
                if (!wanted || session !== s) return@withLock false
                wanted = false
                displayWanted = false
                lastCard = null
                reconnectJob?.cancel()
                reconnectJob = null
                teardown()
                _error.value = null
                _status.value = Status.CLOSED
                true
            }
            if (closed) onEndedByWearer?.invoke()
        }
    }

    /**
     * Caduta con la navigazione attiva ([navRecovery]): come [checkWearerEnd] si guarda dopo
     * [WEARER_CHECK_DELAY_MS] lo stato degli occhiali. Chiusa da chi indossa (con [wearerCloseEnabled])
     * = [onEndedByWearer] come sempre; altrimenti la sessione si smonta senza riaggancio e
     * [onLensLost] riceve la causa: occhiali piegati, tolti o scollegati = [LensLossCause.DEVICE],
     * fine senza errore o SESSION_ENDED_BY_DEVICE con gli occhiali addosso = un'altra sessione
     * (Meta AI, navigatore Meta, Companion), altro errore = [LensLossCause.ERROR].
     */
    private fun checkNavLoss(s: DeviceSession, displayOnly: Display? = null) {
        if (endCheckJob?.isActive == true) return
        reconnectJob?.cancel()
        reconnectJob = null
        _status.value = Status.RECONNECTING
        endCheckJob = scope.launch {
            delay(WEARER_CHECK_DELAY_MS)
            if (!wanted || session !== s) return@launch
            // Solo la lente (Display STOPPED) e la sessione ancora avviata: si toglie il Display e
            // basta. Smontare la sessione chiuderebbe anche la fotocamera pronta e i comandi della
            // live per una lente che si riaggancia in 52 ms (T2).
            if (displayOnly != null && s.state.value == DeviceSessionState.STARTED) {
                val dropped = mutex.withLock {
                    if (!wanted || session !== s || display !== displayOnly) return@withLock false
                    display = null
                    displayState = null
                    displayJob?.cancel(); displayJob = null
                    runCatching { s.removeDisplay() }.onFailure { Log.w(tag, "removeDisplay: ${it.message}") }
                    displayWanted = false
                    lastCard = null
                    _error.value = null
                    _status.value = Status.LENS_OFF
                    true
                }
                if (dropped) {
                    Log.w(tag, "lente spenta da fuori con la navigazione attiva: sessione tenuta, ripresa del solo Display")
                    onLensLost?.invoke(LensLossCause.DISPLAY)
                }
                return@launch
            }
            val g = GlassesSdk.firstGlasses()
            val err = lastSessionError
            val byWearer = wearerCloseEnabled() && GlassesControls.endedByWearer(err, g?.link, g?.hingeOpen, g?.worn)
            val cause = when {
                byWearer -> LensLossCause.WEARER
                g == null || g.link != GlassesLinkState.CONNECTED || g.hingeOpen == false || g.worn == false -> LensLossCause.DEVICE
                err == null || err == "SESSION_ENDED_BY_DEVICE" -> LensLossCause.OTHER_SESSION
                else -> LensLossCause.ERROR
            }
            Log.w(tag, "lente persa con la navigazione attiva: $cause (errore ${err ?: "-"}, link ${g?.link}, " +
                "cerniera aperta ${g?.hingeOpen}, indossati ${g?.worn}), niente riaggancio automatico")
            val dropped = mutex.withLock {
                if (!wanted || session !== s) return@withLock false
                wanted = false
                displayWanted = false
                lastCard = null
                reconnectJob?.cancel()
                reconnectJob = null
                teardown()
                _error.value = null
                _status.value = Status.CLOSED
                true
            }
            if (!dropped) return@launch
            if (byWearer) onEndedByWearer?.invoke() else onLensLost?.invoke(cause)
        }
    }

    /**
     * Riaggancio dopo una caduta: aspetta occhiali collegati e non piegati (riaprirli richiede
     * ~15 s, misura MyPOV), poi riapre con attesa crescente e rimanda l'ultima card. Con la
     * navigazione attiva ([navRecovery], caso raro: un riaggancio partito prima della navigazione)
     * la finestra di [RECONNECT_WINDOW_MS] non vale.
     */
    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        _status.value = Status.RECONNECTING
        reconnectJob = scope.launch {
            val deadline = SystemClock.elapsedRealtime() + RECONNECT_WINDOW_MS
            fun left(): Long = if (navRecovery()) Long.MAX_VALUE else deadline - SystemClock.elapsedRealtime()
            var backoff = RECONNECT_FIRST_DELAY_MS
            while (wanted && left() > 0) {
                withTimeoutOrNull(left()) {
                    GlassesSdk.devices.first { ConnectRetry.anyEligible(it.values) }
                } ?: break
                delay(backoff)
                if (!wanted) break
                val ok = mutex.withLock { if (wanted) openLocked() else false }
                if (ok) {
                    Log.i(tag, "riagganciata")
                    lastCard?.let { show(it) }
                    return@launch
                }
                if (!wanted) break   // errore terminale durante la riapertura
                _status.value = Status.RECONNECTING
                backoff = (backoff * 2).coerceAtMost(RECONNECT_MAX_DELAY_MS)
            }
            // Finestra scaduta, oppure un errore terminale (caldo, batteria, versione) ha tolto
            // il "serve ancora": niente più tentativi, si smonta e resta l'errore da mostrare.
            // (close() invece cancella questo job e non arriva qui.)
            wanted = false
            if (_error.value == null) _error.value = "Occhiali non raggiungibili: riaprili, indossali e riprova."
            mutex.withLock { teardown() }
            _status.value = Status.FAILED
        }
    }

    /** Card a tutto schermo. false = lente non pronta o invio rifiutato (vedi [error]). */
    suspend fun show(card: LensCard): Boolean {
        lastCard = card
        val d = display ?: return false
        if (_status.value != Status.READY) return false
        val t0 = SystemClock.elapsedRealtime()
        val result = try {
            d.sendContent { render(card) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "sendContent: ${e.javaClass.simpleName} ${e.message}")
            lastSendError = e.javaClass.simpleName
            return false
        } finally {
            lastSendMs = SystemClock.elapsedRealtime() - t0
        }
        return result.fold(
            onSuccess = { ok ->
                lastSendError = if (ok) null else "rifiutato"
                ok
            },
            onFailure = { e, _ ->
                Log.w(tag, "sendContent: ${e.name} ${e.description}")
                lastSendError = "${e.name} ${e.description}".trim()
                _error.value = GlassesErrors.display(e.name)
                false
            },
        )
    }

    /**
     * Sessione e lente rifatte da capo (navigazione con invii lenti, DESIGN-navigazione.md sezione
     * 9): smonta e riapre sotto il mutex, così lo STOPPED della vecchia non conta come caduta (la
     * sessione è già staccata). true = di nuovo pronta; l'ultima card la rimanda il pilota.
     */
    suspend fun recreate(): Boolean = mutex.withLock {
        if (!wanted || !displayWanted) return@withLock false
        endCheckJob?.cancel()
        endCheckJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        teardown()
        guardedOpen { openLocked() }
    }

    /**
     * Chiude lente e sessione e ferma il riaggancio. Idempotente. Dopo un errore lo stato resta
     * [Status.FAILED] (senza sessione), così l'errore resta visibile fino alla prossima apertura.
     */
    fun close() {
        wanted = false
        displayWanted = false
        sessionRevivals = 0
        reconnectJob?.cancel()
        reconnectJob = null
        endCheckJob?.cancel()
        endCheckJob = null
        lastCard = null
        scope.launch {
            mutex.withLock {
                // Un open() arrivato tra close() e questo lock ha già rimesso wanted=true e ha
                // aperto (o riusato) la sessione: non va smontata.
                if (wanted) return@withLock
                teardown()
                if (_status.value != Status.FAILED) _status.value = Status.CLOSED
            }
        }
    }

    /** Smonta lente e sessione (come closeSession della lab). Sotto [mutex] o prima di ricrearle. */
    private fun teardown() {
        val s = session ?: return
        _pausedWithoutLens.value = false
        runCatching { onSessionGone?.invoke() }.onFailure { Log.w(tag, "fotocamera allo smontaggio: ${it.message}") }
        detachInputs(s)
        runCatching { if (display != null) s.removeDisplay() }
        displayJob?.cancel(); displayJob = null
        display = null
        displayState = null
        session = null   // prima di stop(): lo STOPPED che segue non è più di questa sessione
        runCatching { s.stop() }
        sessionJobs.forEach { it.cancel() }
        sessionJobs = emptyList()
    }

    // ── comandi degli occhiali (Inputs, Beta) ────────────────────────────────

    /**
     * Preferenza cambiata: aggancia o toglie i comandi sulla sessione già avviata (altrimenti
     * vale dalla prossima).
     */
    fun refreshInputs() {
        scope.launch {
            mutex.withLock {
                val s = session ?: return@withLock
                if (s.state.value == DeviceSessionState.STARTED) ensureInputs(s)
            }
        }
    }

    /**
     * Aggancia Inputs a una sessione avviata (doc: "You cannot add Inputs to a session that has not
     * started"). Idempotente; preferenza spenta = la toglie. Non blocca: l'attivazione è
     * asincrona (ACTIVE entro 10 s, poi ACTIVATION_TIMEOUT). Ogni fallimento, eccezioni comprese
     * (modulo assente, DWA vecchia), lascia la sessione com'è.
     */
    private fun ensureInputs(s: DeviceSession) {
        if (!inputsWanted()) {
            detachInputs(s)
            _inputs.value = InputsStatus.OFF
            _inputsError.value = null
            return
        }
        if (inputsCap != null) return
        _inputs.value = InputsStatus.ACTIVATING
        val result = try {
            s.addInputs(InputsConfiguration(sources = INPUT_SOURCES, consumeBack = true))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(tag, "addInputs: ${e.javaClass.simpleName} ${e.message}")
            inputsFailed("UNAVAILABLE")
            return
        }
        val inputs = result.fold(
            onSuccess = { it },
            onFailure = { e, _ ->
                Log.w(tag, "addInputs: ${e.name} ${e.description}")
                inputsFailed(e.name)
                null
            },
        ) ?: return
        inputsCap = inputs
        Log.i(tag, "comandi degli occhiali agganciati (sorgenti ${INPUT_SOURCES.joinToString()}), attendo ACTIVE")
        var wasActive = false
        inputsJobs = listOf(
            scope.launch {
                inputs.state.collect { st ->
                    Log.i(tag, "comandi degli occhiali $st")
                    when (st) {
                        InputsState.ACTIVE -> {
                            wasActive = true
                            _inputsError.value = null
                            _inputs.value = InputsStatus.ACTIVE
                        }
                        InputsState.ACTIVATING -> if (_inputs.value != InputsStatus.FAILED) _inputs.value = InputsStatus.ACTIVATING
                        // INACTIVE è anche lo stato iniziale: conta solo dopo ACTIVE
                        InputsState.INACTIVE -> if (wasActive && inputsCap === inputs) {
                            wasActive = false
                            if (inputs.errors.value == null) reviveInputs(s, inputs)
                        }
                        InputsState.DEACTIVATING -> {}
                    }
                }
            },
            scope.launch {
                inputs.errors.collect { e ->
                    if (e == null) return@collect
                    Log.w(tag, "comandi degli occhiali, errore ${e.name}: ${e.description}")
                    if (inputsCap === inputs) {
                        inputsFailed(e.name)
                        // Tolti dalla sessione: la prossima apertura (anche sulla stessa sessione,
                        // lente spenta e riaccesa) li riaggancia invece di trovarli "già agganciati"
                        scope.launch { mutex.withLock { if (session === s && inputsCap === inputs) detachInputs(s) } }
                    }
                }
            },
            scope.launch {
                inputs.events.collect { ev ->
                    val input = ev.toGlassesInput()
                    try {
                        onInput?.invoke(input)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(tag, "comando $input: ${e.javaClass.simpleName} ${e.message}")
                    }
                }
                Log.i(tag, "comandi degli occhiali: flusso degli eventi finito")
            },
        )
    }

    /**
     * Comandi tornati INACTIVE senza errore con la sessione ancora avviata (BirdSpotter: dopo una
     * foto tacciono e non tornano da soli): si tolgono e si riagganciano, al più
     * [MAX_INPUTS_REVIVALS] volte per sessione. Se il DAT li sta già riavviando (riaggancio della
     * sessione) non si tocca niente. Tolti gli occhiali (doff) o finiti i tentativi si tolgono
     * dalla sessione, così la prossima apertura della lente li riaggancia.
     */
    private fun reviveInputs(s: DeviceSession, dead: Inputs) {
        scope.launch {
            delay(INPUTS_REVIVE_DELAY_MS)
            mutex.withLock {
                if (session !== s || inputsCap !== dead || s.state.value != DeviceSessionState.STARTED) return@withLock
                // Dopo un riaggancio della sessione il DAT li riavvia da solo (INACTIVE senza
                // errore, poi ACTIVATING e ACTIVE): se non sono più INACTIVE non si tocca niente
                if (dead.state.value != InputsState.INACTIVE) {
                    Log.i(tag, "comandi degli occhiali ${dead.state.value}: si riprendono da soli, niente riaggancio")
                    return@withLock
                }
                if (GlassesSdk.firstGlasses()?.worn == false) {
                    // Tolti dalla sessione: la prossima apertura della lente li riaggancia
                    Log.i(tag, "comandi degli occhiali inattivi: occhiali tolti, li riaggancio alla prossima apertura")
                    detachInputs(s)
                    return@withLock
                }
                if (inputsRevivals >= MAX_INPUTS_REVIVALS) {
                    Log.w(tag, "comandi degli occhiali inattivi: già riagganciati $inputsRevivals volte, lascio stare")
                    detachInputs(s)
                    return@withLock
                }
                inputsRevivals++
                Log.i(tag, "comandi degli occhiali inattivi senza errore: li riaggancio (${inputsRevivals}/$MAX_INPUTS_REVIVALS)")
                detachInputs(s)
                ensureInputs(s)
            }
        }
    }

    private fun detachInputs(s: DeviceSession) {
        inputsJobs.forEach { it.cancel() }
        inputsJobs = emptyList()
        if (inputsCap != null) {
            inputsCap = null
            try {
                s.removeInputs().fold(
                    onSuccess = {},
                    onFailure = { e, _ -> Log.w(tag, "removeInputs: ${e.name} ${e.description}") },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "removeInputs: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        if (_inputs.value != InputsStatus.FAILED) _inputs.value = InputsStatus.OFF
    }

    private fun inputsFailed(name: String) {
        _inputsError.value = GlassesErrors.inputs(name)
        _inputs.value = InputsStatus.FAILED
    }

    private fun InputEvent.toGlassesInput(): GlassesInput {
        val src = source.name
        val t = timestampMs
        return when (this) {
            is InputEvent.Nav -> GlassesInput.Nav(
                when (direction) {
                    NavDirection.UP -> GlassesInput.Direction.UP
                    NavDirection.DOWN -> GlassesInput.Direction.DOWN
                    NavDirection.LEFT -> GlassesInput.Direction.LEFT
                    NavDirection.RIGHT -> GlassesInput.Direction.RIGHT
                },
                src, t,
            )
            is InputEvent.Select -> GlassesInput.Select(src, t)
            is InputEvent.Back -> GlassesInput.Back(src, t)
            is InputEvent.Button -> GlassesInput.ActionButton(src, t)
            is InputEvent.Capture -> GlassesInput.Capture(
                when (pressType) {
                    CapturePressType.SHORT_PRESS -> GlassesInput.CapturePress.SHORT_PRESS
                    CapturePressType.HOLD -> GlassesInput.CapturePress.HOLD
                    CapturePressType.DOUBLE_PRESS -> GlassesInput.CapturePress.DOUBLE_PRESS
                },
                src, t,
            )
            is InputEvent.Drag -> GlassesInput.Drag(action.name, x, y, dx, dy, src, t)
        }
    }

    private fun fail(message: String): Boolean {
        _error.value = message
        _status.value = Status.FAILED
        return false
    }

    /**
     * Card a tutto schermo. Sempre almeno un pulsante (fase 0, T8: senza contenuto interattivo non
     * arrivano né Select né Capture): l'azione del tocco singolo, se c'è, con il fuoco iniziale
     * (ActionRole.PRIMARY, senza fuoco serviva uno swipe in giù), poi "Chiudi". Una card senza
     * testo né icona ([LensStatus.blank]) lascia solo i pulsanti. Tipi delle fasi 3 e 4
     * (DESIGN-fase3-4.md, 6.4): immagine del contenuto (FILL, Bitmap scalata a [IMAGE_MAX_SIDE]),
     * lista con scelta e conferma come pulsanti, col fuoco su [LensCard.focus].
     */
    private fun ContentScope.render(card: LensCard) {
        val frame = card.navFrame
        if (card.isNav && frame != null) {
            renderNav(card, frame)
            return
        }
        flexBox(direction = Direction.COLUMN, gap = 12) {
            val hasText = card.title.isNotEmpty() || card.body.isNotEmpty() || card.meta.isNotEmpty() ||
                card.icon != LensIcon.NONE || card.iconKey.isNotEmpty()
            val choices = card.kind == LensCard.Kind.LIST && card.selectable
            if (hasText) {
                flexBox(padding = 24, background = FlexBoxBackground.CARD) {
                    val icon = card.headerIcon()
                    if (card.title.isNotEmpty() || icon != null) {
                        flexBox(direction = Direction.ROW, gap = 12, crossAlignment = Alignment.CENTER) {
                            icon?.let { icon(it) }
                            if (card.title.isNotEmpty()) text(card.title, style = TextStyle.HEADING)
                        }
                    }
                    // image(uri, bitmap, sizePreset, ...): esattamente uno tra uri e bitmap (DAT 1.1.1, javap)
                    card.imageJpeg?.let { bitmapOf(it) }?.let { image(null, it, ImageSize.FILL) }
                    if (card.body.isNotEmpty() && !choices) text(card.body, style = TextStyle.BODY)
                    if (card.meta.isNotEmpty()) text(card.meta, style = TextStyle.META, color = TextColor.SECONDARY)
                }
            }
            if (choices) {
                flexBox(direction = Direction.COLUMN, gap = 8) {
                    card.items.forEachIndexed { i, voce ->
                        val tap = { onItemTapped?.invoke(card, i); Unit }
                        val icona = card.itemIcons.getOrNull(i)?.let { homeIcon(it) }
                        if (i == card.focus) {
                            button(voce, style = ButtonStyle.PRIMARY, iconName = icona, onClick = tap, actionRole = ActionRole.PRIMARY)
                        } else {
                            val stile = if (card.itemOff.getOrNull(i) == true) ButtonStyle.OUTLINE else ButtonStyle.SECONDARY
                            button(voce, style = stile, iconName = icona, onClick = tap)
                        }
                    }
                }
            }
            val close = LensStatus.closeLabelOf(card)
            buttonGroup {
                when {
                    card.kind == LensCard.Kind.CONFIRM -> {
                        val no = { onConfirmTapped?.invoke(card, false); Unit }
                        val yes = { onConfirmTapped?.invoke(card, true); Unit }
                        // "Conferma" per le conferme dell'hub, "Ferma" per la domanda della navigazione, "Chiudi" per il menu Casa
                        val yesLabel = card.actionLabel.ifEmpty { "Conferma" }
                        if (card.focus == ConfirmFocus.CONFIRM) {
                            button("Annulla", style = ButtonStyle.SECONDARY, iconName = IconName.X, onClick = no)
                            button(yesLabel, style = ButtonStyle.PRIMARY, iconName = IconName.CHECKMARK, onClick = yes, actionRole = ActionRole.PRIMARY)
                        } else {
                            button("Annulla", style = ButtonStyle.PRIMARY, iconName = IconName.X, onClick = no, actionRole = ActionRole.PRIMARY)
                            button(yesLabel, style = ButtonStyle.SECONDARY, iconName = IconName.CHECKMARK, onClick = yes)
                        }
                    }
                    choices -> {
                        val icona = if (card.backLabel) IconName.ARROW_LEFT else IconName.X
                        // Menu Casa: anche il tasto in fondo prende il fuoco
                        if (card.focus == card.items.size) {
                            button(close, style = ButtonStyle.PRIMARY, iconName = icona,
                                onClick = { onCloseTapped?.invoke(card) }, actionRole = ActionRole.PRIMARY)
                        } else {
                            button(close, style = ButtonStyle.SECONDARY, iconName = icona, onClick = { onCloseTapped?.invoke(card) })
                        }
                    }
                    card.actionLabel.isNotEmpty() -> {
                        button(
                            card.actionLabel,
                            style = ButtonStyle.PRIMARY,
                            iconName = card.actionIconName(),
                            onClick = { onActionTapped?.invoke() },
                            actionRole = ActionRole.PRIMARY,
                        )
                        button(close, style = ButtonStyle.SECONDARY, iconName = IconName.X, onClick = { onCloseTapped?.invoke(card) })
                    }
                    else -> button(
                        close,
                        style = ButtonStyle.SECONDARY,
                        iconName = IconName.X,
                        onClick = { onCloseTapped?.invoke(card) },
                        actionRole = ActionRole.PRIMARY,
                    )
                }
            }
        }
    }

    /**
     * Card di navigazione (DESIGN-navigazione.md 1.4): la bitmap del fotogramma (opaca, già 600x600
     * o 600x150) va al DAT così com'è, senza [FlexBoxBackground.CARD], padding, scala a
     * [IMAGE_MAX_SIDE] né [bitmapOf] (sarebbero una codifica e una decodifica a ogni secondo). Il
     * DAT la comprime da sé (JPEG 85 se opaca).
     *  - [LensCard.Kind.NAV]: la mappa a tutto schermo. Con [navButton] sotto c'è "Nascondi" (il
     *    contenuto interattivo sicuro, T8): con i comandi degli occhiali accesi il suo onClick non
     *    scatta mai e il pinch arriva come Select, che GlassesLink tratta come "nascondi" (P1 del
     *    15/12). Senza, la sola immagine in una flexBox con onClick (prova da fare in P2).
     *  - [LensCard.Kind.NAV_STRIP]: la banda in alto, sotto titolo (stato), testo e meta della live e
 *    i suoi tasti.
 *  La mappa con il tasto arriva già alta 520 (NavFrameMode.FULL_BUTTON): immagine più tasto nei 600 px.
 *  Nei tratti dritti la mappa piccola (NavFrameMode.BAND, BAND_BUTTON) ha la stessa misura, con
 *  il disegno nei primi 300 px e nero sotto (trasparente sul display additivo): la colonna non
 *  cambia e il tasto non si sposta quando la mappa si allarga o si stringe.
     */
    private fun ContentScope.renderNav(card: LensCard, frame: Bitmap) {
        val close = LensStatus.closeLabelOf(card)
        if (card.kind == LensCard.Kind.NAV) {
            if (navButton()) {
                flexBox(direction = Direction.COLUMN, gap = 0, padding = 0) {
                    image(null, frame, ImageSize.FILL)
                    buttonGroup {
                        button(close, style = ButtonStyle.SECONDARY, iconName = IconName.X,
                            onClick = { onCloseTapped?.invoke(card) }, actionRole = ActionRole.PRIMARY)
                    }
                }
            } else {
                flexBox(direction = Direction.COLUMN, gap = 0, padding = 0, onClick = { onActionTapped?.invoke() }) {
                    image(null, frame, ImageSize.FILL)
                }
            }
            return
        }
        flexBox(direction = Direction.COLUMN, gap = 12, padding = 0) {
            image(null, frame, ImageSize.FILL)
            // Stato della live (in ascolto, microfono spento): come titolo piccolo sopra il testo
            if (card.title.isNotEmpty()) text(card.title, style = TextStyle.META, color = TextColor.SECONDARY)
            if (card.body.isNotEmpty()) text(card.body, style = TextStyle.BODY)
            if (card.meta.isNotEmpty()) text(card.meta, style = TextStyle.META, color = TextColor.SECONDARY)
            buttonGroup {
                if (card.actionLabel.isNotEmpty()) {
                    button(
                        card.actionLabel,
                        style = ButtonStyle.PRIMARY,
                        iconName = card.actionIconName(),
                        onClick = { onActionTapped?.invoke() },
                        actionRole = ActionRole.PRIMARY,
                    )
                    button(close, style = ButtonStyle.SECONDARY, iconName = IconName.X, onClick = { onCloseTapped?.invoke(card) })
                } else {
                    button(close, style = ButtonStyle.SECONDARY, iconName = IconName.X,
                        onClick = { onCloseTapped?.invoke(card) }, actionRole = ActionRole.PRIMARY)
                }
            }
        }
    }

    /** Ultima immagine decodificata (stessi byte = stessa Bitmap: la card si ridisegna spesso). */
    @Volatile private var lastImage: Pair<ByteArray, Bitmap?>? = null

    /** JPEG o PNG del contenuto in Bitmap, lato lungo al più [IMAGE_MAX_SIDE]; null = non decodificabile. */
    private fun bitmapOf(bytes: ByteArray): Bitmap? {
        lastImage?.let { (b, bmp) -> if (b === bytes) return bmp }
        val bmp = try {
            // Prima solo le dimensioni: una PNG di 256 KB può valere 10000x10000 (400 MB di ARGB), e
            // un OutOfMemoryError farebbe cadere il service con la live (review 13/12)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val sample = CameraFrames.sampleSize(bounds.outWidth, bounds.outHeight, IMAGE_MAX_SIDE, IMAGE_MAX_SOURCE_SIDE)
            if (sample == null) {
                Log.w(tag, "immagine della card rifiutata: ${bounds.outWidth}x${bounds.outHeight}")
                null
            } else {
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.let { src ->
                    val (w, h) = CameraFrames.scaledSize(src.width, src.height, IMAGE_MAX_SIDE)
                    if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "immagine della card non decodificata: ${e.javaClass.simpleName} ${e.message}")
            null
        } catch (e: OutOfMemoryError) {
            Log.w(tag, "immagine della card troppo grande in memoria")
            null
        }
        lastImage = bytes to bmp
        return bmp
    }

    /** Icona dell'intestazione: quella del contenuto ([LensCard.iconKey]) o quella di stato. */
    private fun LensCard.headerIcon(): IconName? {
        if (iconKey.isNotEmpty()) {
            LensContent.ICONS[iconKey]?.let { n -> runCatching { IconName.valueOf(n) }.getOrNull() }?.let { return it }
            if (HomeCards.isHome(tag)) homeIcon(iconKey)?.let { return it }
        }
        return icon.iconName()
    }

    /** Icona del menu Casa dal nome di `IconName` ([HomeIcons], [HomeCards]). */
    private fun homeIcon(name: String): IconName? = runCatching { IconName.valueOf(name) }.getOrNull()

    private fun LensCard.actionIconName(): IconName = when (actionLabel) {
        LensStatus.ACTION_MUTE -> IconName.SPEECH_BUBBLE_OFF
        LensStatus.ACTION_UNMUTE -> IconName.SPEECH_BUBBLE
        LensStatus.ACTION_STOP -> IconName.TWO_LINES_PARALLEL
        else -> IconName.CHECKMARK
    }

    private fun LensIcon.iconName(): IconName? = when (this) {
        LensIcon.NONE -> null
        LensIcon.READY -> IconName.SMART_GLASSES
        LensIcon.LISTENING -> IconName.THREE_DOT_SPEECH_BUBBLE
        LensIcon.THINKING -> IconName.STAR_CIRCLE_TRIANGLE_AI
        LensIcon.SPEAKING -> IconName.SPEAKER_WITH_TWO_ARCS
        LensIcon.LIVE -> IconName.FOUR_ARCS_UP_FILLED
        LensIcon.MUTED -> IconName.SPEECH_BUBBLE_OFF
        LensIcon.CAMERA -> IconName.EYE
        LensIcon.ERROR -> IconName.EXCLAMATION_TRIANGLE
        LensIcon.CHECK -> IconName.CHECKMARK_CIRCLE
    }

    companion object {
        const val SESSION_START_TIMEOUT_MS = 30_000L
        const val DISPLAY_START_TIMEOUT_MS = 20_000L
        const val RESUME_TIMEOUT_MS = 5_000L
        /** Finestra del riaggancio automatico: copre piega e riapertura (~15 s) con margine. */
        const val RECONNECT_WINDOW_MS = 90_000L
        const val RECONNECT_FIRST_DELAY_MS = 2_000L
        const val RECONNECT_MAX_DELAY_MS = 15_000L
        /**
         * Dopo uno STOPPED si aspetta lo stato della cerniera prima di decidere (vedi
         * [checkWearerEnd]). Fase 0: nelle quattro pieghe a 1,5 s c'era già CLOSED (margine 572 ms).
         */
        const val WEARER_CHECK_DELAY_MS = 1_500L
        const val INPUTS_REVIVE_DELAY_MS = 1_000L
        const val MAX_INPUTS_REVIVALS = 2
        /** Riaperture della sessione per comandi guasti (pausa con la lente accesa) fino alla prossima chiusura. */
        const val MAX_SESSION_REVIVALS = 2
        /** Lato lungo dell'immagine di un contenuto sulla lente (600x600). */
        const val IMAGE_MAX_SIDE = 320
        /** Lato massimo dell'immagine di partenza, come in glasses-remote e nell'orchestrator. */
        const val IMAGE_MAX_SOURCE_SIDE = 4096

        /**
         * Touchpad, Neural Band (Nav e Select) e tasto di cattura. Non il trascinamento della band
         * (non serve: il pinch dà Select anche senza) né il tasto azione (non ha mai dato eventi in
         * fase 0): chiedere una sorgente la toglie al sistema (doc inputs, "Choose which sources to
         * capture"; BirdSpotter). Confermate da T8: CAPTURE_BUTTON (un evento per gesto),
         * NEURAL_BAND (Nav nelle quattro direzioni, Select col pinch).
         */
        private val INPUT_SOURCES = setOf(InputSource.CAPTOUCH, InputSource.NEURAL_BAND, InputSource.CAPTURE_BUTTON)
    }
}
