package com.jarvis.voice.mobile.glasses.nav

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.maps.model.LatLng
import com.google.android.libraries.navigation.ArrivalEvent
import com.google.android.libraries.navigation.AudioGuidanceSettings
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.NavigationUpdatesOptions
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.RoadSnappedLocationProvider
import com.google.android.libraries.navigation.RoutingOptions
import com.google.android.libraries.navigation.SimulationOptions
import com.google.android.libraries.navigation.Waypoint
import com.jarvis.voice.mobile.glasses.DatGlassesBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [NavEngine] sul Navigation SDK 7.9.1 senza mappa a schermo (DESIGN-navigazione.md, 1.2; compiti 3,
 * 4, 9 e la parte motore dell'11).
 *
 * Avvio: `setApiKey` (una volta, prima di `getNavigator`), termini già accettati dalla schermata
 * Navigazione, `getNavigator(Application)`; su `NETWORK_ERROR` (e sul `TERMS_NOT_ACCEPTED` spurio
 * con i termini già accettati, correzione 7.9.1 ancora in rilascio graduale) nuovi tentativi a
 * 2, 5 e 10 s. Destinazione per place id o coordinate, `setDestination` con [RoutingOptions] del
 * modo; a percorso pronto: servizio dei NavInfo ([NavUpdatesService], `NavigationUpdatesOptions`
 * con due passi in anteprima e senza bitmap: le frecce le disegna ManeuverGlyphs), voce
 * ([NavAudioPolicy]), `startGuidance`, simulatore se chiesto, posizione agganciata alla strada
 * ([location]), righe di [NavMetrics].
 *
 * Arrivo: [NavState.Arrived] per [NavGuidance.ARRIVED_HOLD_MS] (o fino a 8 s dalla comparsa sulla
 * lente, [extendArrival], al più [NavGuidance.ARRIVED_MAX_HOLD_MS]), poi pulizia (`stopGuidance`,
 * `clearDestinations`, `unregisterServiceForNavUpdates`, listener) e [NavState.Idle]. Il navigator
 * è un singleton dell'SDK e resta per tutto il processo: niente `cleanup()`, che lo renderebbe
 * inutilizzabile per la navigazione successiva (stop e pulizia dei servizi bastano, doc di
 * `cleanup`).
 *
 * Notifiche (compito 4, scelta di N0): due. La nostra di sempre (`JarvisForegroundService`) più
 * quella del `NavigationService` dell'SDK durante la guida. `initForegroundServiceManagerProvider`
 * non si usa: costringerebbe il nostro servizio a rinunciare ai tipi di `fgsTypeAttempts`
 * (verifica del 14/12). La notifica dell'SDK sparisce con `stopGuidance`/`clearDestinations`.
 *
 * Thread: tutti i metodi pubblici vanno sul thread principale (se arrivano da altrove ci vengono
 * portati); le callback dell'SDK pure. Ogni avvio ha una generazione: le callback di un avvio
 * sostituito o fermato non toccano più lo stato.
 *
 * Privacy dei log: mai coordinate (né destinazione, né fix, né percorso), e nemmeno nomi di
 * destinazione o di vie, che direbbero lo stesso: solo modo, manovra, distanze e tempi.
 */
class GoogleNavEngine(private val app: Application) : NavEngine {

    private val _state = MutableStateFlow<NavState>(NavState.Idle)
    override val state: StateFlow<NavState> = _state.asStateFlow()

    private val _location = MutableStateFlow<NavFix?>(null)
    override val location: StateFlow<NavFix?> = _location.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { NavPrefs(app) }

    /** Avvio corrente: la destinazione, il modo, la simulazione se c'è. */
    private data class Session(val destination: NavDestination, val mode: NavTravelMode, val simulation: NavSimulation?) {
        val label: String get() = destination.label
    }

    private var navigator: Navigator? = null
    @Volatile private var keySet = false
    /** Controlli di fila con `isGuidanceRunning` falso in guida (routeTick, ogni [ROUTE_REFRESH_MS]). */
    private var guidanceOffTicks = 0
    private var gen = 0
    private var session: Session? = null
    private var retryAttempt = 0
    private var listening = false
    private var startedAtMs = 0L
    private var routeVersion = 0
    private var fullRoute: List<GeoPoint> = emptyList()
    /** Tratto del percorso trovato all'ultima lettura: la ricerca riparte da lì in avanti. */
    private var routeHint = 0
    private var route: NavRoute? = null
    private var roadSnapped: RoadSnappedLocationProvider? = null
    private var audio: NavAudioPolicy? = null
    /** Arrivo tenuto fino a qui dalla lente ([extendArrival]), `elapsedRealtime`. */
    @Volatile private var arrivalExtendedUntil = 0L

    /** Token dei postDelayed di questo motore (nuovi tentativi, percorso, arrivo). */
    private val timers = Any()

    override fun hasApiKey(): Boolean = NavKeys.hasMapsApiKey(app)

    /** La chiave prima del controllo: non è detto che la 7.9.1 risponda senza. */
    override fun termsAccepted(): Boolean = runCatching {
        ensureKey()
        NavigationApi.areTermsAccepted(app)
    }.getOrDefault(false)

    override fun showTerms(activity: Activity, onResult: (accepted: Boolean) -> Unit) {
        onMain {
            if (!ensureKey()) {
                onResult(false)
                return@onMain
            }
            try {
                NavigationApi.showTermsAndConditionsDialog(activity, COMPANY) { accepted ->
                    main.post {
                        NavLog.i(TAG, "termini Google: ${if (accepted) "accettati" else "rifiutati"}")
                        onResult(accepted)
                    }
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "termini Google non mostrati: ${e.javaClass.simpleName}")
                onResult(false)
            }
        }
    }

    override fun start(destination: NavDestination, travelMode: NavTravelMode) =
        onMain { begin(Session(destination, travelMode, null)) }

    override fun startSimulated(simulation: NavSimulation) =
        onMain { begin(Session(simulation.destination, simulation.travelMode, simulation)) }

    override fun stop() = onMain {
        val was = _state.value
        gen++
        session = null
        clearResume()
        teardown()
        _state.value = NavState.Idle
        if (was !is NavState.Idle) NavLog.i(TAG, "navigazione fermata")
    }

    // ── avvio ─────────────────────────────────────────────────────────────

    private fun begin(s: Session) {
        val g = ++gen
        teardown()
        session = s
        retryAttempt = 0
        if (!hasApiKey()) return fail(NavError.MISSING_KEY, NavKeys.MISSING_KEY_MESSAGE)
        if (!termsAccepted()) return fail(NavError.TERMS_NOT_ACCEPTED, "Termini Google da accettare nella schermata Navigazione")
        if (!hasLocationPermission()) return fail(NavError.LOCATION_PERMISSION, "Permesso di posizione precisa mancante")
        _state.value = NavState.Routing(s.label, s.mode, simulated = s.simulation != null)
        // Navigazione reale: si ricorda per "Navigazione interrotta" se il processo muore (1.8)
        if (s.simulation == null) saveResume(s) else clearResume()
        // Calcolo del percorso senza risposta (rete appesa senza NETWORK_ERROR): non resta per sempre
        main.postAtTime({
            if (g == gen && _state.value is NavState.Routing) {
                Log.w(TAG, "percorso non calcolato in ${NavGuidance.ROUTING_TIMEOUT_MS / 1000} s")
                fail(NavError.NETWORK, "Percorso non calcolato: rete lenta o assente")
            }
        }, timers, SystemClock.uptimeMillis() + NavGuidance.ROUTING_TIMEOUT_MS)
        NavLog.i(TAG, "navigazione avviata: modo ${s.mode.name.lowercase()}" +
            (s.simulation?.let { ", simulata x${it.speedMultiplier}" } ?: "") +
            ", destinazione ${if (s.destination is NavDestination.Place) "place id" else "coordinate"}")
        // Il nostro servizio resta acceso e prende il tipo location, se può (compito 12)
        runCatching { DatGlassesBridge.onNavigationStarting(app) }
            .onFailure { Log.w(TAG, "servizio in primo piano non preparato: ${it.javaClass.simpleName}") }
        obtainNavigator(g, s)
    }

    private fun obtainNavigator(g: Int, s: Session) {
        if (g != gen) return
        navigator?.let { return onNavigator(g, s, it) }
        if (!ensureKey()) return fail(NavError.MISSING_KEY, NavKeys.MISSING_KEY_MESSAGE)
        try {
            NavigationApi.getNavigator(app, object : NavigationApi.NavigatorListener {
                override fun onNavigatorReady(n: Navigator) {
                    main.post {
                        if (navigator == null) {
                            navigator = n
                            configure(n)
                        }
                        if (g == gen) onNavigator(g, s, n)
                    }
                }

                override fun onError(code: Int) {
                    main.post { if (g == gen) onNavigatorError(g, s, code) }
                }
            })
        } catch (e: RuntimeException) {
            Log.w(TAG, "getNavigator: ${e.javaClass.simpleName}")
            fail(NavError.SDK, "Navigatore non disponibile")
        }
    }

    private fun onNavigatorError(g: Int, s: Session, code: Int) {
        val f = NavGuidance.navigatorError(code, termsAccepted())
        if (f.retry) {
            val delay = NavGuidance.retryDelay(retryAttempt)
            if (delay != null) {
                retryAttempt++
                Log.w(TAG, "navigatore: errore $code, nuovo tentativo $retryAttempt fra $delay ms")
                main.postAtTime({ obtainNavigator(g, s) }, timers, SystemClock.uptimeMillis() + delay)
                return
            }
            Log.w(TAG, "navigatore: errore $code, tentativi finiti")
            return fail(NavError.NETWORK, "Rete non disponibile per la navigazione")
        }
        Log.w(TAG, "navigatore: errore $code (${f.error})")
        fail(f.error, f.message)
    }

    /** Una volta per navigator: niente notifiche a comparsa a ogni manovra con il telefono in tasca. */
    private fun configure(n: Navigator) {
        runCatching { n.setHeadsUpNotificationEnabled(false) }
            .onFailure { Log.w(TAG, "heads-up non spente: ${it.javaClass.simpleName}") }
        NavLog.i(TAG, "navigator pronto (Navigation SDK ${runCatching { NavigationApi.getNavSDKVersion() }.getOrDefault("?")})")
    }

    private fun onNavigator(g: Int, s: Session, n: Navigator) {
        if (g != gen) return
        addListeners(n)
        s.simulation?.let { sim ->
            runCatching { n.simulator.setUserLocation(LatLng(sim.origin.lat, sim.origin.lng)) }
                .onFailure { Log.w(TAG, "simulatore: posizione iniziale non impostata: ${it.javaClass.simpleName}") }
        }
        val wp = try {
            waypoint(s.destination)
        } catch (e: Waypoint.UnsupportedPlaceIdException) {
            return fail(NavError.NO_ROUTE, "Destinazione non valida")
        } catch (e: RuntimeException) {
            return fail(NavError.NO_ROUTE, "Destinazione non valida")
        }
        val options = RoutingOptions().travelMode(sdkMode(s.mode))
        try {
            n.setDestination(wp, options).setOnResultListener { status ->
                main.post { if (g == gen) onRoute(g, s, n, status) }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "setDestination: ${e.javaClass.simpleName}")
            fail(NavError.SDK, "Percorso non richiesto")
        }
    }

    private fun onRoute(g: Int, s: Session, n: Navigator, status: Navigator.RouteStatus) {
        if (status == Navigator.RouteStatus.ROUTE_CANCELED) {
            NavLog.i(TAG, "percorso annullato da una richiesta più nuova")
            return
        }
        NavGuidance.routeStatus(status.name)?.let { f ->
            Log.w(TAG, "percorso: ${status.name}")
            return fail(f.error, f.message)
        }
        // Flusso turn-by-turn: il sink prima della registrazione, così il primo NavInfo non si perde
        NavUpdatesService.sink = { snap -> main.post { onNavInfo(g, snap) } }
        val registered = runCatching {
            n.registerServiceForNavUpdates(
                app.packageName,
                NavUpdatesService::class.java.name,
                NavigationUpdatesOptions.builder()
                    .setNumNextStepsToPreview(NavUpdatesService.NEXT_STEPS)
                    .setGeneratedStepImagesType(NavigationUpdatesOptions.GeneratedStepImagesType.NONE)
                    .build(),
            )
        }.getOrElse {
            Log.w(TAG, "registrazione con le opzioni fallita (${it.javaClass.simpleName}), provo senza")
            runCatching { n.registerServiceForNavUpdates(app.packageName, NavUpdatesService::class.java.name, NavUpdatesService.NEXT_STEPS) }
                .getOrDefault(false)
        }
        if (!registered) Log.w(TAG, "servizio dei NavInfo non registrato: la lente non avrà le manovre")

        val voice = NavAudioPolicy(app, prefs) { v -> applyVoice(n, v) }
        audio = voice
        voice.start(s.mode)
        try {
            n.startGuidance()
        } catch (e: RuntimeException) {
            Log.w(TAG, "startGuidance: ${e.javaClass.simpleName}")
            return fail(NavError.SDK, "Guida non avviata")
        }
        s.simulation?.let { sim ->
            runCatching { n.simulator.simulateLocationsAlongExistingRoute(SimulationOptions().speedMultiplier(sim.speedMultiplier)) }
                .onFailure { Log.w(TAG, "simulatore non avviato: ${it.javaClass.simpleName}") }
        }
        startedAtMs = SystemClock.elapsedRealtime()
        startLocation()
        refreshRoute(n)
        _state.value = NavGuidance.guidingStarted(_state.value, startedAtMs, route)
        NavMetrics.start(app, voice)
        main.postAtTime(routeTick, timers, SystemClock.uptimeMillis() + ROUTE_REFRESH_MS)
        NavLog.i(TAG, "guida avviata: ${fullRoute.size} punti di percorso, servizio NavInfo ${if (registered) "registrato" else "assente"}")
    }

    // ── durante la guida ──────────────────────────────────────────────────

    private fun onNavInfo(g: Int, snap: NavInfoSnapshot) {
        if (g != gen) return
        NavMetrics.onNavInfo()
        val prev = _state.value
        val next = NavGuidance.onNavInfo(prev, snap, SystemClock.elapsedRealtime(), System.currentTimeMillis(), startedAtMs, route)
        if (snap.navState == NavGuidance.SDK_STOPPED && prev is NavState.Guiding) {
            // Lo stop lo decide il controllo di routeTick (isGuidanceRunning): qui solo il log
            if (!stoppedSeen) NavLog.i(TAG, "NavInfo: guida STOPPED secondo l'SDK")
            stoppedSeen = true
        } else {
            stoppedSeen = false
        }
        if (next === prev) return
        val p = prev as? NavState.Guiding
        val n = next as? NavState.Guiding
        if (n != null && (p == null || p.step?.stepNumber != n.step?.stepNumber || p.rerouting != n.rerouting)) {
            NavLog.i(TAG, "passo ${n.step?.stepNumber ?: "-"}: ${n.step?.maneuver ?: "-"} " +
                "fra ${n.distanceToStepM ?: "-"} m / ${n.timeToStepS ?: "-"} s, rimasti ${n.remainingDistanceM ?: "-"} m" +
                if (n.rerouting) " (ricalcolo)" else "")
        }
        _state.value = next
        if (snap.routeChanged) {
            routeHint = 0
            navigator?.let(::refreshRoute)
        }
    }

    private var stoppedSeen = false

    /**
     * Ogni [ROUTE_REFRESH_MS] in guida: percorso riletto e controllo che l'SDK guidi ancora. Se
     * `isGuidanceRunning` resta falso per [NavGuidance.GUIDANCE_OFF_TICKS] controlli di fila
     * (l'SDK ha fermato la guida da sé), la navigazione finisce con un errore invece di restare
     * "attiva" con dati vecchi, servizio acceso e lente sulla mappa ferma.
     */
    private val routeTick = object : Runnable {
        override fun run() {
            val n = navigator ?: return
            if (_state.value !is NavState.Guiding) return
            val running = runCatching { n.isGuidanceRunning }.getOrDefault(true)
            guidanceOffTicks = if (running) 0 else guidanceOffTicks + 1
            if (NavGuidance.guidanceLost(guidanceOffTicks)) {
                Log.w(TAG, "guida fermata dall'SDK da ${guidanceOffTicks * ROUTE_REFRESH_MS / 1000} s: navigazione chiusa")
                gen++
                session = null
                fail(NavError.SDK, "Guida interrotta dal navigatore")
                return
            }
            refreshRoute(n)
            main.postAtTime(this, timers, SystemClock.uptimeMillis() + ROUTE_REFRESH_MS)
        }
    }

    /**
     * Geometria per il disegno: tutto il percorso dai segmenti, tagliato dalla posizione attuale
     * ([NavRoute.remaining]) e il percorso già fatto ([NavRoute.traveled]). La versione cresce a
     * ogni lettura (cambio di percorso, traffico, ogni [ROUTE_REFRESH_MS] in guida).
     */
    private fun refreshRoute(n: Navigator) {
        runCatching {
            fullRoute = n.routeSegments.orEmpty().flatMap { seg -> seg.latLngs.orEmpty().map { GeoPoint(it.latitude, it.longitude) } }
            val traveled = n.traveledRoute.orEmpty().map { GeoPoint(it.latitude, it.longitude) }
            routeVersion++
            val (remaining, seg) = NavGuidance.remainingAhead(fullRoute, _location.value?.point, routeHint, _location.value?.bearingDeg)
            routeHint = seg
            route = NavRoute(routeVersion, remaining, traveled)
            route?.let { r -> _state.value = NavGuidance.withRoute(_state.value, r) }
        }.onFailure { Log.w(TAG, "percorso non letto: ${it.javaClass.simpleName}") }
    }

    private val arrival = Navigator.ArrivalListener { e: ArrivalEvent ->
        main.post { onArrival(gen, e.isFinalDestination) }
    }

    private fun onArrival(g: Int, final: Boolean) {
        if (g != gen) return
        val s = session ?: return
        if (!final) return
        val now = SystemClock.elapsedRealtime()
        NavLog.i(TAG, "arrivati dopo ${(now - startedAtMs) / 1000} s")
        clearResume()
        arrivalExtendedUntil = 0L
        _state.value = NavState.Arrived(s.label, now)
        main.removeCallbacks(routeTick)
        postArrivalEnd(g, now)
    }

    /** Fine dell'arrivo: alla scadenza ([NavGuidance.arrivalEndAt]), che la lente può spostare in avanti. */
    private fun postArrivalEnd(g: Int, arrivedAt: Long) {
        val wait = NavGuidance.arrivalEndAt(arrivedAt, arrivalExtendedUntil) - SystemClock.elapsedRealtime()
        main.postAtTime({
            if (g == gen && _state.value is NavState.Arrived &&
                SystemClock.elapsedRealtime() < NavGuidance.arrivalEndAt(arrivedAt, arrivalExtendedUntil)
            ) {
                postArrivalEnd(g, arrivedAt)
            } else if (g == gen && _state.value is NavState.Arrived) {
                gen++
                session = null
                teardown()
                _state.value = NavState.Idle
                NavLog.i(TAG, "arrivo chiuso: navigazione finita dopo ${(SystemClock.elapsedRealtime() - arrivedAt) / 1000} s")
            }
        }, timers, SystemClock.uptimeMillis() + wait.coerceAtLeast(0))
    }

    override fun extendArrival(untilMs: Long) {
        if (untilMs > arrivalExtendedUntil) arrivalExtendedUntil = untilMs
    }

    private val rerouting = Navigator.ReroutingListener {
        main.post {
            NavLog.i(TAG, "ricalcolo: fuori percorso")
            (_state.value as? NavState.Guiding)?.let { _state.value = it.copy(rerouting = true) }
        }
    }

    private val routeChanged = Navigator.RouteChangedListener {
        main.post {
            routeHint = 0
            navigator?.let(::refreshRoute)
        }
    }

    private val traffic = Navigator.TrafficUpdatedListener { main.post { navigator?.let(::refreshRoute) } }

    private fun addListeners(n: Navigator) {
        if (listening) return
        n.addArrivalListener(arrival)
        n.addReroutingListener(rerouting)
        n.addRouteChangedListener(routeChanged)
        n.addTrafficUpdatedListener(traffic)
        listening = true
    }

    private fun removeListeners(n: Navigator) {
        if (!listening) return
        runCatching { n.removeArrivalListener(arrival) }
        runCatching { n.removeReroutingListener(rerouting) }
        runCatching { n.removeRouteChangedListener(routeChanged) }
        runCatching { n.removeTrafficUpdatedListener(traffic) }
        listening = false
    }

    // ── posizione ─────────────────────────────────────────────────────────

    private val locationListener = object : RoadSnappedLocationProvider.LocationListener {
        override fun onLocationChanged(loc: Location) {
            val fix = toFix(loc)
            main.post { if (_state.value !is NavState.Idle) _location.value = fix }
        }
    }

    private fun startLocation() {
        if (roadSnapped != null) return
        roadSnapped = runCatching { NavigationApi.getRoadSnappedLocationProvider(app) }
            .onFailure { Log.w(TAG, "posizione agganciata non disponibile: ${it.javaClass.simpleName}") }
            .getOrNull()
            ?.also { p -> runCatching { p.addLocationListener(locationListener) } }
    }

    private fun stopLocation() {
        roadSnapped?.let { p -> runCatching { p.removeLocationListener(locationListener) } }
        roadSnapped = null
        _location.value = null
    }

    private fun toFix(loc: Location): NavFix = NavFix(
        point = GeoPoint(loc.latitude, loc.longitude),
        bearingDeg = if (loc.hasBearing()) loc.bearing else null,
        speedMps = if (loc.hasSpeed()) loc.speed else null,
        accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
        atMs = loc.elapsedRealtimeNanos.takeIf { it > 0 }?.let { it / 1_000_000L } ?: SystemClock.elapsedRealtime(),
        snapped = loc.extras?.getBoolean(RoadSnappedLocationProvider.LocationListener.IS_ROAD_SNAPPED_KEY, true) ?: true,
    )

    // ── voce ──────────────────────────────────────────────────────────────

    private fun applyVoice(n: Navigator, v: NavVoiceSettings) {
        val settings = AudioGuidanceSettings.builder()
            .setGuidanceMode(
                if (v.voice) AudioGuidanceSettings.GuidanceMode.VOICE_ALERTS_AND_GUIDANCE
                else AudioGuidanceSettings.GuidanceMode.SILENT,
            )
            .setVolumeLevel(
                when (v.volume) {
                    NavVoiceVolume.LOW -> AudioGuidanceSettings.VolumeLevel.LOW
                    NavVoiceVolume.NORMAL -> AudioGuidanceSettings.VolumeLevel.NORMAL
                    NavVoiceVolume.HIGH -> AudioGuidanceSettings.VolumeLevel.HIGH
                },
            )
            .setVibrationEnabled(v.vibration)
            .setBluetoothAudioEnabled(v.bluetoothAudio)
            .build()
        n.setAudioGuidanceSettings(settings)
    }

    /** Preferenze della voce cambiate dalla schermata di debug: subito, senza aspettare il controllo. */
    fun refreshVoice() = onMain { audio?.refresh() }

    // ── fine ──────────────────────────────────────────────────────────────

    private fun fail(error: NavError, message: String) {
        // Un errore Marco lo vede (lente, notifica): niente "Navigazione interrotta" dopo
        clearResume()
        teardown()
        _state.value = NavState.Error(error, message)
        Log.w(TAG, "navigazione non disponibile: $error")
    }

    /** Ferma guida, simulatore, servizio, listener, voce e metriche. Lo stato lo decide chi chiama. */
    private fun teardown() {
        main.removeCallbacksAndMessages(timers)
        guidanceOffTicks = 0
        stoppedSeen = false
        NavUpdatesService.sink = null
        navigator?.let { n ->
            runCatching { n.unregisterServiceForNavUpdates() }
            runCatching { n.simulator.unsetUserLocation() }
            runCatching { n.stopGuidance() }
            runCatching { n.clearDestinations() }
            removeListeners(n)
        }
        stopLocation()
        audio?.stop()
        audio = null
        NavMetrics.stop()
        route = null
        fullRoute = emptyList()
        routeHint = 0
    }

    private fun ensureKey(): Boolean {
        if (keySet) return true
        val key = NavKeys.mapsApiKey(app)
        if (key.isEmpty()) return false
        return runCatching { NavigationApi.setApiKey(key) }
            .onFailure { Log.w(TAG, "setApiKey: ${it.javaClass.simpleName}") }
            .isSuccess.also { keySet = it }
    }

    private fun saveResume(s: Session) {
        runCatching { prefs.resumeJson = NavResume.toJson(NavResumeRecord(s.destination, s.mode, System.currentTimeMillis())) }
            .onFailure { Log.w(TAG, "navigazione non ricordata: ${it.javaClass.simpleName}") }
    }

    private fun clearResume() {
        runCatching { if (prefs.resumeJson != null) prefs.resumeJson = null }
    }

    override fun interrupted(): NavResumeRecord? {
        if (_state.value !is NavState.Idle) return null
        val r = NavResume.parse(prefs.resumeJson) ?: return null
        if (!NavResume.fresh(r, System.currentTimeMillis())) {
            clearResume()
            return null
        }
        return r
    }

    override fun dismissInterrupted() = clearResume()

    private fun hasLocationPermission(): Boolean =
        app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun waypoint(d: NavDestination): Waypoint = when (d) {
        is NavDestination.Place -> Waypoint.builder().setPlaceIdString(d.placeId).setTitle(d.label).build()
        is NavDestination.Coordinates -> Waypoint.builder().setLatLng(d.point.lat, d.point.lng).setTitle(d.label).build()
    }

    private fun sdkMode(m: NavTravelMode): Int = when (m) {
        NavTravelMode.DRIVING -> RoutingOptions.TravelMode.DRIVING
        NavTravelMode.WALKING -> RoutingOptions.TravelMode.WALKING
        NavTravelMode.CYCLING -> RoutingOptions.TravelMode.CYCLING
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private companion object {
        const val TAG = "JarvisNavEngine"
        /** Nome mostrato nel dialogo dei termini Google. */
        const val COMPANY = "Jarvis"
        /** Rilettura del percorso fatto e del taglio dalla posizione, in guida. */
        const val ROUTE_REFRESH_MS = 5_000L
    }
}
