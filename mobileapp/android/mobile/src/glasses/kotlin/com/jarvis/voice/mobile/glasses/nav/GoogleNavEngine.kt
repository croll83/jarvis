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
import kotlinx.coroutines.flow.StateFlow

/**
 * [NavEngine] sul Navigation SDK 7.9.1 senza mappa a schermo (DESIGN-navigazione.md, 1.2; compiti 3,
 * 4, 9 e la parte motore dell'11). Dalla 0.7.3 la logica sta in [NavEngineCore] (provata nei test
 * JVM con un navigator finto: cinque navigazioni di fila senza niente che resta acceso); qui ci
 * sono solo il navigator vero ([SdkNavigator]), i servizi Android ([AndroidPlatform]) e il thread
 * principale ([MainPoster]).
 *
 * Avvio: `setApiKey` (una volta, prima di `getNavigator`), termini già accettati sul
 * telefono, `getNavigator(Application)`; su `NETWORK_ERROR` (e sul `TERMS_NOT_ACCEPTED` spurio
 * con i termini già accettati) nuovi tentativi a 2, 5 e 10 s. Destinazione per place id o
 * coordinate; a percorso pronto: servizio dei NavInfo ([NavUpdatesService], due passi in anteprima e
 * senza bitmap), voce ([NavAudioPolicy]), `startGuidance`, simulatore se chiesto, posizione
 * agganciata alla strada ([location]), righe di [NavMetrics].
 *
 * Arrivo: [NavState.Arrived] per [NavGuidance.ARRIVED_HOLD_MS] (o fino a 8 s dalla comparsa sulla
 * lente, [extendArrival], al più [NavGuidance.ARRIVED_MAX_HOLD_MS]), poi pulizia e [NavState.Idle].
 * Il navigator è un singleton dell'SDK e resta per tutto il processo: niente `cleanup()`.
 *
 * Notifiche: la nostra di sempre (`JarvisForegroundService`) più quella del `NavigationService`
 * dell'SDK durante la guida (sparisce con `stopGuidance`/`clearDestinations`).
 *
 * Thread: tutti i metodi pubblici vanno sul thread principale (se arrivano da altrove ci vengono
 * portati); le callback dell'SDK pure. Privacy dei log: mai coordinate, nomi di destinazione o vie.
 */
class GoogleNavEngine(private val app: Application) : NavEngine {

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { NavPrefs(app) }
    @Volatile private var keySet = false

    private val core = NavEngineCore(AndroidPlatform(), MainPoster(main), SystemClock::elapsedRealtime)

    override val state: StateFlow<NavState> get() = core.state
    override val location: StateFlow<NavFix?> get() = core.location
    override val navId: StateFlow<Long> get() = core.navId

    override fun hasApiKey(): Boolean = NavKeys.hasMapsApiKey(app)

    /** La chiave prima del controllo: non è detto che la 7.9.1 risponda senza. */
    override fun termsAccepted(): Boolean = runCatching {
        ensureKey()
        NavigationApi.areTermsAccepted(app)
    }.getOrDefault(false)

