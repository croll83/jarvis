package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card del menu Casa (DESIGN-casa-occhiali.md, sezione 9): etichette, finestra, fuoco, tasti. */
class HomeCardsTest {

    private fun rows(n: Int) = (1..n).map { HomeCards.Row("r$it:off", HomeCards.label("Luce $it", "accesa"), HomeCards.ICON_LIGHT) }

    @Test fun etichetteMaiOltreIlLimite() {
        assertEquals("Lume · accesa", HomeCards.label("Lume", "accesa"))
        assertEquals("Scenario", HomeCards.label("Scenario", ""))
        val nomi = listOf("x", "Lampada", "Una lampada con un nome lungo", "a".repeat(80))
        val stati = listOf("", "…", "spenta", "si apre", "disinserito", "Una stanza col nome lungo davvero")
        for (n in nomi) for (s in stati) assertTrue(HomeCards.label(n, s).length <= HomeCards.LABEL_MAX)
        // si accorcia il nome, mai lo stato
        assertTrue(HomeCards.label("a".repeat(80), "disinserito").endsWith(" · disinserito"))
    }

    @Test fun listaCorta() {
        val c = HomeCards.list("s.rossa", "Sala Rossa", "21,4° · 45%", rows(3), focus = 1, first = 0, root = false)
        assertEquals("casa:s.rossa", c.tag)
        assertEquals("21,4° · 45%", c.meta)
        assertEquals("", c.body)
        assertEquals(3, c.items.size)
        assertEquals(1, c.focus)
        assertEquals("r2:off", c.itemKeys[c.focus])
        assertEquals("Indietro", c.closeLabel)
        assertTrue(c.backLabel)
    }

    @Test fun listaLungaConPosizione() {
        val c = HomeCards.list("s.rossa", "Sala Rossa", "21,4°", rows(12), focus = 6, first = 0, root = false)
        assertEquals(HomeFocus.ROWS, c.items.size)
        assertEquals("21,4° · 7/12", c.meta)
        assertEquals("r7:off", c.itemKeys[c.focus])
        assertEquals("Luce 7 · accesa", c.items[c.focus])
    }

    @Test fun fuocoSulTastoInFondo() {
        for (n in listOf(0, 1, 4, 12)) {
            val c = HomeCards.list("radice", "Casa A", "", rows(n), focus = n, first = 0, root = true)
            assertEquals(c.items.size, c.focus)
            assertEquals("Chiudi", c.closeLabel)
            assertFalse(c.backLabel)
            if (n > 0) assertEquals("r$n:off", c.itemKeys.last())
        }
    }

    @Test fun nessunaCardSenzaTasti() {
        val tutte = listOf(
            HomeCards.loading("Casa"), HomeCards.error("Casa", "Senza rete", emptyList(), 0),
            HomeCards.list("radice", "Casa A", "", emptyList(), 0, 0, true),
            HomeCards.confirm("k1", "Aprire il Varco 1?", "Casa A", ConfirmFocus.INITIAL, true),
            HomeCards.confirmClose("chiudi", HomeCards.CLOSE_QUESTION, ConfirmFocus.INITIAL, true),
        )
        for (c in tutte) {
            assertTrue(LensStatus.closeLabelOf(c).isNotEmpty())
            assertTrue(HomeCards.isHome(c))
        }
        assertEquals(listOf("Riprova"), HomeCards.error("Casa", "Senza rete", emptyList(), 0).items)
        assertEquals("Senza rete", HomeCards.error("Casa", "Senza rete", emptyList(), 0).meta)
        // carico: il fuoco è su Chiudi
        assertEquals(0, HomeCards.loading("Casa").focus)
        assertEquals(0, HomeCards.loading("Casa").items.size)
    }

    @Test fun confermaDiceLaCasa() {
        val c = HomeCards.confirm("k1", "Aprire il Varco 1?", "Casa A", ConfirmFocus.INITIAL, true)
        assertEquals("casa:conf:k1", c.tag)
        assertEquals("Aprire il Varco 1?", c.title)
        assertEquals("Casa A", c.body)
        assertEquals(ConfirmFocus.CONFIRM, c.focus)
    }

    @Test fun domandaDiChiusura() {
        val c = HomeCards.confirmClose("chiudi", HomeCards.CLOSE_QUESTION, ConfirmFocus.INITIAL, true)
        assertEquals("casa:conf:chiudi", c.tag)
        assertEquals("Chiudi", c.actionLabel)
        assertEquals(ConfirmFocus.CONFIRM, c.focus)
        val radice = HomeCards.list("radice", "Casa A", "", rows(4), 0, 0, true)
        assertFalse(LensEmphasis.needsFlash(radice, c, novelty = true, userScroll = false))
    }

    @Test fun lineaSpentaSoloSullaRigaSpenta() {
        val r = listOf(HomeCards.Row("a|off", "Lume", "TREE"), HomeCards.Row("b|on", "Neon", "TREE", off = true))
        val c = HomeCards.list("s.rossa", "Sala Rossa", "", r, 0, 0, false)
        assertEquals(listOf("TREE", "TREE"), c.itemIcons)
        assertEquals(listOf(false, true), c.itemOff)
    }

    /** Cambia solo il META o il fuoco: nessun fotogramma vuoto in mezzo. */
    @Test fun nessunLampeggioNelMenu() {
        val a = HomeCards.list("s.rossa", "Sala Rossa", "", rows(4), 0, 0, false)
        val b = HomeCards.list("s.rossa", "Sala Rossa", "Senza rete", rows(4), 1, 0, false)
        assertFalse(LensEmphasis.needsFlash(a, b, novelty = true, userScroll = false))
    }
}
