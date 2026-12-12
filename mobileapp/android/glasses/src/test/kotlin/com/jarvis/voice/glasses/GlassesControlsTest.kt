package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.GlassesControls.Action
import com.jarvis.voice.glasses.GlassesInput.CapturePress
import com.jarvis.voice.glasses.GlassesInput.Direction
import com.jarvis.voice.shared.HeadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comandi degli occhiali (Inputs): cosa fa Jarvis con ogni evento, e il tocco prolungato. */
class GlassesControlsTest {

    private fun capture(p: CapturePress = CapturePress.SHORT_PRESS) = GlassesInput.Capture(p, "CAPTURE_BUTTON", 1)
    private val select = GlassesInput.Select("CAPTOUCH", 1)
    private fun nav(d: Direction) = GlassesInput.Nav(d, "CAPTOUCH", 1)

    @Test fun capture_looksInLive_startsLiveAtRest_ignoredInTurn() {
        assertEquals(Action.LOOK, GlassesControls.decide(capture(), live = true, state = HeadState.LISTENING))
        assertEquals(Action.LOOK, GlassesControls.decide(capture(CapturePress.HOLD), live = true, state = HeadState.SPEAKING))
        assertEquals(Action.START_LOOK, GlassesControls.decide(capture(), live = false, state = HeadState.IDLE))
        assertEquals(Action.START_LOOK, GlassesControls.decide(capture(), live = false, state = HeadState.ERROR))
        assertEquals(Action.NONE, GlassesControls.decide(capture(), live = false, state = HeadState.THINKING))
        assertEquals(Action.NONE, GlassesControls.decide(capture(CapturePress.DOUBLE_PRESS), live = true, state = HeadState.LISTENING))
    }

    @Test fun select_isTheCardAction() {
        assertEquals(Action.CLOSE, GlassesControls.decide(select, live = true, state = HeadState.LISTENING))
        assertEquals(Action.DISMISS, GlassesControls.decide(select, live = false, state = HeadState.IDLE))
        assertEquals(Action.TAP, GlassesControls.decide(select, live = false, state = HeadState.LISTENING))
        assertEquals(Action.TAP, GlassesControls.decide(select, live = false, state = HeadState.SPEAKING))
        assertEquals(Action.NONE, GlassesControls.decide(select, live = false, state = HeadState.CONNECTING))
    }

    @Test fun nav_scrollsOrDismisses_otherEventsIgnored() {
        assertEquals(Action.PAGE_PREV, GlassesControls.decide(nav(Direction.UP), true, HeadState.LISTENING))
        assertEquals(Action.PAGE_NEXT, GlassesControls.decide(nav(Direction.DOWN), false, HeadState.IDLE))
        assertEquals(Action.DISMISS, GlassesControls.decide(nav(Direction.LEFT), false, HeadState.IDLE))
        assertEquals(Action.DISMISS, GlassesControls.decide(nav(Direction.RIGHT), true, HeadState.SPEAKING))
        assertEquals(Action.DISMISS, GlassesControls.decide(GlassesInput.Back("CAPTOUCH", 1), true, HeadState.SPEAKING))
        assertEquals(Action.NONE, GlassesControls.decide(GlassesInput.ActionButton("ACTION_BUTTON", 1), true, HeadState.IDLE))
        assertEquals(Action.NONE, GlassesControls.decide(GlassesInput.Drag("MOVE", 0f, 0f, 1f, 1f, "NEURAL_BAND_DRAG", 1), false, HeadState.IDLE))
    }

    @Test fun endedByWearer_errorOrStillConnectedAndOpen() {
        assertTrue(GlassesControls.endedByWearer("SESSION_ENDED_BY_DEVICE", null, null))
        assertTrue(GlassesControls.endedByWearer(null, GlassesLinkState.CONNECTED, true))
        // Piegati, scollegati o cerniera sconosciuta: riaggancio come prima
        assertFalse(GlassesControls.endedByWearer(null, GlassesLinkState.CONNECTED, false))
        assertFalse(GlassesControls.endedByWearer(null, GlassesLinkState.CONNECTED, null))
        assertFalse(GlassesControls.endedByWearer(null, GlassesLinkState.DISCONNECTED, true))
        assertFalse(GlassesControls.endedByWearer("DEVICE_DISCONNECTED", GlassesLinkState.CONNECTING, true))
    }

    @Test fun selectDedupe_dropsTheTwinOfTheOtherKind() {
        var now = 1_000L
        val d = SelectDedupe(clock = { now })
        assertTrue(d.accept(SelectDedupe.Kind.SELECT))
        now += 200
        assertFalse(d.accept(SelectDedupe.Kind.CLICK))       // stesso gesto, già eseguito
        now += SelectDedupe.WINDOW_MS
        assertTrue(d.accept(SelectDedupe.Kind.CLICK))        // gesto nuovo
        now += 100
        assertFalse(d.accept(SelectDedupe.Kind.SELECT))
        now += 50
        assertTrue(d.accept(SelectDedupe.Kind.CLICK))        // stesso tipo: non è un gemello
    }

    @Test fun inputsErrors_inItalian() {
        assertTrue(GlassesErrors.inputs("PERMISSION_DENIED").contains("Developer Mode"))
        assertTrue(GlassesErrors.inputs("ACTIVATION_TIMEOUT").contains("10 secondi"))
        assertTrue(GlassesErrors.inputs("XYZ").contains("XYZ"))
    }
}
