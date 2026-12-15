package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Card della navigazione a voce (DESIGN-nav-voce.md 3.4.3): testi, tag, fuoco, tagli. */
class NavPickCardsTest {

    private val items = listOf(
        NavPickCards.Item(1, "Farmacia Centrale", "Via Roma 3, Milano", "350 m"),
        NavPickCards.Item(2, "Farmacia Garibaldi di Porta Nuova e dintorni", "Corso Garibaldi 50, Milano", "1,2 km"),
        NavPickCards.Item(3, "Senza distanza", "", ""),
    )

    @Test fun lista() {
        val c = NavPickCards.list("k3f9a2", "farmacia", items, focus = 0, controls = true)
        assertEquals("navpick:k3f9a2", c.tag)
        assertEquals(LensCard.Kind.LIST, c.kind)
        assertTrue(c.selectable)
        assertEquals("Farmacia", c.title)
        assertEquals(0, c.focus)
        assertEquals("1 Farmacia Centrale · 350 m", c.items[0])
        // nome tagliato a 22, tutto al più 34
        assertEquals("2 Farmacia Garibaldi... · 1,2 km", c.items[1])
        assertTrue(c.items.all { it.length <= NavPickCards.ITEM_MAX })
        assertEquals("3 Senza distanza", c.items[2])
        // indirizzo e distanza della voce col fuoco, anche nel meta (il corpo delle liste con scelta non si disegna)
        assertEquals("Via Roma 3, Milano · 350 m", c.body)
        assertEquals("Via Roma 3, Milano · 350 m\n${NavPickCards.HINT_LIST}", c.meta)
        val f = NavPickCards.list("k3f9a2", "farmacia", items, focus = 1, controls = false)
        assertEquals(1, f.focus)
        assertEquals("Corso Garibaldi 50, Milano · 1,2 km", f.body)
        assertTrue(f.meta.endsWith(NavPickCards.HINT_LIST_NO_CONTROLS))
        // fuoco fuori: limitato
        assertEquals(2, NavPickCards.list("k3f9a2", "x", items, focus = 9, controls = true).focus)
        // titolo al più 40
        assertEquals(40, NavPickCards.list("k3f9a2", "a".repeat(60), items, 0, true).title.length)
        assertEquals("Chiudi", c.closeLabel)
    }

    @Test fun conferma() {
        val c = NavPickCards.confirm("k3f9a2", "Farmacia Centrale", "Via Roma 3, Milano", "A piedi", 6, "350 m", controls = true)
        assertEquals("navgo:k3f9a2", c.tag)
        assertEquals(LensCard.Kind.CONFIRM, c.kind)
        assertEquals("Navigazione verso Farmacia Centrale", c.title)
        assertEquals("A piedi · circa 6 min · 350 m\nVia Roma 3, Milano", c.body)
        assertEquals("Pinch avvia · swipe cambia mezzo · medio annulla", c.meta)
        assertEquals("Avvia", c.actionLabel)
        assertEquals(ConfirmFocus.CONFIRM, c.focus)
        assertEquals("Tocca Avvia o Annulla", NavPickCards.confirm("k3f9a2", "x", "", "In auto", null, "", controls = false).meta)
        assertEquals("In auto", NavPickCards.confirm("k3f9a2", "x", "", "In auto", null, "", true).body)
        // nome tagliato a 28 nel titolo
        val long = NavPickCards.confirm("k3f9a2", "Basilica di Santa Maria delle Grazie", "", "In auto", 9, "2,1 km", true)
        assertEquals("Navigazione verso Basilica di Santa Maria d...", long.title)
    }

    @Test fun cambioDestinazione() {
        val c = NavPickCards.replace("k3f9a2", "Stazione Centrale", "In bici", 12, "3,0 km", "Duomo di Milano", controls = true)
        assertEquals("navgo:k3f9a2", c.tag)
        assertEquals("Cambio destinazione?", c.title)
        assertEquals("Verso Stazione Centrale, in bici · circa 12 min · 3,0 km\nOra: verso Duomo di Milano", c.body)
        assertEquals("Cambia", c.actionLabel)
        assertEquals(NavPickCards.HINT_CONFIRM, c.meta)
    }

    @Test fun tag() {
        assertEquals("k3f9a2", NavPickCards.pickOf("navpick:k3f9a2"))
        assertEquals("k3f9a2", NavPickCards.pickOf("navgo:k3f9a2"))
        assertNull(NavPickCards.pickOf("navgo:"))
        assertNull(NavPickCards.pickOf("p7"))
        assertNull(NavPickCards.pickOf(LensStatus.NAV_STOP_TAG))
        assertTrue(NavPickCards.isListTag("navpick:a"))
        assertTrue(NavPickCards.isGoTag("navgo:a"))
    }

    @Test fun conLaRigaDellaNavigazione() {
        // con la navigazione l'arbitro mette la riga davanti nel meta, come per le conferme
        val c = NavPickCards.confirm("k3f9a2", "Farmacia", "", "A piedi", 6, "350 m", true)
        assertEquals("Tra 300 m a destra · ${NavPickCards.HINT_CONFIRM}", LensStatus.withNavLine(c, "Tra 300 m a destra").meta)
    }
}
