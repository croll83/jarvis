package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ritmo degli invii della mappa (sezione 9): numeri di P1 del 15/12. */
class NavLensPacerTest {

    private val t0 = 1_000_000L

    /** Invii in fila, ognuno partito dopo il precedente secondo il ritmo. */
    private fun NavLensPacer.sends(vararg ms: Long, ok: Boolean = true, start: Long = t0): Long {
        var t = start
        for (d in ms) {
            t = maxOf(t, nextSendAt())
            onSend(t, d, ok)
            t += d
        }
        return t
    }

    @Test fun noData_oneFps() {
        val p = NavLensPacer()
        assertEquals(1_000L, p.intervalMs())
        assertEquals(0L, p.nextSendAt())
        assertFalse(p.reduced)
    }

    @Test fun fastLink_twoFps() {
        val p = NavLensPacer()
        p.sends(300, 320, 280, 310, 290)
        assertEquals(500L, p.intervalMs())
    }

    @Test fun secondSessionOfP1_oneFps() {
        // 510-587 ms: la seconda sessione di P1
        val p = NavLensPacer()
        p.sends(510, 587, 567, 531, 629)
        assertEquals(1_000L, p.intervalMs())
        assertFalse(p.reduced)
    }

    @Test fun firstSessionOfP1_slowAndNeverBackToBack() {
        // 4059, 4709, 4311, 4010 ms: la prima sessione di P1
        val p = NavLensPacer()
        val end = p.sends(4_059, 4_709, 4_311, 4_010)
        assertTrue(p.reduced)
        val p50 = p.p50()!!
        assertEquals(4_059L, p50)
        // 0,5 fotogrammi al secondo al più, e comunque 1,25 volte la mediana dall'inizio
        assertEquals((p50 * 1.25).toLong(), p.intervalMs())
        // Mai uno subito dietro l'altro: pausa dopo la fine
        assertTrue(p.nextSendAt() >= end + 1_000)
    }

    @Test fun timeout_pausesThreeSeconds_andTwoInARowGoReduced() {
        val p = NavLensPacer()
        p.onSend(t0, 5_000, ok = false)
        assertEquals(t0 + 5_000 + 3_000, p.nextSendAt())
        assertFalse(p.reduced)
        p.onSend(t0 + 8_000, 5_000, ok = false)
        assertTrue(p.reduced)
        assertEquals(2, p.timeouts)
        // Un invio riuscito azzera i timeout di fila
        p.onSend(t0 + 16_000, 400, ok = true)
        assertEquals(0, p.timeouts)
    }

    @Test fun quickFailure_isNotATimeout() {
        val p = NavLensPacer()
        p.onSend(t0, 30, ok = false)
        assertEquals(0, p.timeouts)
        assertEquals(t0 + 1_000, p.nextSendAt())
    }

    @Test fun reduced_exitsWithHysteresis() {
        val p = NavLensPacer()
        p.sends(2_000, 2_000, 2_000)
        assertTrue(p.reduced)
        p.sends(1_300, 1_300, 1_300, 1_300, 1_300)
        assertTrue(p.reduced)            // sopra 1,2 s resta
        p.sends(600, 600, 600, 600, 600)
        assertFalse(p.reduced)
    }

    @Test fun latency_andLead() {
        val p = NavLensPacer()
        assertEquals(1_000L, p.latencyMs())
        p.onLinkChanged(true)
        assertEquals(600L, p.latencyMs())
        p.onLinkChanged(false)
        assertEquals(3_000L, p.latencyMs())    // al più 3 s
        p.sends(500, 520, 540)
        assertEquals(520L, p.latencyMs())
        assertEquals(520L + p.intervalMs() / 2, p.leadMs())
        // Timeout esclusi dal ritardo
        p.onSend(t0 + 100_000, 5_000, ok = false)
        assertEquals(520L, p.latencyMs())
    }

    @Test fun recreate_afterTwentySlowSeconds_withCooldownAndMax() {
        val p = NavLensPacer()
        val end = p.sends(4_000, 4_000, 4_000, 4_000, 4_000, 4_000, 4_000)
        assertTrue(end - t0 >= 20_000)
        assertTrue(p.shouldRecreate(end))
        p.onRecreated(end)
        assertEquals(1, p.recreations)
        assertFalse(p.shouldRecreate(end))
        // Ancora lenta subito dopo: niente prima del raffreddamento
        val end2 = p.sends(4_000, 4_000, 4_000, 4_000, 4_000, 4_000, start = end)
        assertFalse(p.shouldRecreate(end2))
        assertTrue(p.shouldRecreate(end + 120_000))
    }

