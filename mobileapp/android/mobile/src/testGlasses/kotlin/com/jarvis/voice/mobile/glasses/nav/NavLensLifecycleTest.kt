package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.mobile.glasses.nav.NavLensLifecycle.Change
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Confine fra due navigazioni per la lente (0.7.3, P1 bis del 15/12): una pulizia per navigazione
 * anche quando l'Idle in mezzo non si vede (avvio da una guida, da un arrivo, da un errore; Idle
 * breve saltato dallo StateFlow; pilota fermo in un'apertura lunga).
 */
class NavLensLifecycleTest {

    @Test fun fiveNavigations_oneCleanupEach_evenWithoutIdle() {
        val l = NavLensLifecycle()
        // Fermi
        assertEquals(Change.None, l.observe(0, false))
        // 1: calcolo, guida, stop (Idle visto)
        assertEquals(Change.Started(1, null), l.observe(1, true))
        repeat(10) { assertEquals(Change.None, l.observe(1, true)) }
        assertEquals(Change.Ended(1), l.observe(1, false))
        assertEquals(Change.None, l.observe(1, false))
        // 2: guida, poi avvio della 3 dalla guida (niente Idle)
        assertEquals(Change.Started(2, null), l.observe(2, true))
        assertEquals(Change.Started(3, 2), l.observe(3, true))
        // 3 finisce in errore, l'errore scade (non più attiva)
        repeat(5) { assertEquals(Change.None, l.observe(3, true)) }
        assertEquals(Change.Ended(3), l.observe(3, false))
        // 4: avvio dall'errore della 3 mentre il pilota era fermo: il primo giro vede già la 4
        assertEquals(Change.Started(4, null), l.observe(4, true))
        // 5: la 4 finisce con un Idle breve che il pilota non vede, e la 5 parte
        assertEquals(Change.Started(5, 4), l.observe(5, true))
        assertEquals(Change.Ended(5), l.observe(5, false))
        assertNull(l.current)
        // Una pulizia per ogni inizio e per ogni fine vista, mai due per lo stesso confine
        assertEquals(5, l.started)
        assertEquals(8, l.cleanups)
    }

    @Test fun idOfAnOldNavigationAfterTheEnd_doesNotRestart() {
        val l = NavLensLifecycle()
        l.observe(7, true)
        l.observe(7, false)
        // Stato vecchio letto in ritardo: niente di nuovo finché non torna attiva
        assertEquals(Change.None, l.observe(7, false))
        assertEquals(Change.Started(7, null), l.observe(7, true))
    }
}
