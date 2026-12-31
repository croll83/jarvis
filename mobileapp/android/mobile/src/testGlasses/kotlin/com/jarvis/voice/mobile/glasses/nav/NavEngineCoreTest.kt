package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import kotlinx.coroutines.flow.first
import org.junit.Test

/**
 * Motore della navigazione con un navigator finto (0.7.3, P1 bis del 15/12: dalla seconda
 * navigazione nello stesso processo la lente restava su "calcolo il percorso"). Cinque navigazioni
 * di fila nei modi in cui finiscono davvero (stop, avvio sopra una guida, percorso annullato,
 * arrivo, errore): dopo ognuna niente resta acceso (ascoltatori, servizio dei NavInfo, guida,
 * simulatore, posizione, voce, metriche, timer), le callback delle navigazioni vecchie non
 * cambiano niente e il numero della navigazione cresce sempre.
 */
class NavEngineCoreTest {

    private val origin = GeoPoint(45.0, 9.0)
    private val dest = NavDestination.Coordinates(GeoPoint(45.01, 9.01), "Prova")

    private class FakePoster : NavPoster {
        var now = 1_000_000L
        private val queue = ArrayDeque<() -> Unit>()
        private class Delayed(val at: Long, val block: () -> Unit)
        private val delayed = ArrayList<Delayed>()

