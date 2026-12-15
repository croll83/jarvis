package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.TimeZone

/**
 * Disegno di più navigazioni di fila con lo stesso compositore (0.7.3, P1 bis del 15/12): ogni
 * navigazione passa da "Calcolo il percorso" alla mappa, niente resta da quella prima, e un disegno
 * interrotto da un'eccezione non lascia ritagli aperti sul Canvas riusato.
 */
class NavMapComposerRepeatTest {

    private val rome = TimeZone.getTimeZone("Europe/Rome")
    private val anyTile = Any()
    private val lens600 = NavFrameMode.lens(small = false, button = false)
    private val band600 = NavFrameMode.lens(small = true, button = false)

    @Test fun fiveNavigations_fromRoutingToMap_saveDepthZero() {
        val composer = NavMapComposer<Any>(512, { anyTile }, rome)
        val scenes = NavSampleScenes.all()
        val guiding = scenes.filter { it.state is NavState.Guiding && it.mode != NavFrameMode.STRIP }
        var t = NavSampleScenes.NOW_MS
        for (nav in 1..5) {
            val p = RecordingNavPainter(lens600.width, lens600.height)
            val routing = composer.compose(p, NavState.Routing("Prova", NavTravelMode.DRIVING), null, lens600, t, "")
            assertEquals(0, p.saveDepth)
            for ((i, s) in guiding.withIndex()) {
                val mode = if (i % 3 == 0) band600 else lens600
                val pp = RecordingNavPainter(mode.width, mode.height)
                val c = composer.compose(pp, s.state, s.fix, mode, t + i * 1_000L, "Dati mappa ©2026 Google", s.style)
                assertEquals("navigazione $nav, ${s.name}", 0, pp.saveDepth)
                // Guida = mappa, mai il testo del calcolo
                assertNotEquals("navigazione $nav, ${s.name}", routing.textKey, c.textKey)
                assertTrue("navigazione $nav, ${s.name}: niente mappa", c.view != null || s.fix == null)
            }
            val pa = RecordingNavPainter(lens600.width, lens600.height)
            composer.compose(pa, NavState.Arrived("Prova", t), null, lens600, t + 60_000, "")
            composer.compose(pa, NavState.Idle, null, lens600, t + 70_000, "")
            assertEquals(0, pa.saveDepth)
            t += 600_000
        }
    }

    @Test fun exceptionInsideTheMap_leavesNoOpenSave_andNextFrameDraws() {
        var broken = true
        val composer = NavMapComposer<Any>(512, { if (broken) throw IllegalStateException("tile") else anyTile }, rome)
        val s = NavSampleScenes.all().first { it.name.startsWith("17") }
        val p = RecordingNavPainter(lens600.width, lens600.height)
        try {
            composer.compose(p, s.state, s.fix, lens600, NavSampleScenes.NOW_MS, "", s.style)
            fail("il tile rotto doveva interrompere il disegno")
        } catch (e: IllegalStateException) {
            // atteso
        }
        assertEquals("ritagli lasciati aperti", 0, p.saveDepth)
        broken = false
        val c = composer.compose(p, s.state, s.fix, lens600, NavSampleScenes.NOW_MS + 1_000, "", s.style)
        assertEquals(0, p.saveDepth)
        assertTrue(c.view != null)
    }
}