    override fun showTerms(activity: Activity, onResult: (accepted: Boolean) -> Unit) {
        val block = block@{
            if (!ensureKey()) {
                onResult(false)
                return@block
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
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    override fun start(destination: NavDestination, travelMode: NavTravelMode) = core.start(destination, travelMode)

    override fun startSimulated(simulation: NavSimulation) = core.startSimulated(simulation)

    override fun stop() = core.stop()

    override fun computing(): NavComputing? = core.computing()

    override fun interrupted(): NavResumeRecord? = core.interrupted()

    override fun dismissInterrupted() = core.dismissInterrupted()

    override fun extendArrival(untilMs: Long) = core.extendArrival(untilMs)

    override fun debugCounters(): String = core.debugCounters() + " servizio_navinfo=${NavUpdatesService.alive}"

    /** Preferenze della voce cambiate nelle impostazioni: subito, senza aspettare il controllo. */
    fun refreshVoice() = core.refreshVoice()

    private fun ensureKey(): Boolean {
        if (keySet) return true
        val key = NavKeys.mapsApiKey(app)
        if (key.isEmpty()) return false
        return runCatching { NavigationApi.setApiKey(key) }
            .onFailure { Log.w(TAG, "setApiKey: ${it.javaClass.simpleName}") }
            .isSuccess.also { keySet = it }
    }

    // ── servizi Android ───────────────────────────────────────────────────

    private inner class AndroidPlatform : NavPlatform {
        private var roadSnapped: RoadSnappedLocationProvider? = null
        private var locationListener: RoadSnappedLocationProvider.LocationListener? = null

        override fun hasApiKey(): Boolean = this@GoogleNavEngine.hasApiKey()
        override fun termsAccepted(): Boolean = this@GoogleNavEngine.termsAccepted()
        override fun hasLocationPermission(): Boolean =
            app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        override fun ensureKey(): Boolean = this@GoogleNavEngine.ensureKey()

        override fun obtainNavigator(onReady: (NavSdk) -> Unit, onError: (Int) -> Unit) {
            NavigationApi.getNavigator(app, object : NavigationApi.NavigatorListener {
                override fun onNavigatorReady(n: Navigator) = onReady(SdkNavigator(n, app.packageName))
                override fun onError(code: Int) = onError(code)
            })
        }

        override fun onNavigationStarting() = DatGlassesBridge.onNavigationStarting(app)

        override fun setNavInfoSink(sink: ((NavInfoSnapshot) -> Unit)?) {
            NavUpdatesService.sink = sink
        }

        override fun startLocation(listener: (NavFix) -> Unit): Boolean {
            if (roadSnapped != null) return true
            val p = NavigationApi.getRoadSnappedLocationProvider(app) ?: return false
            val l = object : RoadSnappedLocationProvider.LocationListener {
                override fun onLocationChanged(loc: Location) {
                    // Quante posizioni arrivano (riga `stato`, simulazione lenta del P2, review punto 3)
                    NavMetrics.onFix()
                    listener(toFix(loc))
                }
            }
            p.addLocationListener(l)
            roadSnapped = p
            locationListener = l
            return true
        }

        override fun stopLocation() {
            val p = roadSnapped
            val l = locationListener
            if (p != null && l != null) runCatching { p.removeLocationListener(l) }
            roadSnapped = null
            locationListener = null
        }

        override fun startVoice(mode: NavTravelMode, apply: (NavVoiceSettings) -> Unit): NavVoice =
            PolicyVoice(NavAudioPolicy(app, prefs, apply).also { it.start(mode) })

        override fun metricsStart(voice: NavVoice?) = NavMetrics.start(app, (voice as? PolicyVoice)?.policy)
        override fun metricsStop() = NavMetrics.stop()
        override fun metricsNavInfo() { NavMetrics.onNavInfo() }

        override var resumeJson: String?
            get() = prefs.resumeJson
            set(v) { prefs.resumeJson = v }
    }

    /** Voce della guida: la politica resta visibile a NavMetrics (istruzioni nella riga `stato`). */
    private class PolicyVoice(val policy: NavAudioPolicy) : NavVoice {
        override fun stop() = policy.stop()
        override fun refresh() = policy.refresh()
    }

    private fun toFix(loc: Location): NavFix = NavFix(
        point = GeoPoint(loc.latitude, loc.longitude),
        bearingDeg = if (loc.hasBearing()) loc.bearing else null,
        speedMps = if (loc.hasSpeed()) loc.speed else null,
        accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
        atMs = loc.elapsedRealtimeNanos.takeIf { it > 0 }?.let { it / 1_000_000L } ?: SystemClock.elapsedRealtime(),
        snapped = loc.extras?.getBoolean(RoadSnappedLocationProvider.LocationListener.IS_ROAD_SNAPPED_KEY, true) ?: true,
    )

    // ── navigator vero ────────────────────────────────────────────────────

    private class SdkNavigator(private val n: Navigator, private val packageName: String) : NavSdk {
        private var listeners: Listeners? = null

        override fun configure() {
            runCatching { n.setHeadsUpNotificationEnabled(false) }
                .onFailure { Log.w(TAG, "heads-up non spente: ${it.javaClass.simpleName}") }
            NavLog.i(TAG, "navigator pronto (Navigation SDK ${runCatching { NavigationApi.getNavSDKVersion() }.getOrDefault("?")})")
        }

        override fun setDestination(destination: NavDestination, mode: NavTravelMode, onResult: (String) -> Unit) {
            val wp = try {
                waypoint(destination)
            } catch (e: Waypoint.UnsupportedPlaceIdException) {
                throw IllegalArgumentException("destinazione")
            } catch (e: RuntimeException) {
                throw IllegalArgumentException("destinazione")
            }
            n.setDestination(wp, RoutingOptions().travelMode(sdkMode(mode))).setOnResultListener { status -> onResult(status.name) }
        }

        override fun registerNavUpdates(): Boolean = runCatching {
            n.registerServiceForNavUpdates(
                packageName,
                NavUpdatesService::class.java.name,
                NavigationUpdatesOptions.builder()
                    .setNumNextStepsToPreview(NavUpdatesService.NEXT_STEPS)
                    .setGeneratedStepImagesType(NavigationUpdatesOptions.GeneratedStepImagesType.NONE)
                    .build(),
            )
        }.getOrElse {
            Log.w(TAG, "registrazione con le opzioni fallita (${it.javaClass.simpleName}), provo senza")
            runCatching { n.registerServiceForNavUpdates(packageName, NavUpdatesService::class.java.name, NavUpdatesService.NEXT_STEPS) }
                .getOrDefault(false)
        }

        override fun unregisterNavUpdates() { n.unregisterServiceForNavUpdates() }
        override fun startGuidance() = n.startGuidance()
        override fun stopGuidance() = n.stopGuidance()
        override fun clearDestinations() = n.clearDestinations()
        override fun isGuidanceRunning(): Boolean = n.isGuidanceRunning
        override fun simulatorSetUserLocation(point: GeoPoint) = n.simulator.setUserLocation(LatLng(point.lat, point.lng))
        override fun simulatorUnsetUserLocation() = n.simulator.unsetUserLocation()
        override fun simulateAlongRoute(speedMultiplier: Float) =
            n.simulator.simulateLocationsAlongExistingRoute(SimulationOptions().speedMultiplier(speedMultiplier))

        override fun routePoints(): List<GeoPoint> =
            n.routeSegments.orEmpty().flatMap { seg -> seg.latLngs.orEmpty().map { GeoPoint(it.latitude, it.longitude) } }

        override fun traveledPoints(): List<GeoPoint> = n.traveledRoute.orEmpty().map { GeoPoint(it.latitude, it.longitude) }

        override fun addListeners(l: NavSdkListener) {
            if (listeners != null) return
            val ls = Listeners(
                Navigator.ArrivalListener { e: ArrivalEvent -> l.onArrival(e.isFinalDestination) },
                Navigator.ReroutingListener { l.onRerouting() },
                Navigator.RouteChangedListener { l.onRouteChanged() },
                Navigator.TrafficUpdatedListener { l.onTrafficUpdated() },
            )
            n.addArrivalListener(ls.arrival)
            n.addReroutingListener(ls.rerouting)
            n.addRouteChangedListener(ls.routeChanged)
            n.addTrafficUpdatedListener(ls.traffic)
            listeners = ls
        }

        override fun removeListeners(l: NavSdkListener) {
            val ls = listeners ?: return
            runCatching { n.removeArrivalListener(ls.arrival) }
            runCatching { n.removeReroutingListener(ls.rerouting) }
            runCatching { n.removeRouteChangedListener(ls.routeChanged) }
            runCatching { n.removeTrafficUpdatedListener(ls.traffic) }
            listeners = null
        }

        override fun applyVoice(v: NavVoiceSettings) {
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

        private class Listeners(
            val arrival: Navigator.ArrivalListener,
            val rerouting: Navigator.ReroutingListener,
            val routeChanged: Navigator.RouteChangedListener,
            val traffic: Navigator.TrafficUpdatedListener,
        )

        private fun waypoint(d: NavDestination): Waypoint = when (d) {
            is NavDestination.Place -> Waypoint.builder().setPlaceIdString(d.placeId).setTitle(d.label).build()
            is NavDestination.Coordinates -> Waypoint.builder().setLatLng(d.point.lat, d.point.lng).setTitle(d.label).build()
        }

        private fun sdkMode(m: NavTravelMode): Int = when (m) {
            NavTravelMode.DRIVING -> RoutingOptions.TravelMode.DRIVING
            NavTravelMode.WALKING -> RoutingOptions.TravelMode.WALKING
            NavTravelMode.CYCLING -> RoutingOptions.TravelMode.CYCLING
        }
    }

    /** Thread principale; i compiti ritardati del motore con un token comune per toglierli tutti. */
    private class MainPoster(private val main: Handler) : NavPoster {
        private val timers = Any()
        private val pending = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Runnable, Boolean>())

        override fun isEngineThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()
        override fun post(block: () -> Unit) { main.post(block) }

        override fun postDelayed(delayMs: Long, block: () -> Unit): Any {
            lateinit var r: Runnable
            r = Runnable {
                pending.remove(r)
                block()
            }
            pending.add(r)
            main.postAtTime(r, timers, SystemClock.uptimeMillis() + delayMs.coerceAtLeast(0))
            return r
        }

        override fun cancel(token: Any) {
            (token as? Runnable)?.let {
                main.removeCallbacks(it)
                pending.remove(it)
            }
        }

        override fun cancelDelayed() {
            main.removeCallbacksAndMessages(timers)
            pending.clear()
        }

        override fun pendingDelayed(): Int = pending.size
    }

    private companion object {
        const val TAG = "JarvisNavEngine"
        /** Nome mostrato nel dialogo dei termini Google. */
        const val COMPANY = "Jarvis"
    }
}