        override fun isEngineThread() = true
        override fun post(block: () -> Unit) { queue.addLast(block) }
        override fun postDelayed(delayMs: Long, block: () -> Unit): Any = Delayed(now + delayMs, block).also { delayed += it }
        override fun cancel(token: Any) { delayed.remove(token) }
        override fun cancelDelayed() = delayed.clear()
        override fun pendingDelayed() = delayed.size

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst()()
        }

        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                drain()
                val next = delayed.filter { it.at <= end }.minByOrNull { it.at } ?: break
                delayed.remove(next)
                now = maxOf(now, next.at)
                next.block()
            }
            now = end
            drain()
        }
    }

    private class FakeSdk : NavSdk {
        val listeners = ArrayList<NavSdkListener>()
        var registered = 0
        var guidance = false
        var simulatorLocation = false
        var simulating = false
        val routeCallbacks = ArrayList<(String) -> Unit>()
        var configured = 0
        var destinations = 0

        override fun configure() { configured++ }
        override fun setDestination(destination: NavDestination, mode: NavTravelMode, onResult: (String) -> Unit) {
            destinations++
            routeCallbacks += onResult
        }
        override fun registerNavUpdates(): Boolean { registered++; return true }
        override fun unregisterNavUpdates() { registered = 0 }
        override fun startGuidance() { guidance = true }
        override fun stopGuidance() { guidance = false; simulating = false }
        override fun clearDestinations() { destinations = 0 }
        override fun isGuidanceRunning() = guidance
        override fun simulatorSetUserLocation(point: GeoPoint) { simulatorLocation = true }
        override fun simulatorUnsetUserLocation() { simulatorLocation = false; simulating = false }
        override fun simulateAlongRoute(speedMultiplier: Float) { simulating = true }
        override fun routePoints() = listOf(GeoPoint(45.0, 9.0), GeoPoint(45.01, 9.01))
        override fun traveledPoints() = emptyList<GeoPoint>()
        override fun addListeners(l: NavSdkListener) { listeners += l }
        override fun removeListeners(l: NavSdkListener) { listeners.remove(l) }
        override fun applyVoice(v: NavVoiceSettings) {}
    }

    private class FakePlatform(val sdk: FakeSdk) : NavPlatform {
        var terms = true
        var sink: ((NavInfoSnapshot) -> Unit)? = null
        var locationListener: ((NavFix) -> Unit)? = null
        var voicesStarted = 0
        var voicesStopped = 0
        var metricsOn = false
        var navigatorRequests = 0
        override var resumeJson: String? = null

        override fun hasApiKey() = true
        override fun termsAccepted() = terms
        override fun hasLocationPermission() = true
        override fun ensureKey() = true
        override fun obtainNavigator(onReady: (NavSdk) -> Unit, onError: (Int) -> Unit) {
            navigatorRequests++
            onReady(sdk)
        }
        override fun onNavigationStarting() {}
        override fun setNavInfoSink(sink: ((NavInfoSnapshot) -> Unit)?) { this.sink = sink }
        override fun startLocation(listener: (NavFix) -> Unit): Boolean { locationListener = listener; return true }
        override fun stopLocation() { locationListener = null }
        override fun startVoice(mode: NavTravelMode, apply: (NavVoiceSettings) -> Unit): NavVoice {
            voicesStarted++
            return object : NavVoice {
                override fun stop() { voicesStopped++ }
                override fun refresh() {}
            }
        }
        override fun metricsStart(voice: NavVoice?) { metricsOn = true }
        override fun metricsStop() { metricsOn = false }
        override fun metricsNavInfo() {}
    }

    private class Rig {
        val poster = FakePoster()
        val sdk = FakeSdk()
        val platform = FakePlatform(sdk)
        val core = NavEngineCore(platform, poster, clock = { poster.now }, epochClock = { 1_700_000_000_000L })
    }

    private fun info(step: Int, dist: Int = 300, time: Int = 30) = NavInfoSnapshot(
        navState = NavGuidance.SDK_ENROUTE,
        current = NavStep(NavManeuver.TURN_LEFT, stepNumber = step),
        remaining = emptyList(),
        distanceToStepM = dist,
        timeToStepS = time,
        distanceToFinalM = 2_000,
        timeToFinalS = 300,
        routeChanged = false,
    )

    /** Niente acceso nel navigator, nella piattaforma e nel motore. */
    private fun assertClean(r: Rig, what: String) {
        assertTrue("$what: ascoltatori ${r.sdk.listeners.size}", r.sdk.listeners.isEmpty())
        assertEquals("$what: servizio NavInfo", 0, r.sdk.registered)
        assertFalse("$what: guida", r.sdk.guidance)
        assertFalse("$what: simulatore", r.sdk.simulatorLocation || r.sdk.simulating)
        assertNull("$what: sink", r.platform.sink)
        assertNull("$what: posizione", r.platform.locationListener)
        assertEquals("$what: voci", r.platform.voicesStarted, r.platform.voicesStopped)
        assertFalse("$what: metriche", r.platform.metricsOn)
        assertEquals("$what: timer", 0, r.poster.pendingDelayed())
        assertTrue("$what: motore", r.core.idleClean)
        assertNull("$what: posizione del motore", r.core.location.value)
    }

    /** Avvio simulato fino alla guida con un NavInfo; risponde col callback del percorso usato. */
    private fun guide(r: Rig, step: Int = 1): (String) -> Unit {
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Routing)
        val cb = r.sdk.routeCallbacks.last()
        cb("OK")
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Guiding)
        r.platform.sink!!(info(step))
        r.poster.drain()
        assertEquals(step, (r.core.state.value as NavState.Guiding).step?.stepNumber)
        // Ascoltatori una volta sola, anche dopo più navigazioni
        assertEquals(1, r.sdk.listeners.size)
        assertEquals(1, r.sdk.registered)
        return cb
    }

    @Test fun fiveNavigations_nothingLeftOn_staleCallbacksIgnored() {
        val r = Rig()
        val ids = ArrayList<Long>()

        // 1. normale: guida e stop
        guide(r)
        ids += r.core.navId.value
        r.core.stop()
        r.poster.drain()
        assertEquals(NavState.Idle, r.core.state.value)
        assertClean(r, "nav 1")

        // 2. avvio sopra una guida in corso: Routing senza Idle in mezzo
        val oldCb = guide(r, step = 2)
        ids += r.core.navId.value
        val oldSink = r.platform.sink!!
        val oldLocation = r.platform.locationListener!!
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Routing)
        ids += r.core.navId.value
        // Callback della navigazione 2 dopo l'avvio della 3: non toccano niente
        oldCb("OK")
        oldSink(info(9))
        oldLocation(NavFix(origin, null, 10f, 5f, r.poster.now))
        r.poster.drain()
        assertTrue("percorso vecchio ignorato", r.core.state.value is NavState.Routing)
        assertNull(r.core.location.value)
        assertEquals(0, r.sdk.registered)
        r.sdk.routeCallbacks.last()("OK")
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Guiding)
        assertEquals(1, r.sdk.listeners.size)
        r.core.stop()
        r.poster.drain()
        assertClean(r, "nav 3")

        // 4. percorso annullato senza una richiesta nostra più nuova: richiesto una volta, poi guida
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        ids += r.core.navId.value
        val before = r.sdk.routeCallbacks.size
        r.sdk.routeCallbacks.last()(NavEngineCore.ROUTE_CANCELED)
        r.poster.drain()
        assertEquals("nuova richiesta", before + 1, r.sdk.routeCallbacks.size)
        assertTrue(r.core.state.value is NavState.Routing)
        r.sdk.routeCallbacks.last()("OK")
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Guiding)
        r.platform.sink!!(info(5, dist = 20, time = 3))
        r.poster.drain()
        // Arrivo: Arrived per 8 s, poi Idle e tutto spento
        val listener = r.sdk.listeners.single()
        listener.onArrival(true)
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Arrived)
        r.poster.advance(NavGuidance.ARRIVED_HOLD_MS + 100)
        assertEquals(NavState.Idle, r.core.state.value)
        assertClean(r, "nav 4 (arrivo)")
        // Arrivo vecchio arrivato tardi: niente
        listener.onArrival(true)
        r.poster.drain()
        assertEquals(NavState.Idle, r.core.state.value)

        // 5. errore (termini), poi avvio dall'errore senza Idle
        r.platform.terms = false
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Error)
        ids += r.core.navId.value
        assertClean(r, "nav 5 (errore)")
        r.platform.terms = true
        guide(r, step = 7)
        ids += r.core.navId.value
        r.core.stop()
        r.poster.drain()
        assertClean(r, "nav 6")

        // Numeri della navigazione sempre crescenti, uno per avvio
        assertEquals(ids.sorted().distinct(), ids)
        assertEquals(ids.first() + ids.size - 1, ids.last())
        // Un navigator solo per tutto il processo
        assertEquals(1, r.platform.navigatorRequests)
        assertEquals(1, r.sdk.configured)
    }

    @Test fun arrivalPostedBeforeNewStart_isIgnored() {
        val r = Rig()
        guide(r)
        val l = r.sdk.listeners.single()
        // L'SDK chiama l'arrivo, ma prima che il post giri parte una navigazione nuova
        l.onArrival(true)
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Routing)
    }

    @Test fun routeCanceledTwice_isAnError_notStuckInRouting() {
        val r = Rig()
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        r.sdk.routeCallbacks.last()(NavEngineCore.ROUTE_CANCELED)
        r.poster.drain()
        r.sdk.routeCallbacks.last()(NavEngineCore.ROUTE_CANCELED)
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Error)
        assertClean(r, "annullato")
    }

    @Test fun routingTimeout_endsInError_andCleansUp() {
        val r = Rig()
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        r.poster.advance(NavGuidance.ROUTING_TIMEOUT_MS + 1)
        assertTrue(r.core.state.value is NavState.Error)
        assertClean(r, "timeout")
    }

    @Test fun routeAfterTimeout_isIgnored() {
        val r = Rig()
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        val cb = r.sdk.routeCallbacks.last()
        r.poster.advance(NavGuidance.ROUTING_TIMEOUT_MS + 1)
        assertTrue(r.core.state.value is NavState.Error)
        // Il percorso arriva dopo il timeout: niente guida, voce, simulatore né posizione con l'errore
        cb("OK")
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Error)
        assertClean(r, "percorso dopo il timeout")
        assertEquals(0, r.platform.voicesStarted)
    }

    @Test fun sameStateTwice_newNavIdIsSeen() {
        val r = Rig()
        // Stessa destinazione riavviata durante il calcolo: lo stato è uguale (data class), il numero no
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        val first = r.core.state.value to r.core.navId.value
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        assertEquals(first.first, r.core.state.value)
        assertEquals(first.second + 1, r.core.navId.value)
        // Il flusso che legge GlassesLink lo vede comunque
        val seen = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(2_000) { navStatesWithId(r.core.state, r.core.navId).first { it.second == first.second + 1 } }
        }
        assertEquals(first.first, seen.first)
        // Due errori uguali di fila: numero nuovo anche lì
        r.platform.terms = false
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        val err = r.core.state.value to r.core.navId.value
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        assertEquals(err.first, r.core.state.value)
        assertEquals(err.second + 1, r.core.navId.value)
    }

    @Test fun computing_onlyARealNavigationStillRouting() {
        val r = Rig()
        assertNull(r.core.computing())
        r.core.start(dest, NavTravelMode.WALKING)
        r.poster.drain()
        assertEquals(NavComputing(dest, NavTravelMode.WALKING), r.core.computing())
        r.sdk.routeCallbacks.last()("OK")
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Guiding)
        assertNull(r.core.computing())
        // una simulazione non vale come partita davvero
        r.core.startSimulated(NavSimulation(dest, NavTravelMode.DRIVING, origin, 1f))
        r.poster.drain()
        assertTrue(r.core.state.value is NavState.Routing)
        assertNull(r.core.computing())
        // calcolo scaduto: si può rifare
        r.core.start(dest, NavTravelMode.DRIVING)
        r.poster.advance(NavGuidance.ROUTING_TIMEOUT_MS + 1)
        assertTrue(r.core.state.value is NavState.Error)
        assertNull(r.core.computing())
    }

    @Test fun guidanceLostBySdk_endsInError_andCleansUp() {
        val r = Rig()
        guide(r)
        r.sdk.guidance = false
        r.poster.advance(NavEngineCore.ROUTE_REFRESH_MS * (NavGuidance.GUIDANCE_OFF_TICKS + 1))
        assertTrue(r.core.state.value is NavState.Error)
        assertClean(r, "guida persa")
    }

    @Test fun counters_zeroWhenIdle() {
        val r = Rig()
        guide(r)
        assertTrue(r.core.debugCounters().contains("ascoltatori=4"))
        r.core.stop()
        r.poster.drain()
        val c = r.core.debugCounters()
        assertTrue(c, c.contains("ascoltatori=0") && c.contains("navinfo=0") && c.contains("timer=0") && c.contains("voce=0"))
    }
}
