package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.GlassesInput.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conferma a tocco (4.3) e lista con scelta (4.2): fuoco, tocco, doppio tocco. */
class ConfirmFocusTest {

    @Test fun confirm_needsTwoGestures() {
        var f = ConfirmFocus.INITIAL
        assertEquals(ConfirmFocus.CANCEL, f)
        // un tocco subito = Annulla
        assertFalse(ConfirmFocus.onSelect(f))
        f = ConfirmFocus.onNav(f, Direction.RIGHT)
        assertTrue(ConfirmFocus.onSelect(f))
        f = ConfirmFocus.onNav(f, Direction.LEFT)
        assertFalse(ConfirmFocus.onSelect(f))
        // su e giù scambiano
        f = ConfirmFocus.onNav(f, Direction.DOWN)
        assertEquals(ConfirmFocus.CONFIRM, f)
        f = ConfirmFocus.onNav(f, Direction.UP)
        assertEquals(ConfirmFocus.CANCEL, f)
        // il doppio tocco vale sempre no
        assertFalse(ConfirmFocus.onDoubleTap())
    }

    @Test fun source_ofTheGesture() {
        assertEquals("lens_click", ConfirmFocus.sourceOf(null))
        assertEquals("neural_band", ConfirmFocus.sourceOf("NEURAL_BAND"))
        assertEquals("touchpad", ConfirmFocus.sourceOf("CAPTOUCH"))
    }

    @Test fun list_focusMovesWithinBounds() {
        assertEquals(1, ListFocus.onNav(0, Direction.DOWN, 3))
        assertEquals(2, ListFocus.onNav(2, Direction.RIGHT, 3))
        assertEquals(0, ListFocus.onNav(0, Direction.UP, 3))
        assertEquals(1, ListFocus.onNav(2, Direction.LEFT, 3))
        assertEquals(0, ListFocus.onNav(5, Direction.UP, 0))
    }

    @Test fun confirmCard_focusAndMeta() {
        val c = LensStatus.confirm("c3", "Apro il cancello di Albani")
        assertEquals(LensCard.Kind.CONFIRM, c.kind)
        assertEquals("Confermi?", c.title)
        assertEquals("c3", c.tag)
        assertEquals(ConfirmFocus.CANCEL, c.focus)
        assertEquals("Scorri su Conferma e tocca, oppure di' sì", c.meta)
        assertEquals(LensIcon.ERROR, c.icon)
    }
}
