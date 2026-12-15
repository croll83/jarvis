package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logica pura del motore ([NavGuidance]): errori, tentativi, NavInfo, geometria. */
class NavEngineGuidanceTest {

    private val routing = NavState.Routing("Duomo di Milano", NavTravelMode.DRIVING, simulated = true)
    private val left = NavStep(NavManeuver.TURN_LEFT, simpleRoadName = "Via Dante", stepNumber = 3)
    private val round = NavStep(NavManeuver.ROUNDABOUT_LEFT_COUNTERCLOCKWISE, roundaboutExit = 3, stepNumber = 4)

    private fun info(
        state: Int = NavGuidance.SDK_ENROUTE,
        current: NavStep? = left,
        remaining: List<NavStep> = listOf(round),
        dist: Int? = 230,
        time: Int? = 25,
        final: Int? = 4_200,
        finalS: Int? = 600,
        changed: Boolean = false,
    ) = NavInfoSnapshot(state, current, remaining, dist, time, final, finalS, changed)

    @Test
    fun erroriDelNavigatore() {
        assertEquals(NavError.NOT_AUTHORIZED, NavGuidance.navigatorError(1, termsAccepted = true).error)
        val terms = NavGuidance.navigatorError(2, termsAccepted = false)
        assertEquals(NavError.TERMS_NOT_ACCEPTED, terms.error)
        assertFalse(terms.retry)
        // TERMS_NOT_ACCEPTED con i termini già accettati: è la rete (7.9.1 in rilascio graduale)
        val spurious = NavGuidance.navigatorError(2, termsAccepted = true)
        assertEquals(NavError.NETWORK, spurious.error)
        assertTrue(spurious.retry)
        assertTrue(NavGuidance.navigatorError(3, termsAccepted = true).retry)
        assertEquals(NavError.LOCATION_PERMISSION, NavGuidance.navigatorError(4, termsAccepted = true).error)
        assertEquals(NavError.SDK, NavGuidance.navigatorError(99, termsAccepted = true).error)
    }

    @Test
    fun tentativiFiniti() {
        assertEquals(2_000L, NavGuidance.retryDelay(0))
        assertEquals(10_000L, NavGuidance.retryDelay(2))
        assertNull(NavGuidance.retryDelay(3))
    }

    @Test
    fun esitiDelPercorso() {
        assertNull(NavGuidance.routeStatus("OK"))
        assertNull(NavGuidance.routeStatus("ROUTE_CANCELED"))
        assertEquals(NavError.NO_ROUTE, NavGuidance.routeStatus("NO_ROUTE_FOUND")!!.error)
        assertEquals(NavError.NETWORK, NavGuidance.routeStatus("NETWORK_ERROR")!!.error)
        assertEquals(NavError.NO_LOCATION, NavGuidance.routeStatus("LOCATION_UNKNOWN")!!.error)
        assertEquals(NavError.NOT_AUTHORIZED, NavGuidance.routeStatus("QUOTA_CHECK_FAILED")!!.error)
        assertEquals(NavError.SDK, NavGuidance.routeStatus("NUOVO_VALORE")!!.error)
    }

    @Test
    fun attivaSoloInPercorsoGuidaEArrivo() {
        assertFalse(NavGuidance.isActive(NavState.Idle))
        assertTrue(NavGuidance.isActive(routing))
        assertTrue(NavGuidance.isActive(NavState.Arrived("x", 1)))
        assertFalse(NavGuidance.isActive(NavState.Error(NavError.SDK, "x")))
    }

    @Test
    fun primoNavInfoPortaInGuida() {
        val started = NavGuidance.guidingStarted(routing, nowMs = 1_000, route = null) as NavState.Guiding
        assertEquals(1_000, started.startedAtMs)
        assertTrue(started.simulated)
        val g = NavGuidance.onNavInfo(started, info(), nowMs = 2_000, epochMs = 50_000, startedAtMs = 1_000, route = null) as NavState.Guiding
        assertEquals(left, g.step)
        assertEquals(round, g.next)
        assertEquals(230, g.distanceToStepM)
        assertEquals(25, g.timeToStepS)
        assertEquals(4_200, g.remainingDistanceM)
        assertEquals(50_000L + 600_000L, g.etaEpochMs)
        assertEquals(1_000, g.startedAtMs)
        assertEquals(2_000, g.updatedAtMs)
        assertNull(g.reroutedAtMs)
        assertEquals("Duomo di Milano", g.destinationLabel)
    }

