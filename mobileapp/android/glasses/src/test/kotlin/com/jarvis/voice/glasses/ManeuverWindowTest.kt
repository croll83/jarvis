package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.ManeuverWindow.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Finestra di manovra della 0.7.3 (DESIGN-navigazione.md, sezione 10): apertura col più corto dei
 * due anticipi (20 s e la distanza del modo), chiusura solo dopo il passaggio della manovra,
 * manovre vicine fuse, lente tenuta fra due manovre troppo vicine, avvio, ricalcolo, arrivo,
 * durata massima.
 */
class ManeuverWindowTest {

    private val start = 1_000_000L
    private val later = start + 60_000L

    private fun ManeuverWindow.at(
        now: Long,
        distance: Int?,
        time: Int?,
        speed: Float? = null,
        walking: Boolean = false,
        rerouted: Long? = null,
        rerouting: Boolean = false,
        arrived: Boolean = false,
        queued: Boolean = false,
        key: String? = "passo:1",
    ) = update(now, distance, time, speed, walking, start, rerouted, rerouting, arrived, queued, key)

    /**
     * Percorso con passi lunghi [spacingM] a velocità costante [mps], un giro al secondo, partito
     * da un pezzo (niente primi 10 s). Risponde con lo stato di ogni secondo.
     */
    private fun drive(spacingM: List<Int>, mps: Float, w: ManeuverWindow = ManeuverWindow()): List<ManeuverWindow.State> {
        val out = ArrayList<ManeuverWindow.State>()
        var t = later
        for ((i, len) in spacingM.withIndex()) {
            var d = len.toFloat()
            while (d > 0f) {
                out += w.at(t, Math.round(d), Math.round(d / mps), speed = mps, key = "passo:$i")
                d -= mps
                t += 1_000
            }
        }
        return out
    }

    @Test fun town_opensWithTheShorterLead() {
        val w = ManeuverWindow()
        // 290 m e 36 s: con la regola vecchia aperta (300 m), ora chiusa (tempo oltre 20 s)
        assertFalse(w.at(later, 290, 36, speed = 8f).open)
        assertFalse(w.at(later + 1_000, 250, 25, speed = 8f).open)
        val s = w.at(later + 2_000, 160, 19, speed = 8f)
        assertTrue(s.open)
        assertEquals(Reason.MANEUVER, s.reason)
    }

    @Test fun town_distanceCapsTheTimeLead() {
        // 18 s ma 450 m (strada di città percorsa veloce sotto i 40 km/h di isteresi): ancora chiusa
        val w = ManeuverWindow()
        assertFalse(w.at(later, 450, 18, speed = 10f).open)
        assertTrue(w.at(later + 1_000, 290, 12, speed = 10f).open)
    }

    @Test fun walking_shortLead() {
        val w = ManeuverWindow()
        // A piedi: 55 m ma 40 s, chiusa (prima si apriva sotto i 60 m)
        assertFalse(w.at(later, 55, 40, speed = 1.4f, walking = true).open)
        assertTrue(w.at(later + 1_000, 28, 20, speed = 1.4f, walking = true).open)
    }

    @Test fun imminent_opensAlways() {
        val w = ManeuverWindow()
        assertTrue(w.at(later, 400, 8, speed = 30f).open)
        val w2 = ManeuverWindow()
        assertTrue(w2.at(later, 25, null, walking = true).open)
    }

    @Test fun fastRoad_800m_withSpeedHysteresis() {
        val w = ManeuverWindow()
        assertTrue(w.at(later, 780, 20, speed = 16f).open)     // 57 km/h: strada veloce
        assertEquals(800, w.thresholdM(walking = false))
        w.at(later + 1_000, 2_000, 140, speed = 12.5f, key = "passo:2")   // 45 km/h: resta veloce
        assertEquals(800, w.thresholdM(walking = false))
        w.at(later + 2_000, 2_000, 200, speed = 10f, key = "passo:2")     // 36 km/h: torna città
        assertEquals(300, w.thresholdM(walking = false))
    }

