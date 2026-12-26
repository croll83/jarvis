package com.jarvis.voice.glasses

import com.jarvis.voice.glasses.GlassesInput.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fuoco circolare e finestra visibile del menu Casa (DESIGN-casa-occhiali.md, 6.1 e 9). */
class HomeFocusTest {

    @Test fun circolareConIlTastoInFondo() {
        for (n in listOf(0, 1, 4, 12)) {
            // giù n+1 volte: si passa da tutte le righe e dal tasto e si torna in cima
            var f = 0
            val visti = mutableListOf<Int>()
            repeat(n + 1) { visti += f; f = HomeFocus.onNav(f, Direction.DOWN, n) }
            assertEquals((0..n).toList(), visti)
            assertEquals(0, f)
            // su dalla prima voce: il tasto in fondo, con uno swipe solo
            assertEquals(n, HomeFocus.onNav(0, Direction.UP, n))
            assertEquals(0, HomeFocus.onNav(n, Direction.DOWN, n))
        }
    }

    @Test fun sinistraEDestraNonLoMuovono() {
        assertEquals(2, HomeFocus.onNav(2, Direction.LEFT, 5))
        assertEquals(2, HomeFocus.onNav(2, Direction.RIGHT, 5))
        // fuoco fuori (l'elenco si è accorciato): rientra
        assertEquals(1, HomeFocus.onNav(9, Direction.LEFT, 1))
    }

    @Test fun finestraScorreDiUnaRiga() {
        for (n in listOf(0, 1, 4)) for (f in 0..n) assertEquals(0, HomeFocus.first(0, f, n))
        var first = 0
        val prime = (0..12).map { f -> HomeFocus.first(first, f, 12).also { first = it } }
        assertEquals(listOf(0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 8), prime)
        // e tornando su la finestra resta ferma finché il fuoco non esce
        first = 8
        val su = (11 downTo 0).map { f -> HomeFocus.first(first, f, 12).also { first = it } }
        assertEquals(listOf(8, 8, 8, 8, 7, 6, 5, 4, 3, 2, 1, 0), su)
    }

    @Test fun ilFuocoSiVedeSempre() {
        for (n in 0..12) for (first in 0..12) for (f in 0 until n) {
            val a = HomeFocus.first(first, f, n)
            assertTrue("n=$n first=$first f=$f", f in a until a + HomeFocus.ROWS)
            assertTrue(a <= (n - HomeFocus.ROWS).coerceAtLeast(0))
        }
    }
}
