package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Compensazione del ritardo lungo il percorso (sezione 9). */
class NavPredictTest {

    private val now = NavSampleScenes.NOW_MS
    private val turn = NavStep(NavManeuver.TURN_RIGHT, "Via Dante", "Via Dante", stepNumber = 3)
    private val next = NavStep(NavManeuver.TURN_LEFT, "Via Lanza", "Via Lanza", distanceFromPrevM = 90, stepNumber = 4)

    private fun along(fix: NavFix, g: NavState.Guiding): Double {
        val r = g.route!!.remaining
        val (i, off) = TileMath.locate(r, fix.point)
        var d = off
        for (k in 0 until i) d += TileMath.distanceM(r[k], r[k + 1])
        return d
    }

    @Test fun advancesAlongRoute_andDistancesShrink() {
        val g = NavSampleScenes.guiding(300.0, turn, 150, next).copy(updatedAtMs = now)
        val fix = NavSampleScenes.fixAt(300.0, 10f, ageMs = 0)
        val r = NavPredict.predict(g, fix, now + 2_000)
        assertEquals(20.0, r.advancedM, 0.01)
        assertEquals(130, r.state.distanceToStepM)
        assertEquals(g.remainingDistanceM!! - 20, r.state.remainingDistanceM)
        assertEquals(g.remainingTimeS!! - 2, r.state.remainingTimeS)
        assertEquals(20.0, along(r.fix!!, g) - along(fix, g), 0.5)
        // Direzione dal tratto del percorso
        assertTrue(r.fix!!.bearingDeg != null)
    }

    @Test fun usesFixAgeForPosition_andNavInfoAgeForDistance() {
        val g = NavSampleScenes.guiding(300.0, turn, 150).copy(updatedAtMs = now - 1_000)
        val fix = NavSampleScenes.fixAt(300.0, 10f, ageMs = 500)
        val r = NavPredict.predict(g, fix, now + 1_000)
        assertEquals(130, r.state.distanceToStepM)               // 2 s dal NavInfo
        assertEquals(15.0, along(r.fix!!, g) - along(fix, g), 0.5) // 1,5 s dal fix
    }

    @Test fun neverPastTheManeuver_staysAtZeroOnTheSameStep() {
        // Review della 0.7.1, punto 3: la manovra dopo arriva solo dal motore, non dalla stima
        val g = NavSampleScenes.guiding(300.0, turn, 10, next).copy(updatedAtMs = now)
        val fix = NavSampleScenes.fixAt(300.0, 15f, ageMs = 0)
        val r = NavPredict.predict(g, fix, now + 2_000)
        assertEquals(turn, r.state.step)
        assertEquals(next, r.state.next)
        assertEquals(0, r.state.distanceToStepM)
        assertEquals(10.0, r.advancedM, 0.01)
        // La posizione si ferma al punto della svolta (10 m), non 30 m più avanti
        assertEquals(10.0, along(r.fix!!, g) - along(fix, g), 0.5)
        assertEquals(g.remainingDistanceM!! - 10, r.state.remainingDistanceM)
    }

    @Test fun pastTheManeuver_withoutNext_staysAtZero() {
        val g = NavSampleScenes.guiding(300.0, turn, 10).copy(updatedAtMs = now)
        val r = NavPredict.predict(g, NavSampleScenes.fixAt(300.0, 15f, ageMs = 0), now + 2_000)
        assertEquals(turn, r.state.step)
        assertEquals(0, r.state.distanceToStepM)
    }

    @Test fun bounded_by4sAnd150m() {
        val g = NavSampleScenes.guiding(100.0, turn, 900).copy(updatedAtMs = now)
        val r = NavPredict.predict(g, NavSampleScenes.fixAt(100.0, 50f, ageMs = 0), now + 10_000)
        assertEquals(150.0, r.advancedM, 0.01)
        val slow = NavPredict.predict(g, NavSampleScenes.fixAt(100.0, 10f, ageMs = 0), now + 10_000)
        assertEquals(40.0, slow.advancedM, 0.01)
    }

    @Test fun noAdvance_whenSlowRerouteWeakOrRaw() {
        val g = NavSampleScenes.guiding(300.0, turn, 150).copy(updatedAtMs = now)
        val target = now + 2_000
        assertSame(g, NavPredict.predict(g, NavSampleScenes.fixAt(300.0, 0.5f, ageMs = 0), target).state)
        assertSame(g, NavPredict.predict(g, NavSampleScenes.fixAt(300.0, 10f, ageMs = 0, accuracyM = 40f), target).state)
        assertSame(g, NavPredict.predict(g, NavSampleScenes.fixAt(300.0, 10f, ageMs = 0).copy(snapped = false), target).state)
        val rr = g.copy(rerouting = true)
        assertSame(rr, NavPredict.predict(rr, NavSampleScenes.fixAt(300.0, 10f, ageMs = 0), target).state)
        assertSame(g, NavPredict.predict(g, null, target).state)
    }

    @Test fun check_matchesPredictionToActual() {
        val c = NavPredictionCheck()
        c.onPredicted(1_000, 500)
        c.onPredicted(2_000, 480)
        assertEquals(10, c.onActual(2_100, 490))
        // Stesso NavInfo due volte: una sola misura
        assertNull(c.onActual(2_100, 490))
        // Nessuna previsione vicina
        assertNull(c.onActual(9_000, 100))
    }
}
