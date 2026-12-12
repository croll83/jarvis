package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.GlassesSession.Status
import com.jarvis.voice.glasses.LensPolicy.OffAction
import com.jarvis.voice.glasses.LensPolicy.OnAction
import org.junit.Assert.assertEquals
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

    @Test fun off_cameraOrHfp_releasesDisplayOnlyDuringTurn() {
        for (st in listOf(Status.READY, Status.LENS_OFF, Status.PAUSED, Status.RECONNECTING)) {
            assertEquals(st.name, OffAction.RELEASE_DISPLAY, LensPolicy.whenOff(st, busy = true, keepSession = true))
            assertEquals(st.name, OffAction.CLOSE, LensPolicy.whenOff(st, busy = false, keepSession = true))
        }
    }

    @Test fun off_pausedDuringTurnHeldWithControls() {
        for (keep in listOf(false, true)) {
            assertEquals(OffAction.NONE, LensPolicy.whenOff(Status.PAUSED, busy = true, keepSession = keep, holdPaused = true))
            // A riposo la sessione in pausa si chiude comunque
            assertEquals(OffAction.CLOSE, LensPolicy.whenOff(Status.PAUSED, busy = false, keepSession = keep, holdPaused = true))
        }
        // Gli altri stati non cambiano
        assertEquals(OffAction.CLOSE, LensPolicy.whenOff(Status.READY, busy = true, keepSession = false, holdPaused = true))
    }
}