    @Test fun openUntilTheManeuverPasses_thenPostWait_thenClosesIfFar() {
        val w = ManeuverWindow()
        assertTrue(w.at(later, 150, 18, speed = 8f, key = "passo:3").open)
        // Il tempo stimato cresce (coda): resta aperta per la stessa manovra
        assertTrue(w.at(later + 1_000, 140, 45, speed = 0f, key = "passo:3").open)
        // Manovra passata: passo nuovo lontano, ancora aperta per 3 s
        assertTrue(w.at(later + 2_000, 600, 70, speed = 8f, key = "passo:4").open)
        assertTrue(w.at(later + 4_000, 584, 68, speed = 8f, key = "passo:4").open)
        val closed = w.at(later + 5_000, 576, 67, speed = 8f, key = "passo:4")
        assertFalse(closed.open)
        assertEquals(47, closed.untilOpenS)
    }

    @Test fun closeManeuvers_merge() {
        val w = ManeuverWindow()
        assertTrue(w.at(later, 100, 12, speed = 8f, key = "passo:3").open)
        // Passo nuovo a 29 s: la FM starebbe chiusa 9 s (sotto i 10): un tratto solo
        for (i in 1..10) assertTrue("t=$i", w.at(later + i * 1_000L, 240 - i * 8, 29 - i, speed = 8f, key = "passo:4").open)
    }

    @Test fun denseCityRoute_150m_neverCloses() {
        // P1 bis del 15/12: manovre ogni 150-200 m a 30 km/h, un solo tratto di mappa piena
        val states = drive(listOf(400, 150, 160, 150, 200, 150, 170), mps = 30f / 3.6f)
        val firstOpen = states.indexOfFirst { it.open }
        assertTrue(firstOpen >= 0)
        assertTrue(states.drop(firstOpen).all { it.open })
    }

    @Test fun denseCityRoute_350m_closesAbout19s() {
        // Manovre ogni 350 m a 30 km/h (42 s): circa 19 s di FM chiusa fra una e l'altra
        val states = drive(listOf(350, 350, 350, 350), mps = 30f / 3.6f)
        val runs = closedRuns(states)
        // La prima corsa è il tratto prima della prima apertura; poi una per intervallo
        assertEquals(4, runs.size)
        for (r in runs.drop(1)) assertTrue("chiusa $r s", r in 17..21)
        // Lente tenuta in "solo vicino alle manovre": intervallo troppo corto per chiudere la sessione
        val closed = states.dropWhile { !it.open }.filter { !it.open }
        assertTrue(closed.all { it.keepLens })
    }

    @Test fun sparseRoute_lensOff_thenReopenedEarly() {
        // Ogni 600 m a 30 km/h (72 s): lente spenta fra le manovre, riaperta 25 s prima della svolta
        val states = drive(listOf(600, 600, 600), mps = 30f / 3.6f)
        val afterFirst = states.dropWhile { !it.open }.dropWhile { it.open }
        val gap = afterFirst.takeWhile { !it.open }
        assertTrue(gap.size > 40)
        val off = gap.count { !it.keepLens }
        assertTrue("spenta $off s", off >= 15)
        // Gli ultimi secondi prima della FM: lente già riaperta
        assertTrue(gap.takeLast(5).all { it.keepLens })
        assertTrue(gap.first().untilOpenS!! > 40)
    }

    @Test fun noKey_closesByTimeHysteresis() {
        val w = ManeuverWindow()
        assertTrue(w.at(later, 150, 18, speed = 8f, key = null).open)
        assertTrue(w.at(later + 1_000, 200, 28, speed = 8f, key = null).open)
        assertFalse(w.at(later + 2_000, 600, 70, speed = 8f, key = null).open)
    }

    @Test fun estimateFromDistance_whenTimeUnknown() {
        val w = ManeuverWindow()
        assertEquals(36, w.estimateS(300, null, walking = false))
        assertEquals(21, w.estimateS(30, null, walking = true))
        assertEquals(12, w.estimateS(300, 12, walking = false))
        assertNull(w.estimateS(null, null, walking = false))
        assertFalse(w.at(later, 300, null, speed = 8f).open)
        assertTrue(w.at(later + 1_000, 150, null, speed = 8f).open)
    }

    @Test fun unknownDistanceAndTime_closed() {
        assertFalse(ManeuverWindow().at(later, null, null).open)
    }

