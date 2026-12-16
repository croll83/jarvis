package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.glasses.LayeredLensArbiter
import com.jarvis.voice.glasses.LensArbiterInput
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.LensNavMode
import com.jarvis.voice.glasses.NavLensInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lente nera fra le manovre e dopo l'arrivo (prova su strada del 16/12): coda, attesa del collegamento, invii. */
class NavDarkPolicyTest {

    private val t0 = 1_000_000L
    private val tail = NavDarkPolicy.Config().tailMs

    // ── coda dopo la fine ──

    @Test fun tailAfterTheArrival_thenClosed() {
        val d = NavDarkPolicy()
        assertEquals(t0 + tail, d.onNavEnded(t0, enabled = true, lensUp = true, arrivalShown = true, dark = false))
        assertTrue(d.tail(t0, lensUp = true))
        assertTrue(d.tail(t0 + tail - 1, lensUp = true))
        assertFalse(d.tail(t0 + tail, lensUp = true))
        assertFalse(d.tail(t0 + tail + 1, lensUp = true))
    }

    @Test fun tailOnlyWhenTheLensWasOursAndNothingElse() {
        val d = NavDarkPolicy()
        // Fermata a mappa accesa ("Ferma"): come prima. Già nera: resta nera
        assertNull(d.onNavEnded(t0, enabled = true, lensUp = true, arrivalShown = false, dark = false))
        assertEquals(t0 + tail, d.onNavEnded(t0, enabled = true, lensUp = true, arrivalShown = false, dark = true))
        // "Sei arrivato" chiuso col medio (sessione finita), preferenza spenta o "mappa sempre"
        assertNull(d.onNavEnded(t0, enabled = true, lensUp = false, arrivalShown = true, dark = false))
        assertNull(d.onNavEnded(t0, enabled = false, lensUp = true, arrivalShown = true, dark = true))
        assertFalse(d.tail(t0, lensUp = true))
    }

    @Test fun sessionGoneDuringTheTail_neverComesBack() {
        val d = NavDarkPolicy()
        d.onNavEnded(t0, enabled = true, lensUp = true, arrivalShown = true, dark = false)
        assertFalse(d.tail(t0 + 5_000, lensUp = false))
        // Sessione riaperta da altro (una live) e finita: la coda non riprende
        assertFalse(d.tail(t0 + 6_000, lensUp = true))
    }

    // ── prima mappa dopo il nero ──

    @Test fun firstMapWaitsForTheFastLink_atMostTwoSeconds() {
        val d = NavDarkPolicy()
        assertTrue(d.holdMap(t0, fastSinceMs = 0, possible = true))
        assertTrue(d.holdMap(t0 + 1_999, fastSinceMs = 0, possible = true))
        assertFalse(d.holdMap(t0 + 2_000, fastSinceMs = 0, possible = true))
        assertFalse(d.holdMap(t0 + 3_000, fastSinceMs = 0, possible = true))
        // Mappa arrivata: al prossimo nero l'attesa riparte
        d.onShown()
        assertTrue(d.holdMap(t0 + 60_000, fastSinceMs = 0, possible = true))
        d.cancelHold()
        assertTrue(d.holdMap(t0 + 90_000, fastSinceMs = 0, possible = true))
    }

    @Test fun withThePrefetchOrWithoutTheBoost_noWait() {
        val d = NavDarkPolicy()
        // L'anticipo di 4 s ha già alzato il collegamento
        assertFalse(d.holdMap(t0, fastSinceMs = t0 - 2_000, possible = true))
        // Appena salito: mezzo secondo
        assertTrue(d.holdMap(t0, fastSinceMs = t0 - 100, possible = true))
        assertFalse(d.holdMap(t0 + 400, fastSinceMs = t0 - 100, possible = true))
        // Preferenza spenta, rifiutato, arrivo
        assertFalse(NavDarkPolicy().holdMap(t0, fastSinceMs = 0, possible = false))
    }

    // ── card nera non mandata ──

    @Test fun darkSendFails_retriedOncePerSecond_thenGivesUp() {
        val d = NavDarkPolicy()
        assertTrue(d.canSendDark(t0))
        assertFalse(d.onDarkFailed(t0))
        assertFalse(d.canSendDark(t0 + 999))
        assertTrue(d.canSendDark(t0 + 1_000))
        assertFalse(d.onDarkFailed(t0 + 1_000))
        assertTrue(d.onDarkFailed(t0 + 2_000))
        // Un invio riuscito azzera il conto
        d.onShown()
        assertTrue(d.canSendDark(t0 + 2_000))
        assertFalse(d.onDarkFailed(t0 + 2_000))
    }

