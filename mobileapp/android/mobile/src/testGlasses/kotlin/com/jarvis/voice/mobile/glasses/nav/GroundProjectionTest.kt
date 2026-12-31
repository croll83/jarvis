package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Matematica della vista 3D (DESIGN-navigazione.md, sezione 9). */
class GroundProjectionTest {

    private val p = GroundProjection.forMap(150f, 456f, 600f)

    @Test fun anchor_mapsToItself_withUnitHorizontalScale() {
        val a = p.project(0f, 0f)!!
        assertEquals(300.0, a.x, 1e-6)
        assertEquals(p.anchorY.toDouble(), a.y, 1e-4)
        val r = p.project(100f, 0f)!!
        assertEquals(400.0, r.x, 1e-4)
        assertEquals(1f, p.scaleAt(0f), 1e-6f)
        // Compressione verticale alla posizione
        val ahead = p.project(0f, -1f)!!
        assertEquals(GroundProjection.COMPRESSION.toDouble(), p.anchorY - ahead.y, 3e-3)
    }

    @Test fun layout_fromMapArea() {
        assertEquals(150f + 0.80f * 306f, p.anchorY, 1e-3f)
        assertEquals(150f + 0.03f * 306f, p.horizonY, 1e-3f)
        assertEquals((p.anchorY - p.horizonY) / GroundProjection.COMPRESSION, p.d0, 1e-3f)
    }

    @Test fun roundTrip() {
        for (gx in listOf(-500f, -20f, 0f, 75f, 900f)) for (gy in listOf(-1500f, -300f, 0f, 60f)) {
            val s = p.project(gx, gy)!!
            val g = p.unproject(s.x.toFloat(), s.y.toFloat())!!
            assertEquals(gx.toDouble(), g.x, 0.05 * (1 + kotlin.math.abs(gy) / 100))
            assertEquals(gy.toDouble(), g.y, 0.05 * (1 + kotlin.math.abs(gy) / 100))
        }
    }

    @Test fun fartherIsSmaller_andNeverPastHorizon() {
        var last = Float.MAX_VALUE
        var lastY = Double.MAX_VALUE
        for (gy in listOf(0f, -100f, -400f, -1600f, -100_000f)) {
            val k = p.scaleAt(gy)
            assertTrue(k < last)
            last = k
            val y = p.project(0f, gy)!!.y
            assertTrue(y < lastY)
            assertTrue(y > p.horizonY)
            lastY = y
        }
    }

    @Test fun behindCamera_andAboveHorizon_areNull() {
        assertNull(p.project(0f, p.d0))
        assertNull(p.project(0f, p.d0 + 10f))
        assertNull(p.unproject(300f, p.horizonY))
        assertNull(p.unproject(300f, p.horizonY - 20f))
        assertNotNull(p.unproject(300f, p.horizonY + 1f))
    }

    @Test fun matrix_matchesProject() {
        val m = p.matrix
        for ((gx, gy) in listOf(0f to 0f, 120f to -300f, -250f to 40f)) {
            val w = m[6] * gx + m[7] * gy + m[8]
            val x = (m[0] * gx + m[1] * gy + m[2]) / w
            val y = (m[3] * gx + m[4] * gy + m[5]) / w
            val s = p.project(gx, gy)!!
            assertEquals(s.x, x.toDouble(), 1e-2)
            assertEquals(s.y, y.toDouble(), 1e-2)
        }
    }

    @Test fun groundQuad_containsAnchorAndPointsAhead() {
        val q = p.groundQuad(0f, 600f, 456f, 3 * p.d0)
        // Vicino: dietro la posizione (gy > 0), stretto; lontano: largo
        assertTrue(q[0].y > 0 && q[3].y < 0)
        assertTrue(q[3].x < q[0].x && q[2].x > q[1].x)
        fun inside(x: Double, y: Double) = y <= q[0].y && y >= q[3].y &&
            x >= q[0].x + (q[3].x - q[0].x) * (q[0].y - y) / (q[0].y - q[3].y) &&
            x <= q[1].x + (q[2].x - q[1].x) * (q[1].y - y) / (q[1].y - q[2].y)
        assertTrue(inside(0.0, 0.0))
        assertTrue(inside(0.0, -2.0 * p.d0))
        assertTrue(inside(-500.0, -2.0 * p.d0))
    }

    @Test fun screenY_isProjectY() {
        assertEquals(p.project(0f, -800f)!!.y.toFloat(), p.screenY(-800f), 1e-3f)
    }
}
