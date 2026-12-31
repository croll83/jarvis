package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.GlassesInput.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conferma a tocco (4.3) e lista con scelta (4.2): fuoco, tocco, doppio tocco. */
class ConfirmFocusTest {

    @Test fun confirm_onePinch() {
        var f = ConfirmFocus.INITIAL
        assertEquals(ConfirmFocus.CONFIRM, f)
        // un pinch (o un tocco) subito = Conferma (decisione del 14/12)
        assertTrue(ConfirmFocus.onSelect(f))
        // swipe a sinistra e tocco = Annulla
        f = ConfirmFocus.onNav(f, Direction.LEFT)
        assertFalse(ConfirmFocus.onSelect(f))
        f = ConfirmFocus.onNav(f, Direction.RIGHT)
        assertTrue(ConfirmFocus.onSelect(f))
        // su e giù scambiano
        f = ConfirmFocus.onNav(f, Direction.DOWN)
        assertEquals(ConfirmFocus.CANCEL, f)
        f = ConfirmFocus.onNav(f, Direction.UP)
        assertEquals(ConfirmFocus.CONFIRM, f)
        // il doppio tocco vale sempre no
        assertFalse(ConfirmFocus.onDoubleTap())
    }

    @Test fun confirm_tapBeforeTheCardIsIgnored() {
        assertTrue(ConfirmFocus.tooEarly(0))
        assertTrue(ConfirmFocus.tooEarly(ConfirmFocus.ARM_MS - 1))
        assertFalse(ConfirmFocus.tooEarly(ConfirmFocus.ARM_MS))
        assertFalse(ConfirmFocus.tooEarly(5_000))
        // arrivato prima della card (tocco del touchpad riconosciuto dopo): era per quella di prima
        assertTrue(ConfirmFocus.tooEarly(-1))
    }

    @Test fun confirm_singleTapOnlyOnTheCardOnTheLens() {
        val shown = 10_000L
        // card sulla lente da almeno ARM_MS: il pinch conferma
        assertTrue(ConfirmFocus.acceptsSingleTap(true, shown, shown + ConfirmFocus.ARM_MS))
        // appena comparsa: era un gesto per la card di prima
        assertFalse(ConfirmFocus.acceptsSingleTap(true, shown, shown + 100))
        // mai comparsa (lente in apertura, spenta, sessione fallita)
        assertFalse(ConfirmFocus.acceptsSingleTap(true, 0L, 60_000))
        // non è l'ultima card mandata, o c'è un avviso davanti: anche dopo molto tempo, no
        assertFalse(ConfirmFocus.acceptsSingleTap(false, shown, shown + 60_000))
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
        assertEquals(ConfirmFocus.CONFIRM, c.focus)
        assertEquals("Tocca o di' sì per confermare, doppio tocco annulla", c.meta)
        assertEquals("Tocca Conferma, oppure di' sì", LensStatus.confirm("c3", "x", controls = false).meta)
        assertEquals(LensIcon.ERROR, c.icon)
    }
}
