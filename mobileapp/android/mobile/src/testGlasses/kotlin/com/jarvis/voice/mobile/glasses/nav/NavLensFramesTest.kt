package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cadenza dei fotogrammi verso la lente e testi brevi della navigazione. */
class NavLensFramesTest {

    private val t0 = 1_000_000L

    private fun info(
        seq: Long,
        text: String = "TURN_RIGHT|150 m|Via Roma",
        shift: Float = 0f,
        rotation: Float = 0f,
        moving: Boolean = true,
        mode: NavFrameMode = NavFrameMode.FULL,
    ) = NavFrameInfo(seq, mode, drawMs = 20, textKey = text, shiftSincePx = shift, rotationSinceDeg = rotation, moving = moving)

    @Test fun firstFrame_alwaysAdopted() {
        assertTrue(NavLensFrames().shouldAdopt(info(1), t0))
    }

    @Test fun nothingChanged_notAdopted() {
        val f = NavLensFrames()
        f.onSent(info(1), t0)
        assertFalse(f.shouldAdopt(info(2, shift = 11.9f, rotation = 3.9f), t0 + 1_000))
    }

    @Test fun textChange_adopted() {
        val f = NavLensFrames()
        f.onSent(info(1), t0)
        assertTrue(f.shouldAdopt(info(2, text = "TURN_RIGHT|100 m|Via Roma"), t0 + 1_000))
    }

    @Test fun shiftOrRotation_adopted() {
        val f = NavLensFrames()
        f.onSent(info(1), t0)
        assertTrue(f.shouldAdopt(info(2, shift = 12.5f), t0 + 1_000))
        assertTrue(f.shouldAdopt(info(3, rotation = 4.5f), t0 + 1_000))
    }

    @Test fun moving_every3s_stillNot() {
        val f = NavLensFrames()
        f.onSent(info(1), t0)
        assertFalse(f.shouldAdopt(info(2), t0 + 2_999))
        assertTrue(f.shouldAdopt(info(3), t0 + 3_000))
        assertFalse(f.shouldAdopt(info(4, moving = false), t0 + 30_000))
    }

    @Test fun fewerMissingTiles_adoptedEvenStandingStill() {
        val f = NavLensFrames()
        // Fermi al semaforo dopo un cambio di zoom: fotogramma mandato con 4 tile neri
        f.onSent(info(1, moving = false).copy(tilesMissing = 4), t0)
        assertFalse(f.shouldAdopt(info(2, moving = false).copy(tilesMissing = 4), t0 + 1_000))
        // I tile arrivano: si rimanda anche senza spostamento né testo nuovo
        assertTrue(f.shouldAdopt(info(3, moving = false).copy(tilesMissing = 1), t0 + 2_000))
        f.onSent(info(3, moving = false).copy(tilesMissing = 1), t0 + 2_000)
        assertTrue(f.shouldAdopt(info(4, moving = false).copy(tilesMissing = 0), t0 + 3_000))
        // Più buchi di prima (zoom nuovo) non bastano da soli
        assertFalse(f.shouldAdopt(info(5, moving = false).copy(tilesMissing = 3), t0 + 3_000))
    }

    @Test fun modesAreIndependent() {
        val f = NavLensFrames()
        f.onSent(info(1), t0)
        assertTrue(f.shouldAdopt(info(2, mode = NavFrameMode.STRIP), t0 + 500))
        f.onSent(info(2, mode = NavFrameMode.STRIP), t0 + 500)
        assertFalse(f.shouldAdopt(info(3, mode = NavFrameMode.STRIP), t0 + 600))
    }

    @Test fun reset_forgetsLastSent() {
        val f = NavLensFrames()
        f.onSent(info(1), t0)
        f.reset()
        assertTrue(f.shouldAdopt(info(2), t0 + 100))
    }