    // ── un tratto lungo, con le classi vere ──

    @Test fun longStretch_oneDarkCard_noDrawing_linkReleased_mapBackInTime() {
        val arbiter = LayeredLensArbiter()
        val link = NavLinkPolicy()
        val map = LensCard("", kind = LensCard.Kind.NAV, navSeq = 1, tag = "nav")
        val dark = LensCard("", kind = LensCard.Kind.NAV, navSeq = -1, tag = "nav:nera")
        var shown: LensCard? = null
        val sends = mutableListOf<Pair<Int, String>>()
        val drawn = mutableListOf<Int>()
        val fast = mutableListOf<Int>()
        // Manovra 3 a 5 s, poi la 4 due minuti dopo (a 30 km/h: 1 km)
        for (s in 0..140) {
            val now = t0 + s * 1_000L
            val third = s < 5
            val toStep = if (third) 5 - s else 125 - s
            if (toStep < 0) break
            // Si disegna lontano dalla manovra? Solo se la mappa può tornare a breve
            val draw = third || !NavDarkPolicy.mapFar(arbiter.lastWindow.untilOpenS, arbiter.reopenLeadS) || arbiter.lastWindow.open
            if (draw) drawn += s
            val d = arbiter.decide(LensArbiterInput(now, NavLensInput(
                full = map.takeIf { draw }, strip = null, distanceToStepM = toStep * 8, timeToStepS = toStep, speedMps = 8.3f,
                walking = false, startedAtMs = t0 - 60_000, reroutedAtMs = null, rerouting = false, arrived = false,
                mode = LensNavMode.MANEUVERS_ONLY, maneuverKey = if (third) "passo:3" else "passo:4", dark = dark, keepDark = true,
            )))
            val card = d.card
            assertTrue("s=$s: la sessione non si chiude mai", card != null)
            if (card != shown) {
                sends += s to card!!.tag
                shown = card
            }
            val due = arbiter.lastWindow.untilOpenS?.let { (it - arbiter.reopenLeadS).coerceAtLeast(0) }
            if (link.decide(NavLinkPolicy.Input(now, allowed = true, mapOnLens = shown === map, opening = false, mapDueInS = due)) != NavLinkPolicy.Why.NONE) fast += s
        }
        // Mappa, una card nera sola, mappa di nuovo 25 s prima della manovra (5 s prima della finestra)
        assertEquals(listOf(0 to "nav", 8 to "nav:nera", 100 to "nav"), sends)
        // Nel nero nessun disegno, fino a poco prima del ritorno
        assertTrue(drawn.none { it in 10..96 })
        assertTrue(drawn.contains(98))
        // Collegamento veloce rilasciato nel nero e richiesto 4 s prima della mappa
        assertTrue(fast.none { it in 11..95 })
        assertTrue(fast.containsAll((96..100).toList()))
    }

    // ── nero che non serve a nessuno ──

    private fun north(m: Int) = GeoPoint(45.0 + m / 111_320.0, 9.0)

    @Test fun parked_darkIsLeftAfterFiveMinutes_andNotWhileMoving() {
        val d = NavDarkPolicy()
        // In marcia (5 m/s) per 20 minuti: mai
        for (s in 0..1_200) assertFalse("s=$s", d.idle(t0 + s * 1_000L, worn = true, point = north(s * 5)))
        // Parcheggiata: il GPS balla di qualche metro
        val p0 = t0 + 1_200_000L
        for (s in 1..285) assertFalse("fermo da $s s", d.idle(p0 + s * 1_000L, worn = true, point = north(6_000 + s % 8)))
        assertTrue(d.idle(p0 + 310_000, worn = true, point = north(6_003)))
        assertTrue(d.idle)
        // Di nuovo in marcia: l'anticipo del collegamento torna
        assertFalse(d.idle(p0 + 320_000, worn = true, point = north(6_120)))
        assertFalse(d.idle)
    }

    @Test fun aMapInBetweenRestartsTheCount_andNoFixCountsAsStill() {
        val d = NavDarkPolicy()
        assertFalse(d.idle(t0, worn = true, point = null))
        assertFalse(d.idle(t0 + 200_000, worn = true, point = null))
        d.notDark()
        assertFalse(d.idle(t0 + 400_000, worn = true, point = null))
        assertTrue(d.idle(t0 + 700_000, worn = true, point = null))
        d.reset()
        assertFalse(d.idle)
    }

