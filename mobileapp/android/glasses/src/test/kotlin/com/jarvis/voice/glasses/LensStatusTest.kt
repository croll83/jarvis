package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card della lente dallo stato del controller (idle, ascolto, penso, parlo, live). */
class LensStatusTest {

    @Test fun classicStates_haveTheirLabel_andCloseButton() {
        assertEquals("Pronto", LensStatus.card(HeadState.IDLE, live = false).body)
        assertEquals("Ti ascolto", LensStatus.card(HeadState.LISTENING, live = false).body)
        assertEquals("Sto pensando", LensStatus.card(HeadState.THINKING, live = false).body)
        assertEquals("Rispondo", LensStatus.card(HeadState.SPEAKING, live = false).body)
        assertEquals(LensIcon.LISTENING, LensStatus.card(HeadState.LISTENING, live = false).icon)
        for (s in HeadState.values()) {
            assertEquals("Chiudi", LensStatus.card(s, live = false).closeLabel)
            assertEquals("Chiudi", LensStatus.card(s, live = true).closeLabel)
        }
    }

    @Test fun error_showsTheMessage_orAFallback() {
        assertEquals("Orchestratore irraggiungibile", LensStatus.card(HeadState.ERROR, false, error = "Orchestratore irraggiungibile").body)
        assertEquals("Qualcosa non va", LensStatus.card(HeadState.ERROR, false, error = " ").body)
        assertEquals(LensIcon.ERROR, LensStatus.card(HeadState.ERROR, false).icon)
    }

    @Test fun live_showsLastLine_andStateAsMeta() {
        val c = LensStatus.card(HeadState.SPEAKING, live = true, line = "Accendo la luce in studio.")
        assertEquals("Jarvis live", c.title)
        assertEquals("Accendo la luce in studio.", c.body)
        assertEquals("Rispondo", c.meta)
        assertEquals(LensIcon.LIVE, c.icon)
        assertEquals("Tu: che ore sono", LensStatus.card(HeadState.LISTENING, true, "che ore sono", lineFromUser = true).body)
        assertEquals("Parla quando vuoi", LensStatus.card(HeadState.LISTENING, true, line = null).body)
        assertEquals("Ti ascolto", LensStatus.card(HeadState.LISTENING, true).meta)
    }

    @Test fun content_atRestOnlyTheAnswer() {
        assertNull(LensStatus.content(HeadState.IDLE, live = false))
        assertNull(LensStatus.content(HeadState.IDLE, live = false, answer = "  "))
        val a = LensStatus.content(HeadState.IDLE, live = false, answer = "Sono le 15.")!!
        assertEquals("Sono le 15.", a.body)
        assertEquals(LensIcon.CHECK, a.icon)
        assertEquals("Chiudi", a.closeLabel)
        // Fuori dal riposo la card di stato, come prima
        assertEquals(LensStatus.card(HeadState.THINKING, false), LensStatus.content(HeadState.THINKING, false, answer = "x"))
        assertEquals(LensStatus.card(HeadState.ERROR, false, error = "no"), LensStatus.content(HeadState.ERROR, false, error = "no"))
        assertEquals(LensStatus.card(HeadState.IDLE, true, "ciao"), LensStatus.content(HeadState.IDLE, true, "ciao"))
    }

    @Test fun longLine_clippedOnAWord() {
        val long = (1..80).joinToString(" ") { "parola$it" }
        val body = LensStatus.card(HeadState.SPEAKING, true, long).body
        assertTrue(body.length <= LensStatus.MAX_BODY_CHARS)
        assertTrue(body.endsWith("..."))
        assertTrue(long.startsWith(body.removeSuffix("...")))
        assertEquals("breve", LensStatus.clip("breve"))
    }

    @Test fun longText_readByPages() {
        val long = (1..80).joinToString(" ") { "parola$it" }
        val c = LensStatus.content(HeadState.IDLE, live = false, answer = long)!!
        assertEquals(long, c.full)
        val n = LensStatus.pageCount(c)
        assertTrue(n >= 4)
        val pages = (0 until n).map { LensStatus.page(c, it) }
        assertEquals(long, pages.joinToString(" ") { it.body })
        for (p in pages) assertTrue(p.body.length <= LensStatus.MAX_BODY_CHARS)
        assertEquals("1/$n", pages[0].meta)
        assertEquals("$n/$n", pages.last().meta)
        // Indice fuori intervallo: ultima pagina, non un errore
        assertEquals(pages.last(), LensStatus.page(c, 99))
        // Live: il meta di stato resta davanti
        val live = LensStatus.card(HeadState.SPEAKING, live = true, line = long)
        assertEquals("Rispondo · 2/${LensStatus.pageCount(live)}", LensStatus.page(live, 1).meta)
    }

    @Test fun shortText_noPages() {
        val c = LensStatus.content(HeadState.IDLE, live = false, answer = "Sono le 15.")!!
        assertEquals("", c.full)
        assertEquals(1, LensStatus.pageCount(c))
        assertEquals(c, LensStatus.page(c, 3))
        assertEquals(listOf("x".repeat(LensStatus.MAX_BODY_CHARS), "y"), LensStatus.pages("x".repeat(LensStatus.MAX_BODY_CHARS) + "y"))
    }
}
