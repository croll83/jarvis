package com.jarvis.voice.glasses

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
import com.meta.wearable.dat.display.views.Alignment
import com.meta.wearable.dat.display.views.ButtonStyle
import com.meta.wearable.dat.display.views.ContentScope
import com.meta.wearable.dat.display.views.Direction
import com.meta.wearable.dat.display.views.FlexBoxBackground
import com.meta.wearable.dat.display.views.IconName
import com.meta.wearable.dat.display.views.TextColor
import com.meta.wearable.dat.display.views.TextStyle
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
 *  - sessione: start(), attesa di STARTED; PAUSED (tap singolo sul touchpad) si riprende con
 *    resume() senza ricrearla; una sessione STOPPED non riparte, se ne crea una nuova;
 *  - lente: parte in STOPPED e passa a STARTING solo dopo il ritorno di addDisplay, quindi
 *    STOPPED vale come "fallita" solo dopo essere uscita da STOPPED (hasStarted dell'esempio);
 *  - una lente ferma resta agganciata: removeDisplay prima di un nuovo addDisplay, altrimenti
 *    CAPABILITY_ALREADY_ADDED.
 * Se la sessione cade mentre serve ancora (occhiali piegati e riaperti, scollegati, un'altra app)
 * si riaggancia da sola appena gli occhiali sono di nuovo collegati e aperti, per [RECONNECT_WINDOW_MS].
 *
 * Le sessioni si aprono quando servono e si chiudono subito dopo ([close]): mentre è aperta, il
 * Display è in uso esclusivo e il touchpad mette in pausa invece di servire Meta AI.
 *
 * La lente da sola non si spegne mai (fase 0, T2/T2b): chi la usa la spegne con [close] oppure,
 * se un'altra capability (fotocamera, HFP) usa ancora la sessione, con [releaseDisplay], che toglie
 * solo il Display (stato [Status.LENS_OFF]); [open] la riaccende (addDisplay misurato in 52 ms) e,
 * se la lente non riparte sulla sessione già aperta, riapre da zero. Chi decide quando è
 * [LensAutoOff] con [LensPolicy].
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

    /** Tasto "Chiudi" della card toccato sulla lente (touchpad o Neural Band). */
    @Volatile var onCloseTapped: (() -> Unit)? = null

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

    /** Apre (o riprende) sessione e lente. true = pronta per [show]. */
    suspend fun open(): Boolean = mutex.withLock {
        displayWanted = true
        openLocked()
    }

    /** Senza [displayWanted] (riaggancio a lente spenta) riapre solo la sessione: true = sessione pronta. */
    private suspend fun openLocked(): Boolean {
        wanted = true
        if (!GlassesSdk.initialized.value) return fail("Il DAT non è inizializzato: completa la configurazione degli occhiali.")
        if (GlassesSdk.registration.value != Registration.REGISTERED) {
            return fail("Jarvis non è registrata in Meta AI: completa la configurazione degli occhiali.")
        }
        val before = session
        val s = ensureSession() ?: return false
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
        // Stato ed errori raccolti PRIMA di start(), come negli esempi
        sessionJobs = listOf(
            scope.launch { s.state.collect { onSessionState(s, it) } },
            scope.launch {
                s.errors.collect { e ->
                    Log.w(tag, "errore di sessione ${e.name}: ${e.description}")
                    _error.value = GlassesErrors.session(e.name)
                    if (GlassesErrors.isTerminal(e.name)) wanted = false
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
                    Log.w(tag, "lente $st mentre serviva: riaggancio")
                    // display resta impostato: la lente ferma è ancora agganciata e ensureDisplay
                    // deve toglierla (removeDisplay) prima del nuovo addDisplay, altrimenti
                    // CAPABILITY_ALREADY_ADDED a ogni tentativo. show() non invia: lo stato non è READY.
                    scheduleReconnect()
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
            DeviceSessionState.PAUSED -> _status.value = Status.PAUSED
            DeviceSessionState.STARTED ->
                if (_status.value == Status.PAUSED) _status.value = when {
                    display != null -> Status.READY
                    !displayWanted -> Status.LENS_OFF
                    else -> Status.OPENING
                }
            DeviceSessionState.STOPPED -> if (wanted && _status.value != Status.OPENING) {
                // Occhiali piegati, scollegati, tap prolungato, un'altra app: la sessione non riparte
                scheduleReconnect()
            } else if (!wanted) {
                _status.value = if (_error.value != null) Status.FAILED else Status.CLOSED
            }
            else -> {}
        }
    }

    /**
     * Riaggancio dopo una caduta: aspetta occhiali collegati e non piegati (riaprirli richiede
     * ~15 s, misura MyPOV), poi riapre con attesa crescente e rimanda l'ultima card.
     */
    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        _status.value = Status.RECONNECTING
        reconnectJob = scope.launch {
            val deadline = SystemClock.elapsedRealtime() + RECONNECT_WINDOW_MS
            var backoff = RECONNECT_FIRST_DELAY_MS
            while (wanted && SystemClock.elapsedRealtime() < deadline) {
                withTimeoutOrNull(deadline - SystemClock.elapsedRealtime()) {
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
        val result = try {
            d.sendContent { render(card) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "sendContent: ${e.javaClass.simpleName} ${e.message}")
            return false
        }
        return result.fold(
            onSuccess = { it },
            onFailure = { e, _ ->
                Log.w(tag, "sendContent: ${e.name} ${e.description}")
                _error.value = GlassesErrors.display(e.name)
                false
            },
        )
    }

    /**
     * Chiude lente e sessione e ferma il riaggancio. Idempotente. Dopo un errore lo stato resta
     * [Status.FAILED] (senza sessione), così l'errore resta visibile fino alla prossima apertura.
     */
    fun close() {
        wanted = false
        displayWanted = false
        reconnectJob?.cancel()
        reconnectJob = null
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
        runCatching { if (display != null) s.removeDisplay() }
        displayJob?.cancel(); displayJob = null
        display = null
        displayState = null
        session = null   // prima di stop(): lo STOPPED che segue non è più di questa sessione
        runCatching { s.stop() }
        sessionJobs.forEach { it.cancel() }
        sessionJobs = emptyList()
    }

    private fun fail(message: String): Boolean {
        _error.value = message
        _status.value = Status.FAILED
        return false
    }

    private fun ContentScope.render(card: LensCard) {
        flexBox(direction = Direction.COLUMN, gap = 12) {
            flexBox(padding = 24, background = FlexBoxBackground.CARD) {
                flexBox(direction = Direction.ROW, gap = 12, crossAlignment = Alignment.CENTER) {
                    card.icon.iconName()?.let { icon(it) }
                    text(card.title, style = TextStyle.HEADING)
                }
                if (card.body.isNotEmpty()) text(card.body, style = TextStyle.BODY)
                if (card.meta.isNotEmpty()) text(card.meta, style = TextStyle.META, color = TextColor.SECONDARY)
            }
            if (card.closeLabel.isNotEmpty()) {
                buttonGroup {
                    button(
                        card.closeLabel,
                        style = ButtonStyle.SECONDARY,
                        iconName = IconName.X,
                        onClick = { onCloseTapped?.invoke() },
                    )
                }
            }
        }
    }

    private fun LensIcon.iconName(): IconName? = when (this) {
        LensIcon.NONE -> null
        LensIcon.READY -> IconName.SMART_GLASSES
        LensIcon.LISTENING -> IconName.THREE_DOT_SPEECH_BUBBLE
        LensIcon.THINKING -> IconName.STAR_CIRCLE_TRIANGLE_AI
        LensIcon.SPEAKING -> IconName.SPEAKER_WITH_TWO_ARCS
        LensIcon.LIVE -> IconName.FOUR_ARCS_UP_FILLED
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
    }
}
