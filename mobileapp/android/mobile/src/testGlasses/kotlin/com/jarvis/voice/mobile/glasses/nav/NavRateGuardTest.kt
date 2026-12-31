package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guardia contro i cicli stretti (0.7.4). P2 del 15/12: all'arrivo il contatore dei fotogrammi è
 * passato da 587 a 7822 in un secondo, circa 50.000 disegni negli 8 s dell'arrivo di ogni
 * navigazione ("disegno 0 ms").
 */
class NavRateGuardTest {

    @Test fun allowsUpToTheLimitPerWindow() {
        val g = NavRateGuard(4)
        repeat(4) { assertTrue(g.tryAcquire(1_000L + it)) }
        assertFalse(g.tryAcquire(1_010))
        assertEquals(2_000L, g.nextAllowedAt(1_010))
        // Finestra scorrevole: a 2000 il primo esce
        assertTrue(g.tryAcquire(2_000))
        assertFalse(g.tryAcquire(2_000))
        assertEquals(5L, g.allowed)
        assertEquals(2L, g.denied)
        assertEquals(2L, g.takeDeniedSinceLast())
        assertEquals(0L, g.takeDeniedSinceLast())
    }

    @Test fun normalPace_neverBraked() {
        // Ritmo normale della lente: due fotogrammi al secondo (cadenza 500 ms) per dieci minuti
        val g = NavRateGuard(4)
        var t = 0L
        repeat(1_200) {
            assertTrue(g.tryAcquire(t))
            t += 500
        }
        assertEquals(0L, g.denied)
    }

    @Test fun arrivalTightLoop_cappedAtFourRendersPerSecond() {
        // Come nel P2: il pilota sveglia ogni 0,17 ms (6000 giri al secondo) per gli 8 s dell'arrivo
        // e ogni giro vuole ridisegnare. Senza guardia 48.000 disegni, con la guardia al più 4 al secondo
        val g = NavRateGuard(4)
        var renders = 0
        var nowUs = 0L
        while (nowUs < 8_000_000L) {
            if (g.tryAcquire(nowUs / 1_000)) renders++
            nowUs += 166
        }
        assertTrue("disegni $renders", renders <= 4 * 8 + 4)
        assertTrue("disegni $renders", renders >= 4 * 8)
        assertTrue(g.denied > 40_000)
    }

    @Test fun pilotLoopGuard_waitsInsteadOfSpinning() {
        // Il pilota con la guardia dei giri: se non passa aspetta fino a nextAllowedAt. Con le
        // sveglie a vuoto continue fa al più 40 giri al secondo
        val g = NavRateGuard(40)
        var now = 0L
        var loops = 0
        while (now < 10_000L) {
            if (!g.tryAcquire(now)) {
                now = maxOf(g.nextAllowedAt(now), now + 1)
                g.tryAcquire(now)
            }
            // Sveglia "fra 0 ms": nessun tempo fra un giro e l'altro se non quello della guardia
            loops++
        }
        assertTrue("giri $loops", loops <= 40 * 10 + 40)
    }

    @Test fun reset_clearsCounters() {
        val g = NavRateGuard(1)
        assertTrue(g.tryAcquire(0))
        assertFalse(g.tryAcquire(1))
        g.reset()
        assertEquals(0L, g.allowed)
        assertEquals(0L, g.denied)
        assertTrue(g.tryAcquire(2))
    }
}
