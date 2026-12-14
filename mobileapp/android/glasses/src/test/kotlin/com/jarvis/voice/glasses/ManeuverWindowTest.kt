package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.ManeuverWindow.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Finestra di manovra: tempo o distanza per modo, avvio, ricalcolo, arrivo, durata massima. */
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
    ) = update(now, distance, time, speed, walking, start, rerouted, rerouting, arrived, queued)

    @Test fun walking_distanceAloneNotEnough_timeOpens() {
        val w = ManeuverWindow()
        // A piedi 200 m e 2,5 minuti: chiusa (la sola distanza a 300 m la terrebbe aperta)
        assertFalse(w.at(later, 200, 150, speed = 1.4f, walking = true).open)
        // 70 m ma 50 s: ancora chiusa
        assertFalse(w.at(later + 1_000, 70, 50, speed = 1.4f, walking = true).open)
        // 55 m: sotto i 60 m a piedi
        assertTrue(w.at(later + 2_000, 55, 40, speed = 1.4f, walking = true).open)
    }

    @Test fun walking_timeUnder25sOpens() {
        val w = ManeuverWindow()
        val s = w.at(later, 80, 24, speed = 3.5f, walking = true)
        assertTrue(s.open)
        assertEquals(Reason.MANEUVER, s.reason)
    }

    @Test fun town_300m() {
        val w = ManeuverWindow()
        assertFalse(w.at(later, 320, 40, speed = 8f).open)
        assertTrue(w.at(later + 1_000, 290, 36, speed = 8f).open)
    }

    @Test fun fastRoad_800m_withSpeedHysteresis() {
        val w = ManeuverWindow()
        assertTrue(w.at(later, 780, 50, speed = 16f).open)     // 57 km/h: strada veloce
        assertEquals(800, w.thresholdM(walking = false))
        w.at(later + 1_000, 2_000, 140, speed = 12.5f)          // 45 km/h: resta veloce
        assertEquals(800, w.thresholdM(walking = false))
        w.at(later + 2_000, 2_000, 200, speed = 10f)            // 36 km/h: torna città
        assertEquals(300, w.thresholdM(walking = false))
    }

    @Test fun exitHysteresis_staysOpenJustAboveThreshold() {
        val w = ManeuverWindow()
        assertTrue(w.at(later, 290, 40, speed = 8f).open)
        // Il tempo stimato oscilla: 310 m e 27 s restano dentro (soglie allargate del 20%)
        assertTrue(w.at(later + 1_000, 310, 27, speed = 8f).open)
        // Manovra passata: distanza e tempo del passo nuovo ben oltre
        assertFalse(w.at(later + 2_000, 900, 110, speed = 8f).open)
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
            assertTrue("t=${t - later}", w.at(t, 100, 90, speed = 0f, queued = true).open)
            t += 1_000
        }
        val released = w.at(later + 60_000, 100, 90, speed = 0f, queued = true)
        assertFalse(released.open)
        assertTrue(released.released)
        assertFalse(w.at(later + 69_000, 100, 90, speed = 0f, queued = true).open)
        assertTrue(w.at(later + 70_000, 100, 90, speed = 0f, queued = true).open)
    }

    @Test fun nothingQueued_neverReleased() {
        val w = ManeuverWindow()
        // In coda al semaforo senza niente in attesa: la mappa resta, niente chiusura ogni minuto
        for (i in 0..180) assertTrue("t=$i s", w.at(later + i * 1_000L, 100, 90, speed = 0f).open)
        // Arriva un contenuto dopo 3 minuti: rilascio subito (non imminente)
        assertTrue(w.at(later + 181_000, 100, 90, speed = 0f, queued = true).released)
    }

    @Test fun imminentManeuver_neverReleased() {
        val w = ManeuverWindow()
        var t = later
        while (t < later + 60_000) {
            w.at(t, 100, 90, speed = 0f, queued = true)
            t += 1_000
        }
        // A 8 s dalla svolta il rilascio non scatta, anche con qualcosa in coda
        assertTrue(w.at(later + 60_000, 50, 8, speed = 6f, queued = true).open)
        // Rilascio in corso e la svolta diventa imminente: la FM torna aperta
        val w2 = ManeuverWindow()
        t = later
        while (t <= later + 60_000) {
            w2.at(t, 100, 90, speed = 0f, queued = true)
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
        w.reset()
        assertEquals(300, w.thresholdM(walking = false))
    }
}
