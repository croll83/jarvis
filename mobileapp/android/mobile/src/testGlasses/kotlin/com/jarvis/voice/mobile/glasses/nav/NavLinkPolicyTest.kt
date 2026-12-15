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

    private fun at(
        now: Long, map: Boolean = false, opening: Boolean = false, due: Int? = null, allowed: Boolean = true,
        requested: Boolean = false, overlay: Boolean = false,
    ) = p.decide(Input(now, allowed, map, opening, due, requested, overlay))

    /** Richieste e rilasci (passaggi da NONE a tenuto e viceversa) in una sequenza di decisioni. */
    private fun switches(whys: List<Why>): Int =
        whys.zipWithNext().count { (a, b) -> (a == Why.NONE) != (b == Why.NONE) }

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

    @Test fun prefetch_oscillatingEstimate_neverDropsAndRequestsAgain() {
        // Review della 0.7.4, punto 2a: stima a 1 Hz che oscilla fra 4 e 5 s. Prima: PREFETCH,
        // NONE, PREFETCH a ogni secondo (rilascio e richiesta)
        val whys = (0 until 10).map { t -> at(t * 1_000L, due = if (t % 2 == 0) 4 else 5) }
        assertTrue(whys.toString(), whys.all { it == Why.PREFETCH })
        // L'anticipo finisce con la stima oltre 4 + 3 s; il collegamento resta finché il tratto su
        // LOW durerebbe meno di 8 s (stima sotto i 12 s)
        assertEquals(Why.PREFETCH, at(10_000, due = 7))
        assertEquals(Why.SHORT_GAP, at(11_000, due = 8))
        assertEquals(Why.NONE, at(12_000, due = 12))
    }

    @Test fun prefetch_cancelledEarly_heldAtLeastSixSeconds() {
        // Anticipo partito, poi la stima salta lontano (rallentamento, ricalcolo): niente rilascio
        // un secondo dopo la richiesta
        assertEquals(Why.PREFETCH, at(0, due = 4))
        assertEquals(Why.PREFETCH, at(1_000, due = 30))
        assertEquals(Why.PREFETCH, at(5_999, due = 30))
        assertEquals(Why.NONE, at(6_000, due = 30))
    }

    @Test fun shortDarkStretch_tenSeconds_noReleaseNoRequest() {
        // Review della 0.7.4, punto 2b: lente nera di 10 s fra due manovre vicine (ManeuverWindow
        // la tiene nera sotto i 15 s). Mappa fino a t=5, nera da 6 a 15, mappa da 16
        val whys = (0..25).map { t ->
            val map = t <= 5 || t >= 16
            at(t * 1_000L, map = map, due = if (map) null else 16 - t)
        }
        assertTrue(whys.toString(), whys.none { it == Why.NONE })
        assertEquals(0, switches(whys))
    }

    @Test fun longDarkStretch_releasedOnceRequestedOnce() {
        // Tratto nero di 30 s: su LOW circa 30 - 3 - 4 = 23 s, vale il rilascio
        val whys = (0..45).map { t ->
            val map = t <= 5 || t >= 36
            at(t * 1_000L, map = map, due = if (map) null else 36 - t)
        }
        assertEquals(2, switches(whys))
        assertEquals(Why.TAIL, whys[7])
        assertEquals(Why.NONE, whys[8])
        assertEquals(Why.PREFETCH, whys[32])
    }

    @Test fun shortGap_neverRequestsFromLow() {
        // Il tratto breve tiene solo un collegamento già chiesto: da LOW la richiesta parte con l'anticipo
        assertEquals(Why.NONE, at(0, due = 10))
        assertEquals(Why.NONE, at(1_000, due = 9))
        assertEquals(Why.PREFETCH, at(5_000, due = 4))
    }

    @Test fun reopenRequested_holdsBeforeTheLensOpens() {
        // Review della 0.7.4, punto 1: "Hey Meta" con la lente spenta, MEDIUM dal primo segnale
        // (Meta AI tiene la lente 2-4 s), non al giro dopo l'apertura
        assertEquals(Why.NONE, at(0))
        assertEquals(Why.REQUESTED, at(1_000, requested = true))
        assertEquals(Why.OPENING, at(4_000, opening = true))
        assertEquals(Why.MAP_ON_LENS, at(5_000, map = true))
    }

    @Test fun overlayOnTheMap_keepsTheLink() {
        // Review della 0.7.4, punto 4: "Avvio Jarvis Live?" (8 s) o "Fermo la navigazione?" (10 s)
        // sopra la mappa con "mappa sempre": niente rilascio dopo 3 s e richiesta al ritorno della mappa
        val whys = (0..15).map { t -> at(t * 1_000L, map = t < 2 || t > 12, overlay = t in 2..12) }
        assertTrue(whys.toString(), whys.none { it == Why.NONE })
        // Poi la coda come sempre (una card senza la mappa sotto la decide il chiamante: overlay=false)
        assertEquals(Why.TAIL, at(16_000))
        assertEquals(Why.NONE, at(19_000))
    }
}
