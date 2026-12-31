package com.jarvis.voice.mobile.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ingresso in attesa e azione della notifica (review della 0.6.2, punto 6). */
class PendingStartTest {

    private var now = 100_000L
    private fun gate() = PendingStart<GlassesLink.Mode>(ttlMs = 15_000, echoMs = 3_000, clock = { now })

    @Test fun parked_isTakenOnce_withinTtl() {
        val g = gate()
        g.park(GlassesLink.Mode.LIVE)
        now += 2_000
        assertEquals(GlassesLink.Mode.LIVE, g.take())
        assertNull(g.take())
    }

    @Test fun parked_expires() {
        val g = gate()
        g.park(GlassesLink.Mode.TURN)
        now += 15_000
        assertNull(g.take())
    }

    @Test fun notificationFirst_dropsTheParkedOne() {
        // L'azione della notifica avvia per prima: il riarmo dopo non deve ripartire
        val g = gate()
        g.park(GlassesLink.Mode.LIVE)
        g.onStarted()
        assertNull(g.take())
        assertFalse(g.notificationIsEcho(busy = true))
    }

    @Test fun rearmFirst_notificationRightAfter_isAnEcho() {
        // Il riarmo avvia la live in attesa, poi arriva l'ingresso della notifica: non la chiude
        val g = gate()
        g.park(GlassesLink.Mode.LIVE)
        assertEquals(GlassesLink.Mode.LIVE, g.take())
        now += 50
        assertTrue(g.notificationIsEcho(busy = true))
        // Senza nulla in corso non è un'eco: si avvia normalmente
        assertFalse(g.notificationIsEcho(busy = false))
        // Più tardi è un tocco vero (chiude o fa avanzare)
        now += 3_000
        assertFalse(g.notificationIsEcho(busy = true))
    }

    @Test fun noPending_neverEcho() {
        assertFalse(gate().notificationIsEcho(busy = true))
    }

    /** Il menu Casa non vuole il microfono: parte appena c'è il service; una live resta in attesa. */
    @Test fun ready_keepsWhatCannotStartYet() {
        val g = gate()
        g.park(GlassesLink.Mode.LIVE)
        assertNull(g.take { it == GlassesLink.Mode.HOME })
        assertEquals(GlassesLink.Mode.LIVE, g.take())
        g.park(GlassesLink.Mode.HOME)
        assertEquals(GlassesLink.Mode.HOME, g.take { it == GlassesLink.Mode.HOME })
    }
}
