package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.glasses.GlassesInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Regola dei 500 m, stima, distanze e mezzi della navigazione a voce (DESIGN-nav-voce.md 3.5, 3.4.3). */
class NavModeRuleTest {

    @Test fun regolaDei500Metri() {
        assertEquals(NavModeRule.Choice(NavTravelMode.WALKING, NavModeRule.Why.NEAR), NavModeRule.choose(null, 499))
        assertEquals(NavModeRule.Choice(NavTravelMode.DRIVING, NavModeRule.Why.FAR), NavModeRule.choose(null, 500))
        assertEquals(NavModeRule.Choice(NavTravelMode.DRIVING, NavModeRule.Why.UNKNOWN), NavModeRule.choose(null, null))
        // il mezzo detto vince sempre, vicino o lontano
        assertEquals(NavModeRule.Choice(NavTravelMode.CYCLING, NavModeRule.Why.SPOKEN), NavModeRule.choose(NavTravelMode.CYCLING, 100))
        assertEquals(NavModeRule.Choice(NavTravelMode.WALKING, NavModeRule.Why.SPOKEN), NavModeRule.choose(NavTravelMode.WALKING, 20_000))
        assertEquals(NavModeRule.Choice(NavTravelMode.DRIVING, NavModeRule.Why.SPOKEN), NavModeRule.choose(NavTravelMode.DRIVING, null))
        assertEquals(listOf("spoken", "near", "far", "unknown", "changed"), NavModeRule.Why.entries.map { it.wire })
    }

    @Test fun stima() {
        // piedi: 350 m * 1,3 / 80 m/min = 5,69 -> 6
        assertEquals(6, NavModeRule.etaMin(350, NavTravelMode.WALKING))
        // bici: 3000 * 1,3 / 250 = 15,6 -> 16
        assertEquals(16, NavModeRule.etaMin(3_000, NavTravelMode.CYCLING))
        // auto fino a 5 km a 25 km/h: 820 * 1,4 / 416,7 = 2,76 -> 3
        assertEquals(3, NavModeRule.etaMin(820, NavTravelMode.DRIVING))
        // auto fino a 30 km a 45 km/h: 10000 * 1,4 / 750 = 18,7 -> 19
        assertEquals(19, NavModeRule.etaMin(10_000, NavTravelMode.DRIVING))
        // auto oltre a 80 km/h: 100 km * 1,4 / 1333,3 = 105
        assertEquals(105, NavModeRule.etaMin(100_000, NavTravelMode.DRIVING))
        // almeno un minuto, null senza distanza
        assertEquals(1, NavModeRule.etaMin(0, NavTravelMode.WALKING))
        assertEquals(1, NavModeRule.etaMin(10, NavTravelMode.DRIVING))
        assertNull(NavModeRule.etaMin(null, NavTravelMode.WALKING))
        // esatto: 80 m a piedi senza fattore sarebbe 1 minuto; 4800 m / 1,3 ... intero senza errori di arrotondamento
        assertEquals(78, NavModeRule.etaMin(4_800, NavTravelMode.WALKING))
    }

    @Test fun formatoDelleDistanze() {
        assertEquals("0 m", NavModeRule.formatDistance(0))
        assertEquals("350 m", NavModeRule.formatDistance(347))
        assertEquals("350 m", NavModeRule.formatDistance(345))
        assertEquals("990 m", NavModeRule.formatDistance(994))
        assertEquals("1,0 km", NavModeRule.formatDistance(995))
        assertEquals("1,2 km", NavModeRule.formatDistance(1_234))
        assertEquals("9,9 km", NavModeRule.formatDistance(9_949))
        assertEquals("10 km", NavModeRule.formatDistance(9_960))
        assertEquals("12 km", NavModeRule.formatDistance(12_345))
        assertEquals("0 m", NavModeRule.formatDistance(-5))
    }

    @Test fun mezziEdEtichette() {
        assertEquals("In auto", NavModeRule.label(NavTravelMode.DRIVING))
        assertEquals("A piedi", NavModeRule.label(NavTravelMode.WALKING))
        assertEquals("In bici", NavModeRule.label(NavTravelMode.CYCLING))
        for (m in NavTravelMode.entries) assertEquals(m, NavModeRule.fromWire(NavModeRule.wire(m)))
        assertEquals("cycling", NavModeRule.wire(NavTravelMode.CYCLING))
        assertNull(NavModeRule.fromWire("bici"))
        assertNull(NavModeRule.fromWire(null))
    }

    @Test fun cicloDelloSwipe() {
        // ordine auto, piedi, bici; destra e giù avanti, sinistra e su indietro, in giro
        assertEquals(NavTravelMode.WALKING, NavModeRule.next(NavTravelMode.DRIVING, GlassesInput.Direction.RIGHT))
        assertEquals(NavTravelMode.CYCLING, NavModeRule.next(NavTravelMode.WALKING, GlassesInput.Direction.DOWN))
        assertEquals(NavTravelMode.DRIVING, NavModeRule.next(NavTravelMode.CYCLING, GlassesInput.Direction.RIGHT))
        assertEquals(NavTravelMode.CYCLING, NavModeRule.next(NavTravelMode.DRIVING, GlassesInput.Direction.LEFT))
        assertEquals(NavTravelMode.WALKING, NavModeRule.next(NavTravelMode.CYCLING, GlassesInput.Direction.UP))
    }

    @Test fun distanzaInLineaDAria() {
        val a = GeoPoint(45.4642, 9.1900)
        val b = GeoPoint(45.4642 + 350 / 111_195.0, 9.1900)
        assertEquals(350.0, NavModeRule.distanceM(a, b).toDouble(), 2.0)
        assertEquals(0, NavModeRule.distanceM(a, a))
    }
}