    @Test fun sendStats_percentilesAndMeasureEvery10() {
        val s = NavLensFrames.SendStats(capacity = 100)
        assertNull(s.percentile(50))
        for (ms in 1L..20L) {
            s.add(ms * 10)
            assertEquals("n=$ms", ms % 10 == 0L, s.measureNow())
        }
        assertEquals(100L, s.percentile(50))
        assertEquals(190L, s.percentile(95))
        assertEquals(200L, s.percentile(100))
        s.reset()
        assertEquals(0L, s.count)
    }

    @Test fun sendStats_keepsOnlyLastValues() {
        val s = NavLensFrames.SendStats(capacity = 3)
        listOf(1000L, 1000L, 1000L, 10L, 20L, 30L).forEach(s::add)
        assertEquals(30L, s.percentile(100))
        assertEquals(6L, s.count)
    }

    @Test fun distanceText_rounding() {
        assertEquals("40 m", NavLensFrames.distanceText(37))
        assertEquals("100 m", NavLensFrames.distanceText(97))
        assertEquals("150 m", NavLensFrames.distanceText(160))
        assertEquals("300 m", NavLensFrames.distanceText(276))
        assertEquals("400 m", NavLensFrames.distanceText(351))
        assertEquals("1 km", NavLensFrames.distanceText(970))
        assertEquals("1,2 km", NavLensFrames.distanceText(1_240))
        assertEquals("12 km", NavLensFrames.distanceText(12_030))
        assertEquals("0 m", NavLensFrames.distanceText(-5))
    }

    @Test fun navLine_texts() {
        fun guiding(step: NavStep?, d: Int?, rerouting: Boolean = false) = NavState.Guiding(
            destinationLabel = "casa", travelMode = NavTravelMode.DRIVING, step = step, distanceToStepM = d,
            timeToStepS = 20, remainingDistanceM = 5_000, remainingTimeS = 600, etaEpochMs = null,
            rerouting = rerouting, startedAtMs = 0, updatedAtMs = 0,
        )
        assertEquals("Tra 300 m a destra", NavLensFrames.navLine(guiding(NavStep(NavManeuver.TURN_RIGHT), 290)))
        assertEquals("Tra 150 m alla rotonda, 2a uscita",
            NavLensFrames.navLine(guiding(NavStep(NavManeuver.ROUNDABOUT_RIGHT_COUNTERCLOCKWISE, roundaboutExit = 2), 160)))
        assertEquals("Tra 1,2 km esci a destra", NavLensFrames.navLine(guiding(NavStep(NavManeuver.OFF_RAMP_RIGHT), 1_200)))
        assertEquals("Leggermente a sinistra", NavLensFrames.navLine(guiding(NavStep(NavManeuver.TURN_SLIGHT_LEFT), null)))
        assertEquals("Ricalcolo il percorso", NavLensFrames.navLine(guiding(NavStep(NavManeuver.TURN_RIGHT), 100, rerouting = true)))
        assertEquals("", NavLensFrames.navLine(guiding(null, 100)))
        assertEquals("Calcolo il percorso", NavLensFrames.navLine(NavState.Routing("casa", NavTravelMode.WALKING)))
        assertEquals("", NavLensFrames.navLine(NavState.Idle))
    }

    @Test fun maneuverText_coversEveryManeuver() {
        // Ogni manovra ha un testo senza spazi in coda (niente "tieni la " senza lato)
        for (m in NavManeuver.entries) {
            val t = NavLensFrames.maneuverText(NavStep(m, roundaboutExit = 1))
            assertEquals(m.name, t.trim(), t)
        }
        assertEquals("tieni la sinistra", NavLensFrames.maneuverText(NavStep(NavManeuver.TURN_KEEP_LEFT)))
        assertEquals("inversione a U", NavLensFrames.maneuverText(NavStep(NavManeuver.TURN_U_TURN_CLOCKWISE)))
        assertEquals("arrivo a destra", NavLensFrames.maneuverText(NavStep(NavManeuver.DESTINATION_RIGHT)))
        assertEquals("dritto", NavLensFrames.maneuverText(NavStep(NavManeuver.STRAIGHT)))
    }
}
