package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.GlassesSession.Status
import com.jarvis.voice.glasses.LensPolicy.OffAction
import com.jarvis.voice.glasses.LensPolicy.OnAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tabella di decisione del pilota della lente: aprire, togliere il display o chiudere la sessione. */
class LensPolicyTest {

    @Test fun on_opensWhenClosedOrLensOff() {
        assertEquals(OnAction.OPEN, LensPolicy.whenOn(Status.CLOSED, retryFailed = false))
        assertEquals(OnAction.OPEN, LensPolicy.whenOn(Status.LENS_OFF, retryFailed = false))
    }

    @Test fun on_failedReopensOnlyWithRetry() {
        assertEquals(OnAction.OPEN, LensPolicy.whenOn(Status.FAILED, retryFailed = true))
        assertEquals(OnAction.KEEP, LensPolicy.whenOn(Status.FAILED, retryFailed = false))
    }

    @Test fun on_keepsWhileReadyOrInProgress() {
        for (st in listOf(Status.READY, Status.OPENING, Status.WAITING_DEVICE, Status.PAUSED, Status.RECONNECTING)) {
            assertEquals(st.name, OnAction.KEEP, LensPolicy.whenOn(st, retryFailed = true))
        }
    }

    @Test fun off_closedOrOpening_nothing() {
        for (busy in listOf(false, true)) for (keep in listOf(false, true)) {
            assertEquals(OffAction.NONE, LensPolicy.whenOff(Status.CLOSED, busy, keep))
            assertEquals(OffAction.NONE, LensPolicy.whenOff(Status.OPENING, busy, keep))
            assertEquals(OffAction.NONE, LensPolicy.whenOff(Status.WAITING_DEVICE, busy, keep))
        }
    }

    @Test fun off_failedAlwaysCloses() {
        for (busy in listOf(false, true)) for (keep in listOf(false, true)) {
            assertEquals(OffAction.CLOSE, LensPolicy.whenOff(Status.FAILED, busy, keep))
        }
    }

    @Test fun off_withoutOtherCapability_closesEvenDuringTurn() {
        for (st in listOf(Status.READY, Status.LENS_OFF, Status.PAUSED, Status.RECONNECTING)) {
            assertEquals(st.name, OffAction.CLOSE, LensPolicy.whenOff(st, busy = true, keepSession = false))
            assertEquals(st.name, OffAction.CLOSE, LensPolicy.whenOff(st, busy = false, keepSession = false))
        }
    }

    @Test fun off_camera_releasesDisplayOnlyDuringTurn() {
        for (st in listOf(Status.READY, Status.LENS_OFF, Status.PAUSED, Status.RECONNECTING)) {
            assertEquals(st.name, OffAction.RELEASE_DISPLAY, LensPolicy.whenOff(st, busy = true, keepSession = true))
            assertEquals(st.name, OffAction.CLOSE, LensPolicy.whenOff(st, busy = false, keepSession = true))
        }
    }

    @Test fun off_pausedIsNotHeldAnyMore() {
        // Decisione (a)9: la pausa non tiene aperta la sessione; solo la fotocamera la tiene
        assertEquals(OffAction.CLOSE, LensPolicy.whenOff(Status.PAUSED, busy = true, keepSession = false))
        assertEquals(OffAction.RELEASE_DISPLAY, LensPolicy.whenOff(Status.PAUSED, busy = true, keepSession = true))
        assertEquals(OffAction.CLOSE, LensPolicy.whenOff(Status.PAUSED, busy = false, keepSession = true))
    }

    // ── navigazione (DESIGN-navigazione.md 1.5) ──

    @Test fun off_nav_defaultIsUnchanged() {
        for (st in Status.entries) for (busy in listOf(false, true)) for (keep in listOf(false, true)) {
            assertEquals(st.name, LensPolicy.whenOff(st, busy, keep), LensPolicy.whenOff(st, busy, keep, navActive = false))
        }
    }

    @Test fun off_nav_closesBetweenManeuvers_keepsForCamera() {
        // "Solo manovre" tra una manovra e l'altra, o mappa nascosta: occhiali di nuovo a Meta AI
        assertEquals(OffAction.CLOSE, LensPolicy.whenOff(Status.READY, busy = false, keepSession = false, navActive = true))
        // Fotocamera calda: la navigazione tiene la sessione come un turno
        assertEquals(OffAction.RELEASE_DISPLAY, LensPolicy.whenOff(Status.READY, busy = false, keepSession = true, navActive = true))
        assertEquals(OffAction.RELEASE_DISPLAY, LensPolicy.whenOff(Status.LENS_OFF, busy = false, keepSession = true, navActive = true))
    }

    @Test fun off_nav_reconnectingLeftToTheLossCheck() {
        for (busy in listOf(false, true)) for (keep in listOf(false, true)) {
            assertEquals(OffAction.NONE, LensPolicy.whenOff(Status.RECONNECTING, busy, keep, navActive = true))
        }
    }

    @Test fun off_nav_failedAndClosedAsBefore() {
        assertEquals(OffAction.CLOSE, LensPolicy.whenOff(Status.FAILED, busy = false, keepSession = true, navActive = true))
        assertEquals(OffAction.NONE, LensPolicy.whenOff(Status.CLOSED, busy = true, keepSession = true, navActive = true))
        assertEquals(OffAction.NONE, LensPolicy.whenOff(Status.OPENING, busy = true, keepSession = true, navActive = true))
    }

    // ── lente nera della navigazione ──

    @Test fun dark_neverOpensASession() {
        for (st in listOf(Status.CLOSED, Status.LENS_OFF, Status.FAILED)) {
            assertEquals(st.name, LensPolicy.DarkAction.OFF, LensPolicy.whenDark(st))
        }
        for (st in listOf(Status.READY, Status.OPENING, Status.WAITING_DEVICE, Status.RECONNECTING)) {
            assertEquals(st.name, LensPolicy.DarkAction.KEEP, LensPolicy.whenDark(st))
        }
    }

    @Test fun dark_pausedSessionIsLeftAfterAWhile() {
        assertEquals(LensPolicy.DarkAction.KEEP, LensPolicy.whenDark(Status.PAUSED, 0))
        assertEquals(LensPolicy.DarkAction.KEEP, LensPolicy.whenDark(Status.PAUSED, LensPolicy.DARK_PAUSED_MAX_MS - 1))
        assertEquals(LensPolicy.DarkAction.OFF, LensPolicy.whenDark(Status.PAUSED, LensPolicy.DARK_PAUSED_MAX_MS))
    }

    @Test fun paused_inTheDark_doesNotKeepTheMapOut() {
        assertFalse(LensPolicy.resumePaused(Status.PAUSED, pausedInDark = true, pausedMs = LensPolicy.DARK_PAUSED_RESUME_MS - 1))
        assertTrue(LensPolicy.resumePaused(Status.PAUSED, pausedInDark = true, pausedMs = LensPolicy.DARK_PAUSED_RESUME_MS))
        // Pausa con la mappa: si aspetta come prima. Sessione pronta: niente da riprendere
        assertFalse(LensPolicy.resumePaused(Status.PAUSED, pausedInDark = false, pausedMs = 60_000))
        assertFalse(LensPolicy.resumePaused(Status.READY, pausedInDark = true, pausedMs = 60_000))
    }
}