    @Test fun glassesTakenOff_darkIsLeft_aBlinkDoesNot() {
        val d = NavDarkPolicy()
        assertFalse(d.idle(t0, worn = false, point = north(0)))
        assertFalse(d.idle(t0 + 5_000, worn = null, point = north(0)))
        assertFalse(d.idle(t0 + 12_000, worn = false, point = north(0)))
        assertFalse(d.idle(t0 + 21_000, worn = false, point = north(0)))
        assertTrue(d.idle(t0 + 22_000, worn = false, point = north(0)))
        assertFalse(d.idle(t0 + 23_000, worn = true, point = north(0)))
    }

    // ── i quattro tratti della prova su strada ──

    /**
     * Tratti con la lente spenta del 16/12 (note strada-20261216-1215): 68, 124, 53 e 293 s, con in
     * mezzo la mappa per 21, 29 e 23 s. Con il nero: una card nera per tratto, sessione mai chiusa né
     * "ferma", collegamento veloce giù, e la mappa sulla lente quando la FM si apre.
     */
    @Test fun roadOf16December_fourStretches() {
        val arbiter = LayeredLensArbiter()
        val link = NavLinkPolicy()
        val idle = NavDarkPolicy()
        val map = LensCard("", kind = LensCard.Kind.NAV, navSeq = 1, tag = "nav")
        val dark = LensCard("", kind = LensCard.Kind.NAV, navSeq = -1, tag = "nav:nera")
        // Secondi delle manovre: fine del nero + 25 s (5 di anticipo, 20 di finestra); il nero
        // comincia 3 s dopo la manovra passata
        val blacks = listOf(68, 124, 53, 293)
        val maneuvers = mutableListOf(20)
        for (b in blacks) maneuvers += maneuvers.last() + 3 + b + 25
        var shown: LensCard? = null
        var now = t0
        val stretches = mutableListOf<Int>()
        var darkSends = 0
        var darkS = 0
        var fastInDark = 0
        for (s in 0 until maneuvers.last()) {
            now = t0 + s * 1_000L
            val next = maneuvers.indexOfFirst { it > s }
            val toStep = maneuvers[next] - s
            val full = arbiter.lastWindow.open || !NavDarkPolicy.mapFar(arbiter.lastWindow.untilOpenS, arbiter.reopenLeadS)
            fun decide(draw: Boolean) = arbiter.decide(LensArbiterInput(now, NavLensInput(
                full = map.takeIf { draw }, strip = null, distanceToStepM = toStep * 7, timeToStepS = toStep, speedMps = 7f,
                walking = false, startedAtMs = t0 - 60_000, reroutedAtMs = null, rerouting = false, arrived = false,
                mode = LensNavMode.MANEUVERS_ONLY, maneuverKey = "passo:$next", dark = dark, keepDark = true,
            )))
            var card = decide(full || s == 0).card
            // Giro in più del pilota quando la finestra si apre senza un fotogramma
            if (card === dark && (arbiter.lastWindow.open || arbiter.lastWindow.reopening)) card = decide(true).card
            assertTrue("s=$s: la sessione non si chiude mai", card != null)
            if (card === dark) {
                if (shown !== dark) { darkSends++; stretches += 0 }
                stretches[stretches.lastIndex]++
                darkS++
                assertFalse("s=$s", idle.idle(now, worn = true, point = north(s * 7)))
            } else {
                idle.notDark()
            }
            if (toStep <= 20) assertTrue("s=$s, manovra fra $toStep s: mappa sulla lente", card === map)
            shown = card
            val due = arbiter.lastWindow.untilOpenS?.let { (it - arbiter.reopenLeadS).coerceAtLeast(0) }
            val why = link.decide(NavLinkPolicy.Input(now, allowed = true, mapOnLens = shown === map, opening = false, mapDueInS = due))
            if (shown === dark && why != NavLinkPolicy.Why.NONE) fastInDark++
        }
        assertEquals(blacks, stretches)
        assertEquals(4, darkSends)
        assertEquals(538, darkS)
        // Solo la coda (3 s) e l'anticipo (4 s) di ogni tratto
        assertTrue("collegamento veloce nel nero: $fastInDark s", fastInDark <= 4 * 8)
    }
}
