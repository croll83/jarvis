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
        key: String? = null,
        arrived: Boolean = false,
    ) = NavRecoveryInput(now, navActive, lensUp, wanted, open, donned, connected, call, heyMeta, capturing, window, key, arrived)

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

    // ── dopo P1 del 15/12 (DESIGN-navigazione.md, sezione 9) ──

    @Test fun wearer_quickClosures_neverContested() {
        // Il medio della Neural Band chiude l'app: due chiusure rapide non sono una lente contesa
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0, "passo:13", true)
        r.onResumeRequested(t0)
        r.onLensShown(t0 + 3_000)
        r.onLensLost(t0 + 11_000, LensLossCause.WEARER)
        r.onManeuver(t0 + 300_000, "passo:14", true)
        assertFalse(r.hidden)
        r.onLensShown(t0 + 302_000)
        r.onLensLost(t0 + 310_000, LensLossCause.WEARER)
        assertFalse(r.contested(t0 + 310_000))
        assertTrue(r.hidden)
        assertEquals(NavRecoveryAction.HiddenUntilWindow, r.next(input(t0 + 311_000, wanted = false, window = true, key = "passo:14")))
    }

    @Test fun hiddenInWindow_nextStepWithWindowStillOpen_returns() {
        val r = DefaultNavLensRecovery()
        r.next(input(t0, window = true, key = "passo:14", lensUp = true))
        r.onLensLost(t0 + 1_000, LensLossCause.WEARER)
        // Stesso passo, finestra sempre aperta: resta nascosta
        assertEquals(NavRecoveryAction.HiddenUntilWindow, r.next(input(t0 + 20_000, wanted = false, window = true, key = "passo:14")))
        // Passo nuovo, finestra mai chiusa: torna (2 s dalla caduta già passati)
        assertTrue(r.onManeuver(t0 + 26_000, "passo:15", true))
        assertFalse(r.hidden)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 26_000, window = true, key = "passo:15")))
    }

    @Test fun hiddenInWindow_sameStepWindowFlicker_staysHidden() {
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0, "passo:5", true)
        r.onHideRequested(t0 + 1_000)
        assertFalse(r.onManeuver(t0 + 2_000, "passo:5", false))
        assertFalse(r.onManeuver(t0 + 5_000, "passo:5", true))   // chiusa 3 s: oscillazione
        assertTrue(r.hidden)
        assertFalse(r.onManeuver(t0 + 6_000, "passo:5", false))
        // Chiusa a lungo sullo stesso passo (tratto lungo) e poi riaperta: torna
        assertTrue(r.onManeuver(t0 + 6_000 + DefaultNavLensRecovery.REARM_CLOSED_MS, "passo:5", true))
    }

    @Test fun hiddenOutsideWindow_returnsWhenWindowOpensSameStep() {
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0, "passo:4", false)
        r.onHideRequested(t0)
        assertFalse(r.onManeuver(t0 + 30_000, "passo:4", false))
        assertTrue(r.onManeuver(t0 + 60_000, "passo:4", true))
    }

    @Test fun arrival_clearsHiddenAndContest_reopensAtOnce() {
        val r = contestedAt(t0)
        r.onHideRequested(t0 + 1_000)
        assertTrue(r.onManeuver(t0 + 2_000, NAV_ARRIVED, true, arrived = true))
        assertFalse(r.contested(t0 + 2_000))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 2_000, window = true, key = NAV_ARRIVED, arrived = true)))
    }

    /**
     * P1 bis del 15/12, 03:32:05-11: "Sei arrivato" sulla lente, poi cinque gesti di chiusura e ogni
     * volta "arrivo: la mappa nascosta torna". Dalla 0.7.3 l'arrivo si mostra una volta, poi una
     * chiusura di chi indossa (medio) o "Chiudi" valgono fino alla fine.
     */
    @Test fun arrival_showsOnce_thenWearerCloseIsRespected() {
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0, "passo:17", true)
        r.onLensLost(t0 + 1_000, LensLossCause.WEARER)   // chiusa prima dell'arrivo
        assertTrue(r.hidden)
        // Arrivo: torna una volta, subito
        assertTrue(r.onManeuver(t0 + 5_000, NAV_ARRIVED, true, arrived = true))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 5_000, window = true, key = NAV_ARRIVED, arrived = true)))
        r.onLensShown(t0 + 5_500)
        // Medio dopo la comparsa: nascosta, e resta nascosta a ogni giro dell'arrivo
        r.onLensLost(t0 + 7_000, LensLossCause.WEARER)
        for (i in 0..20) {
            val now = t0 + 7_000 + i * 500L
            assertFalse("giro $i", r.onManeuver(now, NAV_ARRIVED, true, arrived = true))
            assertTrue("giro $i", r.hidden)
            assertEquals(NavRecoveryAction.HiddenUntilWindow, r.next(input(now, wanted = false, window = true, key = NAV_ARRIVED, arrived = true)))
        }
        // Anche "Chiudi" dal telefono
        val r2 = DefaultNavLensRecovery()
        assertFalse(r2.onManeuver(t0, NAV_ARRIVED, true, arrived = true))
        r2.onHideRequested(t0 + 2_000)
        for (i in 0..10) assertFalse(r2.onManeuver(t0 + 2_000 + i * 500L, NAV_ARRIVED, true, arrived = true))
        assertTrue(r2.hidden)
        // "Riprendi lente" o "Hey Meta" la riportano
        r2.onResumeRequested(t0 + 9_000, force = true)
        assertFalse(r2.hidden)
    }

    @Test fun arrival_ofNextNavigation_showsAgainAfterReset() {
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0, NAV_ARRIVED, true, arrived = true)
        r.onHideRequested(t0 + 1_000)
        r.reset()
        r.onManeuver(t0 + 60_000, "passo:2", true)
        r.onHideRequested(t0 + 61_000)
        assertTrue(r.onManeuver(t0 + 90_000, NAV_ARRIVED, true, arrived = true))
    }

    @Test fun reroute_isANewManeuver() {
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0, "passo:3", true)
        r.onHideRequested(t0)
        assertTrue(r.onManeuver(t0 + 5_000, "passo:3|ricalcolo", true))
    }

    @Test fun otherSession_quick_stillContested_endsAtNextStep() {
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0 - 40_000, "passo:2", true)
        r.onLensLost(t0 - 30_000, LensLossCause.OTHER_SESSION)
        r.onLensShown(t0 - 28_000)
        r.onLensLost(t0 - 25_000, LensLossCause.DISPLAY)
        r.onLensShown(t0 - 5_000)
        r.onLensLost(t0, LensLossCause.ERROR)
        assertTrue(r.next(input(t0 + 1_000, window = true, key = "passo:2")) is NavRecoveryAction.Contested)
        // Passo nuovo a finestra aperta: la contesa finisce
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 3_000, window = true, key = "passo:3")))
    }

    @Test fun force_skipsHeyMetaBlock_butNotPhysicalOnes() {
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.WEARER)
        r.onResumeRequested(t0 + 1_000, force = true)
        assertFalse(r.hidden)
        assertEquals(NavRecoveryAction.Blocked(LensBlock.FOLDED), r.next(input(t0 + 1_000, open = false, heyMeta = true)))
        assertEquals(NavRecoveryAction.Blocked(LensBlock.DOFFED), r.next(input(t0 + 1_100, donned = false, heyMeta = true)))
        assertEquals(NavRecoveryAction.Blocked(LensBlock.PHONE_CALL), r.next(input(t0 + 1_200, call = true, heyMeta = true)))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 1_300, heyMeta = true)))
        // Senza force il blocco "Hey Meta" vale
        val plain = DefaultNavLensRecovery()
        plain.onResumeRequested(t0)
        assertEquals(NavRecoveryAction.Blocked(LensBlock.HEY_META), plain.next(input(t0, heyMeta = true)))
    }

    @Test fun force_expires() {
        val r = DefaultNavLensRecovery()
        r.onResumeRequested(t0, force = true)
        assertEquals(NavRecoveryAction.Blocked(LensBlock.HEY_META), r.next(input(t0 + DefaultNavLensRecovery.FORCE_MS, heyMeta = true)))
    }

    @Test fun force_survivesMetaAiClosingTheReopenedLens() {
        // Review della 0.7.1, punto 9: "Hey Meta" riporta la mappa, Meta AI la richiude 1,5 s dopo
        val r = DefaultNavLensRecovery()
        r.onLensLost(t0, LensLossCause.WEARER)
        r.onResumeRequested(t0 + 1_000, force = true)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 1_000, heyMeta = true)))
        assertTrue(r.reopenRequested)
        r.onLensShown(t0 + 2_000)
        r.onLensLost(t0 + 3_500, LensLossCause.OTHER_SESSION)
        r.onLensShown(t0 + 4_500)
        r.onLensLost(t0 + 6_000, LensLossCause.OTHER_SESSION)
        // Né attesa né blocco "Hey Meta" né contesa dentro FORCE_MS
        assertFalse(r.contested(t0 + 6_000))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 6_000, heyMeta = true)))
        // Oltre FORCE_MS torna la regola normale
        r.onLensShown(t0 + 7_000)
        r.onLensLost(t0 + 12_000, LensLossCause.OTHER_SESSION)
        assertEquals(NavRecoveryAction.Blocked(LensBlock.HEY_META), r.next(input(t0 + 12_000, heyMeta = true)))
        assertFalse(r.reopenRequested)
    }

    @Test fun force_endsWhenTheWearerCloses() {
        val r = DefaultNavLensRecovery()
        r.onResumeRequested(t0, force = true)
        r.onLensShown(t0 + 1_000)
        r.onLensLost(t0 + 3_000, LensLossCause.WEARER)
        assertTrue(r.hidden)
        assertEquals(NavRecoveryAction.HiddenUntilWindow, r.next(input(t0 + 3_000, wanted = false, heyMeta = true)))
    }

    /**
     * P1 del 15/12, 00:42:22-00:50:41 (solo i tempi relativi): chiusure col medio, passo 14 lungo,
     * poi passi 15, 16 e arrivo tutti dentro la finestra. Prima la mappa non è più tornata.
     */
    @Test fun p1Replay_mapComesBackAtNextStepsAndArrival() {
        val r = DefaultNavLensRecovery()
        val s = 0L                                     // 00:42:22
        r.onManeuver(s, "passo:13", true)
        r.onLensLost(s, LensLossCause.WEARER)          // medio
        r.onManeuver(s + 1_000, "passo:14", false)     // passo 14: 3 km, finestra chiusa
        // "Riprendi lente" (00:42:28)
        r.onResumeRequested(s + 6_000)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(s + 6_000, key = "passo:14")))
        r.onLensShown(s + 9_000)
        r.onLensLost(s + 17_000, LensLossCause.WEARER) // 00:42:39 medio
        assertEquals(NavRecoveryAction.HiddenUntilWindow, r.next(input(s + 60_000, wanted = false, key = "passo:14")))
        // 00:48:07 la finestra si apre sul passo 14: torna
        assertTrue(r.onManeuver(s + 345_000, "passo:14", true))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(s + 345_000, window = true, key = "passo:14")))
        r.onLensShown(s + 347_000)
        r.onLensLost(s + 357_000, LensLossCause.WEARER) // 00:48:19 medio, dentro la finestra
        assertFalse(r.contested(s + 357_000))
        assertEquals(NavRecoveryAction.HiddenUntilWindow, r.next(input(s + 360_000, wanted = false, window = true, key = "passo:14")))
        // 00:48:45 passo 15 a 207 m, finestra sempre aperta: torna dopo 2 s
        assertTrue(r.onManeuver(s + 383_000, "passo:15", true))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(s + 383_000, window = true, key = "passo:15")))
        r.onLensShown(s + 385_000)
        r.onLensLost(s + 390_000, LensLossCause.WEARER) // chiusa di nuovo
        // 00:50:41 arrivo: torna subito, anche se nascosta
        assertTrue(r.onManeuver(s + 499_000, NAV_ARRIVED, true, arrived = true))
        assertEquals(NavRecoveryAction.Reopen, r.next(input(s + 499_000, window = true, key = NAV_ARRIVED, arrived = true)))
    }

    private companion object {
        const val NAV_ARRIVED = "arrivato"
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

    // ── sessione finita con la lente nera (prova su strada del 16/12) ──

    @Test fun darkLost_isNotHiddenNorContested_andTheMapOpensAtOnce() {
        val r = DefaultNavLensRecovery()
        r.onManeuver(t0, "passo:3", open = false)
        repeat(3) { i ->
            r.onLensShown(t0 + i * 20_000L)
            r.onDarkLost(t0 + i * 20_000L + 5_000)
        }
        assertFalse(r.hidden)
        assertFalse(r.contested(t0 + 46_000))
        // La mappa serve alla manovra dopo: nessuna attesa da 2 o 8 s
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 46_000, key = "passo:4")))
        assertFalse(r.reopenRequested)
        // I blocchi valgono ancora
        assertEquals(NavRecoveryAction.Blocked(LensBlock.PHONE_CALL), r.next(input(t0 + 47_000, call = true)))
    }

    @Test fun darkLost_duringAForcedReopen_reopensAtOnce() {
        // "Hey Meta, avvia Jarvis" nel nero: Meta AI chiude la sessione, la mappa torna lo stesso
        val r = DefaultNavLensRecovery()
        r.onResumeRequested(t0, force = true)
        r.onDarkLost(t0 + 500)
        assertEquals(NavRecoveryAction.Reopen, r.next(input(t0 + 1_000, heyMeta = true)))
        assertTrue(r.reopenRequested)
    }
}
