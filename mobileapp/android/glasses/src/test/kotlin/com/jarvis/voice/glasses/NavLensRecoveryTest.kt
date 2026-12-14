package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.DefaultNavLensRecovery.Companion.CONTESTED_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regola comune della ripresa della lente (DESIGN-navigazione.md, sezione 2). */
class NavLensRecoveryTest {

    private val t0 = 9_000_000L

    private fun input(
        now: Long,
        navActive: Boolean = true,
        lensUp: Boolean = false,
        wanted: Boolean = true,
        open: Boolean = true,
        donned: Boolean = true,
        connected: Boolean = true,
        call: Boolean = false,
        heyMeta: Boolean = false,
        capturing: Boolean = false,
        window: Boolean = false,
    ) = NavRecoveryInput(now, navActive, lensUp, wanted, open, donned, connected, call, heyMeta, capturing, window)

    @Test fun notLost_opensAtOnce() {
        // Prima apertura, o "solo manovre" che riaccende la lente: niente attesa
        assertEquals(NavRecoveryAction.Reopen, DefaultNavLensRecovery().next(input(t0)))
    }

    @Test fun noNav_lensUp_notWanted_none() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.OTHER_SESSION)
        assertEquals(NavRecoveryAction.None, r.next(input(t0, navActive = false)))
        assertEquals(NavRecoveryAction.None, r.next(input(t0, lensUp = true)))
        assertEquals(NavRecoveryAction.None, r.next(input(t0, wanted = false)))
    }

    @Test fun lost_outsideWindow_8s() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.OTHER_SESSION)
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 8_000), r.next(input(t0 + 1_000)))
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 8_000), r.next(input(t0 + 7_999)))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 8_000)))
    }

    @Test fun lost_insideWindow_2s() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.OTHER_SESSION)
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 2_000), r.next(input(t0 + 500, window = true)))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 2_000, window = true)))
    }

    @Test fun lost_windowOpensDuringWait_shortensTo2s() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.ERROR)
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 8_000), r.next(input(t0 + 1_000)))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 3_000, window = true)))
    }

    @Test fun blocks_inOrder() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.DEVICE)
        val now = t0 + 20_000
        assertEquals(NavRecoveryAction.Blocked(LensBlock.FOLDED), r.next(input(now, open = false, donned = false, connected = false)))
        assertEquals(NavRecoveryAction.Blocked(LensBlock.DISCONNECTED), r.next(input(now, connected = false, donned = false)))
        assertEquals(NavRecoveryAction.Blocked(LensBlock.DOFFED), r.next(input(now, donned = false)))
        assertEquals(NavRecoveryAction.Blocked(LensBlock.PHONE_CALL), r.next(input(now, call = true, heyMeta = true)))
        assertEquals(NavRecoveryAction.Blocked(LensBlock.CAPTURE), r.next(input(now, capturing = true, heyMeta = true)))
        assertEquals(NavRecoveryAction.Blocked(LensBlock.HEY_META), r.next(input(now, heyMeta = true)))
    }

    @Test fun blockEnded_wait2sMore() {
        // Occhiali piegati 30 s: riaperti e indossati, nuova sessione dopo 2 s
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.DEVICE)
        assertEquals(NavRecoveryAction.Blocked(LensBlock.FOLDED), r.next(input(t0 + 30_000, open = false)))
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 32_000), r.next(input(t0 + 30_500)))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 32_000)))
    }

    @Test fun callEnded_normalModePlus2s() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.OTHER_SESSION)
        assertEquals(NavRecoveryAction.Blocked(LensBlock.PHONE_CALL), r.next(input(t0 + 40_000, call = true)))
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 42_000), r.next(input(t0 + 41_000)))
    }

    @Test fun contested_afterTwoQuickReclosures() {
        val r = DefaultNavLensRecovery()
        r.onLensShown(t0)                                   // prima apertura
        r.onLensLost(t0 + 60_000, LensLossCause.OTHER_SESSION) // caduta dopo un minuto: non conta
        r.onLensShown(t0 + 68_000)                          // riapertura
        r.onLensLost(t0 + 70_000, LensLossCause.OTHER_SESSION) // richiusa dopo 2 s: prima
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 78_000), r.next(input(t0 + 71_000)))
        r.onLensShown(t0 + 78_000)
        r.onLensLost(t0 + 81_000, LensLossCause.OTHER_SESSION) // richiusa dopo 3 s: seconda
        val c = r.next(input(t0 + 82_000))
        assertEquals(NavRecoveryAction.Contested(t0 + 81_000 + CONTESTED_MS), c)
        assertTrue(r.contested(t0 + 82_000))
        // Scaduta la contesa: regola normale (8 s dalla caduta già passati)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 81_000 + CONTESTED_MS)))
        assertFalse(r.contested(t0 + 81_000 + CONTESTED_MS))
    }

    @Test fun contested_notAfterSlowReclosure() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.OTHER_SESSION)
        r.onLensShown(t0 + 8_000)
        r.onLensLost(t0 + 10_000, LensLossCause.OTHER_SESSION)  // rapida: 1
        r.onLensShown(t0 + 18_000)
        r.onLensLost(t0 + 40_000, LensLossCause.OTHER_SESSION)  // lenta: azzera
        r.onLensShown(t0 + 48_000)
        r.onLensLost(t0 + 50_000, LensLossCause.OTHER_SESSION)  // rapida: 1
        assertEquals(NavRecoveryAction.WaitUntil(t0 + 58_000), r.next(input(t0 + 51_000)))
    }

    @Test fun contested_physicalLossesDoNotCount() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.DEVICE)
        r.onLensShown(t0 + 5_000)
        r.onLensLost(t0 + 6_000, LensLossCause.DEVICE)
        r.onLensShown(t0 + 12_000)
        r.onLensLost(t0 + 13_000, LensLossCause.DEVICE)
        assertFalse(r.next(input(t0 + 14_000)) is NavRecoveryAction.Contested)
    }

    @Test fun contested_endsAtNextManeuverWindow() {
        val r = contestedAt(t0)
        assertTrue(r.next(input(t0 + 1_000)) is NavRecoveryAction.Contested)
        // La finestra che si apre dopo la contesa la toglie (2 s dalla caduta già passati)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 5_000, window = true)))
    }

    @Test fun contested_duringOpenWindow_waitsForTheNextOne() {
        val r = DefaultNavLensRecovery()
        r.next(input(t0 - 10_000, window = true))   // finestra già aperta
        r.onLensLost(t0 - 9_000, LensLossCause.OTHER_SESSION)
        r.onLensShown(t0 - 7_000)
        r.onLensLost(t0 - 5_000, LensLossCause.OTHER_SESSION)
        r.onLensShown(t0 - 3_000)
        r.onLensLost(t0, LensLossCause.OTHER_SESSION)
        assertTrue(r.next(input(t0 + 1_000, window = true)) is NavRecoveryAction.Contested)
        r.next(input(t0 + 2_000, window = false))
        assertFalse(r.next(input(t0 + 20_000, window = true)) is NavRecoveryAction.Contested)
    }

    @Test fun resume_clearsContestAndReopensNow() {
        val r = contestedAt(t0)
        r.onResumeRequested(t0 + 1_000)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 1_000)))
    }

    @Test fun resume_stillRespectsBlocks() {
        val r = contestedAt(t0)
        r.onResumeRequested(t0 + 1_000)
        assertEquals(NavRecoveryAction.Blocked(LensBlock.FOLDED), r.next(input(t0 + 1_000, open = false)))
    }

    @Test fun wearer_hiddenUntilNextWindow() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.WEARER)
        assertTrue(r.hidden)
        // L'arbitro con la mappa nascosta non vuole la lente
        assertEquals(NavRecoveryAction.HiddenUntilWindow, r.next(input(t0 + 20_000, wanted = false)))
        // Finestra di manovra: la mappa torna, dopo i 2 s dalla caduta (già passati)
        assertTrue(r.onWindow(t0 + 30_000, true))
        assertFalse(r.hidden)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 30_000, window = true)))
    }

    @Test fun hide_duringWindow_staysHiddenUntilNextOne() {
        val r = DefaultNavLensRecovery()
        assertFalse(r.onWindow(t0, true))
        r.onHideRequested(t0 + 1_000)
        assertFalse(r.onWindow(t0 + 2_000, true))
        assertTrue(r.hidden)
        assertFalse(r.onWindow(t0 + 3_000, false))
        assertTrue(r.onWindow(t0 + 40_000, true))
        assertFalse(r.hidden)
    }

    @Test fun hidden_butLiveWantsLens_reopens() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.WEARER)
        r.onUserOpen(t0 + 3_000)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 3_000, wanted = true)))
        assertTrue(r.hidden)
    }

    @Test fun shown_resetsLoss() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.ERROR)
        r.onLensShown(t0 + 8_000)
        assertEquals(NavRecoveryAction.None, r.next(input(t0 + 9_000, lensUp = true)))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 9_000)))
    }

    @Test fun reset_forgetsEverything() {
        val r = contestedAt(t0)
        r.onHideRequested(t0)
        r.reset()
        assertFalse(r.hidden)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 1)))
    }

    private fun contestedAt(t: Long): DefaultNavLensRecovery {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t - 30_000, LensLossCause.OTHER_SESSION)
        r.onLensShown(t - 22_000)
        r.onLensLost(t - 20_000, LensLossCause.OTHER_SESSION)
        r.onLensShown(t - 5_000)
        r.onLensLost(t, LensLossCause.OTHER_SESSION)
        assertTrue(r.contested(t))
        return r
    }
}
