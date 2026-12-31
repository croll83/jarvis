package com.jarvis.voice.mobile.glasses.nav

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Navigator del Navigation SDK visto dal motore ([NavEngineCore]): solo le chiamate che servono,
 * con i tipi nostri. Implementazione vera in [GoogleNavEngine], finta nei test JVM. Tutti i metodi
 * dal thread del motore; possono lanciare RuntimeException come l'SDK.
 */
interface NavSdk {
    /** Una volta per navigator (notifiche a comparsa spente, versione nel log). */
    fun configure()
    /** `setDestination` con il modo; [onResult] col nome di `RouteStatus`, da qualsiasi thread. */
    fun setDestination(destination: NavDestination, mode: NavTravelMode, onResult: (String) -> Unit)
    /** `registerServiceForNavUpdates` con [NavUpdatesService]. true = registrato. */
    fun registerNavUpdates(): Boolean
    fun unregisterNavUpdates()
    fun startGuidance()
    fun stopGuidance()
    fun clearDestinations()
    fun isGuidanceRunning(): Boolean
    fun simulatorSetUserLocation(point: GeoPoint)
    fun simulatorUnsetUserLocation()
    fun simulateAlongRoute(speedMultiplier: Float)
    /** Tutto il percorso dai segmenti dell'SDK. */
    fun routePoints(): List<GeoPoint>
    /** Percorso già fatto. */
    fun traveledPoints(): List<GeoPoint>
    /** Arrivo, ricalcolo, cambio di percorso e traffico verso [l]. */
    fun addListeners(l: NavSdkListener)
    fun removeListeners(l: NavSdkListener)
    /** Voce del navigatore ([NavAudioPolicy]). */
    fun applyVoice(v: NavVoiceSettings)
}

/** Eventi del navigator (thread qualsiasi). */
interface NavSdkListener {
    fun onArrival(finalDestination: Boolean)
    fun onRerouting()
    fun onRouteChanged()
    fun onTrafficUpdated()
}

/** Voce della navigazione in corso ([NavAudioPolicy]). */
interface NavVoice {
    fun stop()
    fun refresh()
}

/**
 * Tutto quello che non è il navigator: chiave e termini, permesso, servizio in primo piano, voce,
 * metriche, posizione agganciata, ricordo della navigazione per "Navigazione interrotta".
 */
interface NavPlatform {
    fun hasApiKey(): Boolean
    fun termsAccepted(): Boolean
    fun hasLocationPermission(): Boolean
    /** `setApiKey` una volta, prima di `getNavigator`. false = chiave assente. */
    fun ensureKey(): Boolean
    /** `getNavigator`: [onReady] o [onError] (codice dell'SDK), da qualsiasi thread. */
    fun obtainNavigator(onReady: (NavSdk) -> Unit, onError: (Int) -> Unit)
    /** Il motore sta per chiedere un percorso: servizio in primo piano col tipo location. */
    fun onNavigationStarting()
    /** Destinazione dei NavInfo ([NavUpdatesService.sink]); null = nessuna. */
    fun setNavInfoSink(sink: ((NavInfoSnapshot) -> Unit)?)
    /** Posizione agganciata alla strada verso [listener] (thread qualsiasi). false = non disponibile. */
    fun startLocation(listener: (NavFix) -> Unit): Boolean
    fun stopLocation()
    /** Voce della guida appena partita; [apply] porta le impostazioni al navigator. */
    fun startVoice(mode: NavTravelMode, apply: (NavVoiceSettings) -> Unit): NavVoice?
    fun metricsStart(voice: NavVoice?)
    fun metricsStop()
    fun metricsNavInfo()
    /** Navigazione reale in corso, per "Navigazione interrotta" (JSON di [NavResume]). */
    var resumeJson: String?
}

/**
 * Esecuzione sul thread del motore (il principale sul telefono, virtuale nei test). I compiti
 * ritardati hanno un token per toglierli; [cancelDelayed] li toglie tutti.
 */
