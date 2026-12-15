package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.mobile.glasses.nav.NavLinkPolicy.Input
import com.jarvis.voice.mobile.glasses.nav.NavLinkPolicy.Why
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Collegamento veloce solo con la mappa sulla lente (0.7.4). P2 del 15/12: MEDIUM chiesto per minuti
 * con la lente spenta ("lente=0/0ko"), batteria degli occhiali circa 30% l'ora.
 */
class NavLinkPolicyTest {

    private val p = NavLinkPolicy(NavLinkPolicy.Config(prefetchS = 4, releaseAfterMs = 3_000))

    private fun at(now: Long, map: Boolean = false, opening: Boolean = false, due: Int? = null, allowed: Boolean = true) =
        p.decide(Input(now, allowed, map, opening, due))

    @Test fun mapOnLens_holds() {
        assertEquals(Why.MAP_ON_LENS, at(0, map = true))
        assertEquals(Why.OPENING, at(500, opening = true))
    }

    @Test fun darkOrOff_releasedAfterTheTail() {
        assertEquals(Why.MAP_ON_LENS, at(0, map = true))
        // La lente diventa nera o si spegne: 3 s di coda, poi niente
        assertEquals(Why.TAIL, at(1_000))
        assertEquals(Why.TAIL, at(2_999))
        assertEquals(Why.NONE, at(3_000))
        assertEquals(Why.NONE, at(60_000))
    }

    @Test fun prefetchFourSecondsBeforeTheMap() {
        assertEquals(Why.NONE, at(0, due = 10))
        assertEquals(Why.NONE, at(1_000, due = 5))
        assertEquals(Why.PREFETCH, at(2_000, due = 4))
        assertEquals(Why.PREFETCH, at(5_000, due = 0))
        assertEquals(Why.MAP_ON_LENS, at(6_000, map = true))
    }

    @Test fun notAllowed_neverHolds_evenWithTheMap() {
        // Preferenza spenta, "Solo voce", occhiali piegati o tolti
        assertEquals(Why.NONE, at(0, map = true, allowed = false))
        assertEquals(Why.NONE, at(1, opening = true, due = 0, allowed = false))
        // Niente coda da una mappa vista prima del divieto
        assertEquals(Why.MAP_ON_LENS, at(10, map = true))
        assertEquals(Why.NONE, at(20, allowed = false))
        assertEquals(Why.NONE, at(30))
    }

    @Test fun maneuversOnly_cityStretch_holdsOnlyNearTheMap() {
        // "Solo vicino alle manovre", manovre ogni 600 m a 30 km/h (sezione 10.4): circa 24 s di
        // finestra più 5 s di mappa in anticipo, circa 43 s di lente spenta. Passo da 1 s per 3 manovre
        var held = 0
        var dark = 0
        var heldWhileDark = 0
        val period = 72
        for (t in 0 until period * 3) {
            val inCycle = t % period
            val untilOpen = 48 - inCycle            // la finestra si apre a 48 s dall'inizio del ciclo
            val mapDue = (untilOpen - 5).takeIf { it >= 0 }
            val mapOn = inCycle >= 43                // 5 s prima della finestra e per tutta la finestra
            val why = at(t * 1_000L, map = mapOn, due = mapDue)
            if (why != Why.NONE) held++
            if (!mapOn) {
                dark++
                if (why != Why.NONE && why != Why.PREFETCH && why != Why.TAIL) heldWhileDark++
            }
        }
        assertEquals(0, heldWhileDark)
        // Per ciclo: 29 s di mappa, 4 s di anticipo, 3 s di coda (dopo la chiusura, a inizio ciclo)
        assertTrue("tenuto $held s su ${period * 3}", held <= (29 + 4 + 3) * 3)
        assertTrue("lente spenta $dark s", dark >= 42 * 3)
    }
}