    @Test fun firstTenSecondsAfterStart_andAfterReroute() {
        val w = ManeuverWindow()
        assertEquals(Reason.START, w.at(start + 9_000, 5_000, 600).reason)
        assertFalse(w.at(start + 10_000, 5_000, 600).open)
        val rr = later
        assertEquals(Reason.REROUTE, w.at(rr + 3_000, 5_000, 600, rerouted = rr).reason)
        assertFalse(w.at(rr + 11_000, 5_000, 600, rerouted = rr).open)
    }

    @Test fun startWithNearManeuver_staysOpenAfterTenSeconds() {
        val w = ManeuverWindow()
        assertTrue(w.at(start + 1_000, 300, 36, speed = 8f).open)
        // Fine dei 10 s a 27 s dalla manovra: chiusa solo 7 s, quindi resta aperta
        assertTrue(w.at(start + 10_000, 220, 27, speed = 8f).open)
        assertTrue(w.at(start + 15_000, 180, 22, speed = 8f).open)
    }

    @Test fun reroutingAndArrival_open() {
        val w = ManeuverWindow()
        assertEquals(Reason.REROUTING, w.at(later, 5_000, 600, rerouting = true).reason)
        assertEquals(Reason.ARRIVED, w.at(later + 1_000, null, null, arrived = true).reason)
        assertTrue(w.at(later + 1_000, null, null, arrived = true).open)
    }

    @Test fun maxContinuousDuration_thenReleaseFor10s_onlyWithSomethingQueued() {
        val w = ManeuverWindow()
        // Fermi al semaforo a 100 m dalla svolta con un contenuto in coda: la FM resta aperta 60 s,
        // poi si rilascia 10 s
        var t = later
        while (t < later + 60_000) {
            assertTrue("t=${t - later}", w.at(t, 100, 15, speed = 0f, queued = true).open)
            t += 1_000
        }
        val released = w.at(later + 60_000, 100, 15, speed = 0f, queued = true)
        assertFalse(released.open)
        assertTrue(released.released)
        assertFalse(w.at(later + 69_000, 100, 15, speed = 0f, queued = true).open)
        assertTrue(w.at(later + 70_000, 100, 15, speed = 0f, queued = true).open)
    }

    @Test fun nothingQueued_neverReleased() {
        val w = ManeuverWindow()
        for (i in 0..180) assertTrue("t=$i s", w.at(later + i * 1_000L, 100, 15, speed = 0f).open)
        assertTrue(w.at(later + 181_000, 100, 15, speed = 0f, queued = true).released)
    }

    @Test fun imminentManeuver_neverReleased() {
        val w = ManeuverWindow()
        var t = later
        while (t < later + 60_000) {
            w.at(t, 100, 15, speed = 0f, queued = true)
            t += 1_000
        }
        assertTrue(w.at(later + 60_000, 50, 8, speed = 6f, queued = true).open)
        val w2 = ManeuverWindow()
        t = later
        while (t <= later + 60_000) {
            w2.at(t, 100, 15, speed = 0f, queued = true)
            t += 1_000
        }
        assertTrue(w2.at(later + 62_000, 40, 6, speed = 6f, queued = true).open)
    }

    @Test fun arrivalIsNeverReleased() {
        val w = ManeuverWindow(ManeuverWindow.Config(maxOpenMs = 5_000))
        for (i in 0..20) assertTrue(w.at(later + i * 1_000L, null, null, arrived = true).open)
    }

    @Test fun reset_forgetsState() {
        val w = ManeuverWindow()
        w.at(later, 700, 50, speed = 20f)
        w.at(later + 1_000, 100, 10, speed = 20f)
        w.reset()
        assertEquals(300, w.thresholdM(walking = false))
        assertFalse(w.at(later + 2_000, 900, 110, speed = 8f, key = "passo:9").open)
    }

    /** Durate (in giri) delle corse di FM chiusa. */
    private fun closedRuns(states: List<ManeuverWindow.State>): List<Int> {
        val runs = ArrayList<Int>()
        var n = 0
        for (s in states) {
            if (!s.open) n++ else if (n > 0) { runs += n; n = 0 }
        }
        if (n > 0) runs += n
        return runs
    }
}