interface NavPoster {
    fun isEngineThread(): Boolean
    fun post(block: () -> Unit)
    fun postDelayed(delayMs: Long, block: () -> Unit): Any
    fun cancel(token: Any)
    fun cancelDelayed()
    /** Compiti ritardati ancora in attesa (contatori del log, test). */
    fun pendingDelayed(): Int
}

/**
 * Logica del motore della navigazione (DESIGN-navigazione.md 1.2 e sezione 10), senza Android né
 * SDK: [GoogleNavEngine] le dà il navigator vero, i test JVM uno finto. Ogni avvio ha una
 * generazione ([navId]): le callback di un avvio sostituito o fermato (percorso, NavInfo, arrivo,
 * ricalcolo, posizione) non toccano più lo stato. Un avvio da una navigazione in corso (guida,
 * arrivo, errore) passa direttamente a [NavState.Routing] senza Idle: chi legge lo stato riconosce
 * la navigazione nuova da [navId], non dall'Idle (P1 bis del 15/12: la pulizia della lente fra due
 * navigazioni non partiva).
 *
 * Privacy dei log: mai coordinate né nomi di destinazione o di vie.
 */
class NavEngineCore(
    private val platform: NavPlatform,
    private val poster: NavPoster,
    private val clock: () -> Long,
    private val epochClock: () -> Long = System::currentTimeMillis,
) {

    private val _state = MutableStateFlow<NavState>(NavState.Idle)
    val state: StateFlow<NavState> = _state.asStateFlow()

    private val _location = MutableStateFlow<NavFix?>(null)
    val location: StateFlow<NavFix?> = _location.asStateFlow()

    private val _navId = MutableStateFlow(0L)
    /** Cresce a ogni avvio ([start]): identifica la navigazione in corso. */
    val navId: StateFlow<Long> = _navId.asStateFlow()

    /** Avvio corrente: la destinazione, il modo, la simulazione se c'è. */
    private data class Session(val destination: NavDestination, val mode: NavTravelMode, val simulation: NavSimulation?) {
        val label: String get() = destination.label
    }

    private var navigator: NavSdk? = null
    @Volatile private var gen = 0
    private var session: Session? = null
    private var retryAttempt = 0
    private var listening = false
    private var registered = false
    private var guiding = false
    private var simulating = false
    private var locating = false
    private var startedAtMs = 0L
    private var routeVersion = 0
    private var fullRoute: List<GeoPoint> = emptyList()
    private var routeHint = 0
    private var route: NavRoute? = null
    private var voice: NavVoice? = null
    private var metrics = false
    private var guidanceOffTicks = 0
    private var stoppedSeen = false
    private var canceledRetried = false
    private var routeTickToken: Any? = null
    @Volatile private var arrivalExtendedUntil = 0L

    // ── avvio e fine ──────────────────────────────────────────────────────

    fun start(destination: NavDestination, travelMode: NavTravelMode) =
        onEngine { begin(Session(destination, travelMode, null)) }

    fun startSimulated(simulation: NavSimulation) =
        onEngine { begin(Session(simulation.destination, simulation.travelMode, simulation)) }

    fun stop() = onEngine {
        val was = _state.value
        gen++
        session = null
        clearResume()
        teardown()
        _state.value = NavState.Idle
        if (was !is NavState.Idle) NavLog.i(TAG, "navigazione fermata")
    }

    fun extendArrival(untilMs: Long) {
        if (untilMs > arrivalExtendedUntil) arrivalExtendedUntil = untilMs
    }

    fun refreshVoice() = onEngine { voice?.refresh() }

    /** Vedi [NavEngine.computing]. Dal thread del motore. */
    fun computing(): NavComputing? =
        session?.takeIf { _state.value is NavState.Routing && it.simulation == null }?.let { NavComputing(it.destination, it.mode) }

    fun interrupted(): NavResumeRecord? {
        if (_state.value !is NavState.Idle) return null
        val r = NavResume.parse(platform.resumeJson) ?: return null
        if (!NavResume.fresh(r, epochClock())) {
            clearResume()
            return null
        }
        return r
    }

    fun dismissInterrupted() = clearResume()

    /**
     * Contatori per il log della navigazione (0.7.3): ascoltatori, servizio dei NavInfo, guida,
     * simulatore, posizione, voce, metriche, compiti ritardati. A navigazione finita devono essere
     * tutti a zero; se crescono da una navigazione all'altra c'è una perdita.
     */
    fun debugCounters(): String =
        "motore#${_navId.value} ascoltatori=${if (listening) 4 else 0} navinfo=${registered.b()} guida=${guiding.b()} " +
            "simulatore=${simulating.b()} posizione=${locating.b()} voce=${(voice != null).b()} metriche=${metrics.b()} " +
            "timer=${poster.pendingDelayed()}"

    /** Per i test: niente di acceso (dopo stop, arrivo chiuso, errore). */
    internal val idleClean: Boolean
        get() = !listening && !registered && !guiding && !simulating && !locating && voice == null && !metrics &&
            poster.pendingDelayed() == 0

    private fun begin(s: Session) {
        val g = ++gen
        teardown()
        // Navigazione nuova prima di tutto il resto: chi legge lo stato la riconosce anche se dalla
        // guida si passa al calcolo senza Idle
        _navId.value = _navId.value + 1
        session = s
        retryAttempt = 0
        canceledRetried = false
        if (!platform.hasApiKey()) return fail(NavError.MISSING_KEY, NavKeys.MISSING_KEY_MESSAGE)
        if (!platform.termsAccepted()) return fail(NavError.TERMS_NOT_ACCEPTED, "Termini di Google da accettare nelle impostazioni della navigazione")
        if (!platform.hasLocationPermission()) return fail(NavError.LOCATION_PERMISSION, "Permesso di posizione precisa mancante")
        _state.value = NavState.Routing(s.label, s.mode, simulated = s.simulation != null)
        // Navigazione reale: si ricorda per "Navigazione interrotta" se il processo muore (1.8)
        if (s.simulation == null) saveResume(s) else clearResume()
        // Calcolo del percorso senza risposta (rete appesa senza NETWORK_ERROR): non resta per sempre
        poster.postDelayed(NavGuidance.ROUTING_TIMEOUT_MS) {
            if (g == gen && _state.value is NavState.Routing) {
                Log.w(TAG, "percorso non calcolato in ${NavGuidance.ROUTING_TIMEOUT_MS / 1000} s")
                fail(NavError.NETWORK, "Percorso non calcolato: rete lenta o assente")
            }
        }
        NavLog.i(TAG, "navigazione #${_navId.value} avviata: modo ${s.mode.name.lowercase()}" +
            (s.simulation?.let { ", simulata x${it.speedMultiplier}" } ?: "") +
            ", destinazione ${if (s.destination is NavDestination.Place) "place id" else "coordinate"}")
        runCatching { platform.onNavigationStarting() }
            .onFailure { Log.w(TAG, "servizio in primo piano non preparato: ${it.javaClass.simpleName}") }
        obtainNavigator(g, s)
    }

    private fun obtainNavigator(g: Int, s: Session) {
        if (g != gen) return
        navigator?.let { return onNavigator(g, s, it) }
        if (!platform.ensureKey()) return fail(NavError.MISSING_KEY, NavKeys.MISSING_KEY_MESSAGE)
        try {
            platform.obtainNavigator(
                onReady = { n ->
                    poster.post {
                        if (navigator == null) {
                            navigator = n
                            runCatching { n.configure() }
                        }
                        if (g == gen) onNavigator(g, s, navigator!!)
                    }
                },
                onError = { code -> poster.post { if (g == gen) onNavigatorError(g, s, code) } },
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "getNavigator: ${e.javaClass.simpleName}")
            fail(NavError.SDK, "Navigatore non disponibile")
        }
    }

    private fun onNavigatorError(g: Int, s: Session, code: Int) {
        val f = NavGuidance.navigatorError(code, platform.termsAccepted())
        if (f.retry) {
            val delay = NavGuidance.retryDelay(retryAttempt)
            if (delay != null) {
                retryAttempt++
                Log.w(TAG, "navigatore: errore $code, nuovo tentativo $retryAttempt fra $delay ms")
                poster.postDelayed(delay) { obtainNavigator(g, s) }
                return
            }
            Log.w(TAG, "navigatore: errore $code, tentativi finiti")
            return fail(NavError.NETWORK, "Rete non disponibile per la navigazione")
        }
        Log.w(TAG, "navigatore: errore $code (${f.error})")
        fail(f.error, f.message)
    }

    private fun onNavigator(g: Int, s: Session, n: NavSdk) {
        if (g != gen) return
        addListeners(n)
        s.simulation?.let { sim ->
            runCatching { n.simulatorSetUserLocation(sim.origin); simulating = true }
                .onFailure { Log.w(TAG, "simulatore: posizione iniziale non impostata: ${it.javaClass.simpleName}") }
        }
        try {
            n.setDestination(s.destination, s.mode) { status -> poster.post { if (g == gen) onRoute(g, s, n, status) } }
        } catch (e: IllegalArgumentException) {
            fail(NavError.NO_ROUTE, "Destinazione non valida")
        } catch (e: RuntimeException) {
            Log.w(TAG, "setDestination: ${e.javaClass.simpleName}")
            fail(NavError.SDK, "Percorso non richiesto")
        }
    }

    private fun onRoute(g: Int, s: Session, n: NavSdk, status: String) {
        if (status == ROUTE_CANCELED) {
            // Annullato senza un avvio nostro più nuovo (la generazione è ancora questa): una volta
            // si richiede, poi errore. Prima restava "calcolo" fino ai 90 s del timeout (0.7.3)
            if (!canceledRetried) {
                canceledRetried = true
                NavLog.i(TAG, "percorso annullato senza una richiesta più nuova: lo richiedo")
                onNavigator(g, s, n)
            } else {
                Log.w(TAG, "percorso annullato due volte")
                fail(NavError.SDK, "Percorso annullato dal navigatore")
            }
            return
        }
        NavGuidance.routeStatus(status)?.let { f ->
            Log.w(TAG, "percorso: $status")
            return fail(f.error, f.message)
        }
        // Flusso turn-by-turn: il sink prima della registrazione, così il primo NavInfo non si perde
        platform.setNavInfoSink { snap -> poster.post { onNavInfo(g, snap) } }
        registered = runCatching { n.registerNavUpdates() }.getOrDefault(false)
        if (!registered) Log.w(TAG, "servizio dei NavInfo non registrato: la lente non avrà le manovre")
        voice = runCatching { platform.startVoice(s.mode) { v -> runCatching { n.applyVoice(v) } } }.getOrNull()
        try {
            n.startGuidance()
            guiding = true
        } catch (e: RuntimeException) {
            Log.w(TAG, "startGuidance: ${e.javaClass.simpleName}")
            return fail(NavError.SDK, "Guida non avviata")
        }
        s.simulation?.let { sim ->
            runCatching { n.simulateAlongRoute(sim.speedMultiplier); simulating = true }
                .onFailure { Log.w(TAG, "simulatore non avviato: ${it.javaClass.simpleName}") }
        }
        startedAtMs = clock()
        startLocation(g)
        refreshRoute(n)
        _state.value = NavGuidance.guidingStarted(_state.value, startedAtMs, route)
        platform.metricsStart(voice)
        metrics = true
        scheduleRouteTick()
        NavLog.i(TAG, "guida avviata: ${fullRoute.size} punti di percorso, servizio NavInfo ${if (registered) "registrato" else "assente"}")
    }

    // ── durante la guida ──────────────────────────────────────────────────

    private fun onNavInfo(g: Int, snap: NavInfoSnapshot) {
        if (g != gen) return
        platform.metricsNavInfo()
        val prev = _state.value
        val next = NavGuidance.onNavInfo(prev, snap, clock(), epochClock(), startedAtMs, route)
        if (snap.navState == NavGuidance.SDK_STOPPED && prev is NavState.Guiding) {
            if (!stoppedSeen) NavLog.i(TAG, "NavInfo: guida STOPPED secondo l'SDK")
            stoppedSeen = true
        } else {
            stoppedSeen = false
        }
        if (next === prev) return
        val p = prev as? NavState.Guiding
        val nx = next as? NavState.Guiding
        if (nx != null && (p == null || p.step?.stepNumber != nx.step?.stepNumber || p.rerouting != nx.rerouting)) {
            NavLog.i(TAG, "passo ${nx.step?.stepNumber ?: "-"}: ${nx.step?.maneuver ?: "-"} " +
                "fra ${nx.distanceToStepM ?: "-"} m / ${nx.timeToStepS ?: "-"} s, rimasti ${nx.remainingDistanceM ?: "-"} m" +
                if (nx.rerouting) " (ricalcolo)" else "")
        }
        _state.value = next
        if (snap.routeChanged) {
            routeHint = 0
            navigator?.let(::refreshRoute)
        }
    }

    private fun scheduleRouteTick() {
        routeTickToken = poster.postDelayed(ROUTE_REFRESH_MS) { routeTick() }
    }

    /**
     * Ogni [ROUTE_REFRESH_MS] in guida: percorso riletto e controllo che l'SDK guidi ancora (se
     * `isGuidanceRunning` resta falso per [NavGuidance.GUIDANCE_OFF_TICKS] controlli di fila la
     * navigazione finisce con un errore).
     */
    private fun routeTick() {
        routeTickToken = null
        val n = navigator ?: return
        if (_state.value !is NavState.Guiding) return
        val running = runCatching { n.isGuidanceRunning() }.getOrDefault(true)
        guidanceOffTicks = if (running) 0 else guidanceOffTicks + 1
        if (NavGuidance.guidanceLost(guidanceOffTicks)) {
            Log.w(TAG, "guida fermata dall'SDK da ${guidanceOffTicks * ROUTE_REFRESH_MS / 1000} s: navigazione chiusa")
            fail(NavError.SDK, "Guida interrotta dal navigatore")
            return
        }
        refreshRoute(n)
        scheduleRouteTick()
    }

    private fun refreshRoute(n: NavSdk) {
        runCatching {
            fullRoute = n.routePoints()
            val traveled = n.traveledPoints()
            routeVersion++
            val (remaining, seg) = NavGuidance.remainingAhead(fullRoute, _location.value?.point, routeHint, _location.value?.bearingDeg)
            routeHint = seg
            route = NavRoute(routeVersion, remaining, traveled)
            route?.let { r -> _state.value = NavGuidance.withRoute(_state.value, r) }
        }.onFailure { Log.w(TAG, "percorso non letto: ${it.javaClass.simpleName}") }
    }

    /** Eventi del navigator: la generazione si legge quando arrivano, non quando girano. */
    private val sdkListener = object : NavSdkListener {
        override fun onArrival(finalDestination: Boolean) {
            val g = gen
            poster.post { onArrival(g, finalDestination) }
        }

        override fun onRerouting() {
            val g = gen
            poster.post {
                if (g != gen) return@post
                NavLog.i(TAG, "ricalcolo: fuori percorso")
                (_state.value as? NavState.Guiding)?.let { _state.value = it.copy(rerouting = true) }
            }
        }

        override fun onRouteChanged() {
            val g = gen
            poster.post {
                if (g != gen) return@post
                routeHint = 0
                navigator?.let(::refreshRoute)
            }
        }

        override fun onTrafficUpdated() {
            val g = gen
            poster.post { if (g == gen) navigator?.let(::refreshRoute) }
        }
    }

    private fun onArrival(g: Int, final: Boolean) {
        if (g != gen) return
        val s = session ?: return
        if (!final) return
        if (_state.value is NavState.Arrived) return
        val now = clock()
        NavLog.i(TAG, "arrivati dopo ${(now - startedAtMs) / 1000} s")
        clearResume()
        arrivalExtendedUntil = 0L
        _state.value = NavState.Arrived(s.label, now)
        routeTickToken?.let(poster::cancel)
        routeTickToken = null
        postArrivalEnd(g, now)
    }

    /** Fine dell'arrivo: alla scadenza ([NavGuidance.arrivalEndAt]), che la lente può spostare in avanti. */
    private fun postArrivalEnd(g: Int, arrivedAt: Long) {
        val wait = NavGuidance.arrivalEndAt(arrivedAt, arrivalExtendedUntil) - clock()
        poster.postDelayed(wait.coerceAtLeast(0)) {
            if (g == gen && _state.value is NavState.Arrived && clock() < NavGuidance.arrivalEndAt(arrivedAt, arrivalExtendedUntil)) {
                postArrivalEnd(g, arrivedAt)
            } else if (g == gen && _state.value is NavState.Arrived) {
                gen++
                session = null
                teardown()
                _state.value = NavState.Idle
                NavLog.i(TAG, "arrivo chiuso: navigazione finita dopo ${(clock() - arrivedAt) / 1000} s")
            }
        }
    }

    private fun addListeners(n: NavSdk) {
        if (listening) return
        n.addListeners(sdkListener)
        listening = true
    }

    // ── posizione ─────────────────────────────────────────────────────────

    private fun startLocation(g: Int) {
        if (locating) return
        locating = runCatching {
            platform.startLocation { fix -> poster.post { if (g == gen && _state.value !is NavState.Idle) _location.value = fix } }
        }.onFailure { Log.w(TAG, "posizione agganciata non disponibile: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }

    private fun stopLocation() {
        if (locating) runCatching { platform.stopLocation() }
        locating = false
        _location.value = null
    }

    // ── fine ──────────────────────────────────────────────────────────────

    private fun fail(error: NavError, message: String) {
        // Generazione chiusa (review della 0.7.3, punto 4): un percorso arrivato dopo il timeout del
        // calcolo o dopo un errore dell'SDK non riaccende guida, voce, simulatore e posizione con lo
        // stato in errore
        gen++
        session = null
        // Un errore Marco lo vede (lente, notifica): niente "Navigazione interrotta" dopo
        clearResume()
        teardown()
        _state.value = NavState.Error(error, message)
        Log.w(TAG, "navigazione non disponibile: $error")
    }

    /** Ferma guida, simulatore, servizio, listener, voce e metriche. Lo stato lo decide chi chiama. */
    private fun teardown() {
        poster.cancelDelayed()
        routeTickToken = null
        guidanceOffTicks = 0
        stoppedSeen = false
        platform.setNavInfoSink(null)
        // Chiamate all'SDK sempre (come prima della 0.7.3): costano poco e non lasciano niente acceso
        navigator?.let { n ->
            runCatching { n.unregisterNavUpdates() }
            runCatching { n.simulatorUnsetUserLocation() }
            runCatching { n.stopGuidance() }
            runCatching { n.clearDestinations() }
            if (listening) runCatching { n.removeListeners(sdkListener) }
        }
        registered = false
        simulating = false
        guiding = false
        listening = false
        stopLocation()
        voice?.let { v -> runCatching { v.stop() } }
        voice = null
        if (metrics) runCatching { platform.metricsStop() }
        metrics = false
        route = null
        fullRoute = emptyList()
        routeHint = 0
    }

    private fun saveResume(s: Session) {
        runCatching { platform.resumeJson = NavResume.toJson(NavResumeRecord(s.destination, s.mode, epochClock())) }
            .onFailure { Log.w(TAG, "navigazione non ricordata: ${it.javaClass.simpleName}") }
    }

    private fun clearResume() {
        runCatching { if (platform.resumeJson != null) platform.resumeJson = null }
    }

    private inline fun onEngine(crossinline block: () -> Unit) {
        if (poster.isEngineThread()) block() else poster.post { block() }
    }

    private fun Boolean.b() = if (this) 1 else 0

    companion object {
        const val TAG = "JarvisNavEngine"
        /** Rilettura del percorso fatto e del taglio dalla posizione, in guida. */
        const val ROUTE_REFRESH_MS = 5_000L
        const val ROUTE_CANCELED = "ROUTE_CANCELED"
    }
}
