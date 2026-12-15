package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavManeuverKeyTest {

    private fun g(step: Int?, rerouted: Long? = null, rerouting: Boolean = false) = NavSampleScenes.guiding(
        100.0, step?.let { NavStep(NavManeuver.TURN_LEFT, stepNumber = it) }, 100, rerouting = rerouting,
    ).copy(reroutedAtMs = rerouted)

    @Test fun stepAndRerouteMakeTheKey() {
        assertEquals(NavManeuverKey.of(g(14)), NavManeuverKey.of(g(14).copy(distanceToStepM = 30)))
        assertNotEquals(NavManeuverKey.of(g(14)), NavManeuverKey.of(g(15)))
        assertNotEquals(NavManeuverKey.of(g(14)), NavManeuverKey.of(g(14, rerouted = 5_000)))
        assertNotEquals(NavManeuverKey.of(g(14)), NavManeuverKey.of(g(14, rerouting = true)))
    }

    @Test fun otherStates() {
        assertNull(NavManeuverKey.of(NavState.Idle))
        assertEquals(NavManeuverKey.ARRIVED, NavManeuverKey.of(NavState.Arrived("x", 1)))
        // Senza numero di passo conta la manovra; niente coordinate nella chiave
        val k = NavManeuverKey.of(g(null))!!
        assertEquals(false, k.contains("45."))
    }
}