    @Test fun recreate_notWhenFast() {
        val p = NavLensPacer()
        val end = p.sends(600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600, 600)
        assertFalse(p.shouldRecreate(end + 60_000))
    }

    @Test fun linkChange_resetsSamplesOnly() {
        val p = NavLensPacer()
        p.sends(4_000, 4_000, 4_000)
        assertTrue(p.reduced)
        assertTrue(p.light)
        p.onLinkChanged(true)
        // Misure da capo, ma ridotta, leggeri e ultimo invio restano finché le misure nuove non dicono altro
        assertEquals(null, p.p50())
        assertTrue(p.reduced)
        assertTrue(p.light)
        assertTrue(p.nextSendAt() > 0L)
        assertEquals(2_000L, p.intervalMs())
        p.sends(400, 420, 410, start = p.nextSendAt())
        assertFalse(p.reduced)
        assertFalse(p.light)
    }

    @Test fun linkFlap_keepsPauseAfterTimeout() {
        // Review della 0.7.1, punto 12: un cambio di collegamento non cancella la pausa dopo un timeout
        val p = NavLensPacer()
        p.onSend(t0, 5_000, ok = false)
        val pause = t0 + 5_000 + 3_000
        assertEquals(pause, p.nextSendAt())
        p.onLinkChanged(true)
        p.onLinkChanged(false)
        assertTrue(p.nextSendAt() >= pause)
    }

    @Test fun reduced_slowsTheCadence() {
        // Review della 0.7.1, punto 11: [600, 700, 800, 5000, 5000] = ridotta, e allora uno ogni 2 s
        val p = NavLensPacer()
        p.onSend(t0, 600, ok = true)
        p.onSend(t0 + 2_000, 700, ok = true)
        p.onSend(t0 + 4_000, 800, ok = true)
        p.onSend(t0 + 6_000, 5_000, ok = false)
        p.onSend(t0 + 14_000, 5_000, ok = false)
        assertTrue(p.reduced)
        assertEquals(800L, p.p50())
        assertEquals(2_000L, p.intervalMs())
    }

    @Test fun twoFps_onlyWhenAllowed() {
        // Batteria degli occhiali: fuori dalla finestra di manovra uno al secondo anche col collegamento veloce
        val p = NavLensPacer()
        p.sends(300, 320, 280, 310, 290)
        p.fastAllowed = false
        assertEquals(1_000L, p.intervalMs())
        p.fastAllowed = true
        assertEquals(500L, p.intervalMs())
    }

    @Test fun light_onSlowLink_untilMeasuredFast() {
        val p = NavLensPacer()
        assertFalse(p.light)
        p.onLinkChanged(false)
        assertTrue(p.light)
        // P1 seconda sessione (0,5-0,6 s) anche se il collegamento si chiama LOW: si torna alla 3D
        p.sends(510, 587, 567)
        assertFalse(p.light)
        // 3D che rallenta oltre 1,2 s: di nuovo leggeri (isteresi fra 0,8 e 1,2 s)
        p.sends(1_300, 1_300, 1_300, start = p.nextSendAt())
        assertTrue(p.light)
        p.sends(1_000, 1_000, 1_000, 1_000, 1_000, start = p.nextSendAt())
        assertTrue(p.light)
        p.sends(700, 700, 700, 700, 700, start = p.nextSendAt())
        assertFalse(p.light)
    }

    @Test fun stripText_usesItsOwnInterval() {
        // Banda della live con testo nuovo: il ritmo delle card (1 s), non quello della mappa lenta
        val p = NavLensPacer()
        p.sends(1_400, 1_400, 1_400)
        assertFalse(p.reduced)
        val last = p.nextSendAt()
        assertTrue(p.nextSendAt(1_000) < last)
    }

    @Test fun lead_nearManeuver_isOnlyTheLatency() {
        val p = NavLensPacer()
        p.sends(500, 520, 540)
        assertEquals(p.latencyMs(), p.leadMs(nearManeuver = true))
        assertEquals(p.leadMs(), p.leadMs(nearManeuver = false))
    }
}
