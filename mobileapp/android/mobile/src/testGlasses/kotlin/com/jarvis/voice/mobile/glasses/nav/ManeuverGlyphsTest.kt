package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManeuverGlyphsTest {

    @Test
    fun ogniManovraHaUnDisegnoNelRiquadro() {
        for (m in NavManeuver.entries) {
            val g = ManeuverGlyphs.shape(m, roundaboutExit = 2)
            assertFalse("$m vuoto", g.isEmpty)
            val (x0, y0, x1, y1) = g.bounds().toList()
            assertTrue("$m esce: $x0,$y0,$x1,$y1", x0 >= -0.01 && y0 >= -0.01 && x1 <= 100.01 && y1 <= 100.01)
            // Almeno una parte in evidenza: non solo contesto grigio
            assertTrue("$m tutto spento", g.strokes.any { !it.dim } || g.polygons.any { !it.dim } || g.circles.any { !it.dim })
        }
    }

    @Test
    fun famiglieCoperte() {
        val used = NavManeuver.entries.map { ManeuverGlyphs.spec(it).family }.toSet()
        assertEquals(GlyphFamily.entries.toSet(), used)
        assertTrue(used.size >= 14)
    }

    @Test
    fun specificheAttese() {
        fun s(m: NavManeuver) = ManeuverGlyphs.spec(m)
        assertEquals(GlyphSpec(GlyphFamily.TURN, -1, -90.0), s(NavManeuver.TURN_LEFT))
        assertEquals(GlyphSpec(GlyphFamily.TURN, 1, 45.0), s(NavManeuver.TURN_SLIGHT_RIGHT))
        assertEquals(GlyphSpec(GlyphFamily.TURN, 1, 135.0), s(NavManeuver.TURN_SHARP_RIGHT))
        assertEquals(GlyphFamily.KEEP, s(NavManeuver.TURN_KEEP_LEFT).family)
        assertEquals(GlyphFamily.STRAIGHT, s(NavManeuver.NAME_CHANGE).family)
        assertEquals(GlyphFamily.STRAIGHT, s(NavManeuver.UNKNOWN).family)
        // Immissione non specificata con guida a destra: ci si sposta a sinistra
        assertEquals(-1, s(NavManeuver.MERGE_UNSPECIFIED).side)
        assertEquals(1, ManeuverGlyphs.spec(NavManeuver.MERGE_UNSPECIFIED, NavDrivingSide.LEFT).side)
        // Rampe
        assertEquals(GlyphSpec(GlyphFamily.OFF_RAMP, 1, 45.0), s(NavManeuver.OFF_RAMP_UNSPECIFIED))
        assertEquals(GlyphSpec(GlyphFamily.ON_RAMP, -1, -30.0, keep = true), s(NavManeuver.ON_RAMP_KEEP_LEFT))
        assertEquals(180.0, s(NavManeuver.OFF_RAMP_U_TURN_COUNTERCLOCKWISE).angleDeg!!, 0.0)
        // Rotonde: angolo nominale e verso
        assertEquals(-90.0, s(NavManeuver.ROUNDABOUT_LEFT_COUNTERCLOCKWISE).angleDeg!!, 0.0)
        assertEquals(0.0, s(NavManeuver.ROUNDABOUT_STRAIGHT_CLOCKWISE).angleDeg!!, 0.0)
        assertEquals(-160.0, s(NavManeuver.ROUNDABOUT_U_TURN_COUNTERCLOCKWISE).angleDeg!!, 0.0)
        assertNull(s(NavManeuver.ROUNDABOUT_COUNTERCLOCKWISE).angleDeg)
        assertTrue(s(NavManeuver.ROUNDABOUT_RIGHT_CLOCKWISE).clockwise)
        assertFalse(s(NavManeuver.ROUNDABOUT_RIGHT_COUNTERCLOCKWISE).clockwise)
        assertEquals(GlyphFamily.ROUNDABOUT_EXIT, s(NavManeuver.ROUNDABOUT_EXIT_CLOCKWISE).family)
        // Tutte le 20 rotonde finiscono nelle due famiglie delle rotonde
        for (m in NavManeuver.entries.filter { it.isRoundabout }) {
            assertTrue("$m", s(m).family == GlyphFamily.ROUNDABOUT || s(m).family == GlyphFamily.ROUNDABOUT_EXIT)
        }
    }

    @Test
    fun sinistraEDestraSonoSpeculari() {
        val pairs = listOf(
            NavManeuver.TURN_LEFT to NavManeuver.TURN_RIGHT,
            NavManeuver.TURN_SHARP_LEFT to NavManeuver.TURN_SHARP_RIGHT,
            NavManeuver.TURN_KEEP_LEFT to NavManeuver.TURN_KEEP_RIGHT,
            NavManeuver.FORK_LEFT to NavManeuver.FORK_RIGHT,
            NavManeuver.MERGE_LEFT to NavManeuver.MERGE_RIGHT,
            NavManeuver.TURN_U_TURN_COUNTERCLOCKWISE to NavManeuver.TURN_U_TURN_CLOCKWISE,
        )
        for ((l, r) in pairs) {
            val a = ManeuverGlyphs.shape(l).strokes.flatMap { it.points }
            val b = ManeuverGlyphs.shape(r).strokes.flatMap { it.points }
            assertEquals("$l/$r", a.size, b.size)
            for (i in a.indices) {
                assertEquals("$l/$r x[$i]", 100.0 - a[i].x, b[i].x, 1e-6)
                assertEquals("$l/$r y[$i]", a[i].y, b[i].y, 1e-6)
            }
        }
    }

    @Test
    fun rotondaAntiorariaGiraADestra() {
        // In Italia (antioraria) l'uscita a destra è un quarto d'anello, quella a sinistra tre quarti
        val right = ManeuverGlyphs.raw(ManeuverGlyphs.spec(NavManeuver.ROUNDABOUT_RIGHT_COUNTERCLOCKWISE))
        val left = ManeuverGlyphs.raw(ManeuverGlyphs.spec(NavManeuver.ROUNDABOUT_LEFT_COUNTERCLOCKWISE))
        val arcR = right.strokes[1].points
        val arcL = left.strokes[1].points
        assertTrue(arcL.size > arcR.size * 2)
        // Il primo passo dell'arco antiorario va verso destra (x cresce) partendo dal basso
        assertTrue(arcR[1].x > arcR[0].x)
        val cw = ManeuverGlyphs.raw(ManeuverGlyphs.spec(NavManeuver.ROUNDABOUT_RIGHT_CLOCKWISE)).strokes[1].points
        assertTrue(cw[1].x < cw[0].x)
    }

    @Test
    fun numeroDellUscitaAlCentro() {
        val g = ManeuverGlyphs.shape(NavManeuver.ROUNDABOUT_LEFT_COUNTERCLOCKWISE, roundaboutExit = 3)
        assertEquals(listOf("3"), g.labels.map { it.text })
        assertTrue(ManeuverGlyphs.shape(NavManeuver.ROUNDABOUT_LEFT_COUNTERCLOCKWISE).labels.isEmpty())
        assertTrue(ManeuverGlyphs.shape(NavManeuver.TURN_LEFT, roundaboutExit = 3).labels.isEmpty())
        // Rotonda senza direzione: anello col verso e il numero
        val generic = ManeuverGlyphs.shape(NavManeuver.ROUNDABOUT_COUNTERCLOCKWISE, roundaboutExit = 2)
        assertNotNull(generic.labels.firstOrNull { it.text == "2" })
    }

    @Test
    fun corsie() {
        for (shape in NavLaneShape.entries) {
            val on = ManeuverGlyphs.laneShape(shape, highlighted = true)
            val off = ManeuverGlyphs.laneShape(shape, highlighted = false)
            assertFalse(on.isEmpty)
            assertTrue(on.strokes.none { it.dim })
            assertTrue(off.strokes.all { it.dim } && off.polygons.all { it.dim })
        }
    }

    @Test
    fun arcoNelVersoGiusto() {
        val pts = ManeuverGlyphs.arcPoints(50.0, 50.0, 10.0, 180.0, -90.0)
        // Da sotto (50,60) a destra (60,50)
        assertEquals(50.0, pts.first().x, 1e-9)
        assertEquals(60.0, pts.first().y, 1e-9)
        assertEquals(60.0, pts.last().x, 1e-9)
        assertEquals(50.0, pts.last().y, 1e-9)
    }
}