    @Test
    fun navInfoDirettoDaRouting() {
        val g = NavGuidance.onNavInfo(routing, info(), 5_000, 0, startedAtMs = 4_000, route = null) as NavState.Guiding
        assertEquals(4_000, g.startedAtMs)
    }

    @Test
    fun ricalcoloEFineDelRicalcolo() {
        val g0 = NavGuidance.onNavInfo(routing, info(), 1_000, 0, 1_000, null)
        val r = NavGuidance.onNavInfo(g0, info(state = NavGuidance.SDK_REROUTING, current = null), 2_000, 0, 1_000, null) as NavState.Guiding
        assertTrue(r.rerouting)
        assertNull(r.step)
        assertNull(r.distanceToStepM)
        // Il tempo all'arrivo resta quello di prima se il NavInfo di ricalcolo non lo ha
        val r2 = NavGuidance.onNavInfo(r, info(state = NavGuidance.SDK_REROUTING, current = null, final = null, finalS = null), 2_500, 0, 1_000, null) as NavState.Guiding
        assertEquals(4_200, r2.remainingDistanceM)
        val back = NavGuidance.onNavInfo(r2, info(), 3_000, 0, 1_000, null) as NavState.Guiding
        assertFalse(back.rerouting)
        assertEquals(3_000L, back.reroutedAtMs)
        val later = NavGuidance.onNavInfo(back, info(), 4_000, 0, 1_000, null) as NavState.Guiding
        assertEquals(3_000L, later.reroutedAtMs)
    }

    @Test
    fun percorsoCambiatoSenzaReroutingVisto() {
        val g0 = NavGuidance.onNavInfo(routing, info(changed = true), 1_000, 0, 1_000, null) as NavState.Guiding
        // Il primo NavInfo con routeChanged non è un ricalcolo
        assertNull(g0.reroutedAtMs)
        val g1 = NavGuidance.onNavInfo(g0, info(changed = true), 2_000, 0, 1_000, null) as NavState.Guiding
        assertEquals(2_000L, g1.reroutedAtMs)
    }

    @Test
    fun navInfoDopoArrivoOStopNonRiaccende() {
        val arrived = NavState.Arrived("Duomo", 1)
        assertSame(arrived, NavGuidance.onNavInfo(arrived, info(), 2, 0, 0, null))
        assertSame(NavState.Idle, NavGuidance.onNavInfo(NavState.Idle, info(), 2, 0, 0, null))
        val g = NavGuidance.onNavInfo(routing, info(), 1, 0, 0, null)
        assertSame(g, NavGuidance.onNavInfo(g, info(state = NavGuidance.SDK_STOPPED), 2, 0, 0, null))
    }

    @Test
    fun prossimoPassoDiversoDaQuelloCorrente() {
        val g = NavGuidance.onNavInfo(routing, info(remaining = listOf(left, round)), 1, 0, 0, null) as NavState.Guiding
        assertEquals(round, g.next)
    }

    @Test
    fun percorsoNelloStato() {
        val route = NavRoute(1, listOf(GeoPoint(45.0, 9.0), GeoPoint(45.001, 9.0)))
        val g = NavGuidance.onNavInfo(routing, info(), 1, 0, 0, route) as NavState.Guiding
        assertEquals(route, g.route)
        val route2 = route.copy(version = 2)
        assertEquals(route2, (NavGuidance.withRoute(g, route2) as NavState.Guiding).route)
        assertSame(NavState.Idle, NavGuidance.withRoute(NavState.Idle, route2))
    }

    @Test
    fun polilineaTagliataDallaPosizione() {
        val pts = listOf(GeoPoint(45.0, 9.0), GeoPoint(45.001, 9.0), GeoPoint(45.002, 9.0), GeoPoint(45.002, 9.001))
        // A metà del secondo segmento, un po' a lato
        val rest = NavGuidance.remainingFrom(pts, GeoPoint(45.0015, 9.00002))
        assertEquals(3, rest.size)
        assertEquals(45.0015, rest[0].lat, 1e-6)
        assertEquals(9.0, rest[0].lng, 1e-9)
        assertEquals(pts[2], rest[1])
        assertEquals(pts[3], rest[2])
        // Oltre la fine: resta l'ultimo punto
        assertEquals(1, NavGuidance.remainingFrom(pts, GeoPoint(45.003, 9.002)).size)
        // Senza posizione o con un solo punto: tutto
        assertEquals(pts, NavGuidance.remainingFrom(pts, null))
        assertEquals(pts.take(1), NavGuidance.remainingFrom(pts.take(1), GeoPoint(45.0, 9.0)))
    }

    @Test
    fun distanzaApprossimata() {
        // 0,001 gradi di latitudine sono circa 111 m
        assertEquals(111.3, NavGuidance.distanceM(GeoPoint(45.0, 9.0), GeoPoint(45.001, 9.0)), 0.5)
    }

    @Test
    fun andataERitorno_laRicercaInAvantiNonSaltaSulRitorno() {
        // Andata verso nord di 500 m e ritorno 8 m più a est: i due tratti sono vicinissimi
        val out = listOf(GeoPoint(45.0, 9.0), GeoPoint(45.0025, 9.0), GeoPoint(45.0045, 9.0))
        val back = listOf(GeoPoint(45.0045, 9.0001), GeoPoint(45.0025, 9.0001), GeoPoint(45.0, 9.0001))
        val pts = out + back
        // Posizione sull'andata, a metà fra i due tratti (4 m da ciascuno, poco più verso il ritorno)
        val here = GeoPoint(45.001, 9.000052)
        val global = NavGuidance.remainingFrom(pts, here)
        // La ricerca su tutto aggancia il ritorno: resta solo un pezzo del ritorno
        assertTrue(global.size <= 3)
        // In avanti con la direzione verso nord: resta l'andata, l'inversione e il ritorno intero
        val (ahead, seg) = NavGuidance.remainingAhead(pts, here, 0, bearingDeg = 2f)
        assertEquals(0, seg)
        assertEquals(pts.size, ahead.size)
        assertEquals(pts.last(), ahead.last())
        // Dopo l'inversione, verso sud, nello stesso punto: il ritorno
        val (back2, seg2) = NavGuidance.remainingAhead(pts, here, 3, bearingDeg = 181f)
        assertEquals(4, seg2)
        assertEquals(2, back2.size)
    }

    @Test
    fun ricercaInAvanti_suggerimentoVecchioSiCorreggeSeLaPosizioneEAltrove() {
        val pts = (0..40).map { GeoPoint(45.0 + it * 0.001, 9.0) }   // 4,4 km verso nord
        // Suggerimento al tratto 0 ma posizione al tratto 30 (oltre la finestra di 1,5 km)
        val (rest, seg) = NavGuidance.remainingAhead(pts, GeoPoint(45.0305, 9.0), 0)
        assertEquals(30, seg)
        assertEquals(pts.last(), rest.last())
        assertEquals(pts.size - 30, rest.size)
        // Suggerimento fuori misura: si normalizza
        assertEquals(30, NavGuidance.remainingAhead(pts, GeoPoint(45.0305, 9.0), 999).second)
        assertEquals(pts to 0, NavGuidance.remainingAhead(pts, null, 5))
    }

    @Test
    fun guidaFermaDallSdk_chiusaDopoTreControlli() {
        assertFalse(NavGuidance.guidanceLost(0))
        assertFalse(NavGuidance.guidanceLost(NavGuidance.GUIDANCE_OFF_TICKS - 1))
        assertTrue(NavGuidance.guidanceLost(NavGuidance.GUIDANCE_OFF_TICKS))
    }

    @Test fun arrivalEnd_countsFromTheLens_cappedAt20s() {
        val a = 1_000_000L
        // Nessuna richiesta della lente: 8 s dall'arrivo
        assertEquals(a + NavGuidance.ARRIVED_HOLD_MS, NavGuidance.arrivalEndAt(a, 0L))
        // "Sei arrivato" sulla lente 6 s dopo l'arrivo: 8 s da lì
        assertEquals(a + 14_000, NavGuidance.arrivalEndAt(a, a + 6_000 + NavGuidance.ARRIVED_HOLD_MS))
        // Mai oltre 20 s dall'arrivo
        assertEquals(a + NavGuidance.ARRIVED_MAX_HOLD_MS, NavGuidance.arrivalEndAt(a, a + 60_000))
    }
}
