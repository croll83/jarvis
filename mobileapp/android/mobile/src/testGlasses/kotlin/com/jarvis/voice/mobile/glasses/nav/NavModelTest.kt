package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavModelTest {

    @Test
    fun maneuverCopreTuttiIValoriDellSdk() {
        assertEquals(66, NavManeuver.entries.size)
        for (v in 0..65) assertEquals(v, NavManeuver.fromSdk(v).sdk)
        assertEquals(NavManeuver.UNKNOWN, NavManeuver.fromSdk(999))
    }

    @Test
    fun rotondeEVerso() {
        assertTrue(NavManeuver.ROUNDABOUT_EXIT_COUNTERCLOCKWISE.isRoundabout)
        assertFalse(NavManeuver.ROUNDABOUT_EXIT_COUNTERCLOCKWISE.isClockwise)
        assertTrue(NavManeuver.ROUNDABOUT_LEFT_CLOCKWISE.isClockwise)
        assertFalse(NavManeuver.FERRY_BOAT.isRoundabout)
        assertEquals(20, NavManeuver.entries.count { it.isRoundabout })
    }

    @Test
    fun corsieELatoDiGuida() {
        assertEquals(NavLaneShape.U_TURN_RIGHT, NavLaneShape.fromSdk(9))
        assertEquals(NavLaneShape.UNKNOWN, NavLaneShape.fromSdk(42))
        assertEquals(NavDrivingSide.RIGHT, NavDrivingSide.fromSdk(2))
    }

    @Test
    fun coordinateMaiNelToString() {
        val p = GeoPoint(45.4642035, 9.1899817)
        val fix = NavFix(p, bearingDeg = 90f, speedMps = 1.5f, accuracyM = 4f, atMs = 10L)
        val route = NavRoute(1, listOf(p, p))
        val dest = NavDestination.Coordinates(p, "casa")
        val sim = NavSimulation(dest, NavTravelMode.WALKING, p)
        val state = NavState.Guiding(
            destinationLabel = "casa", travelMode = NavTravelMode.WALKING, step = null,
            distanceToStepM = 120, timeToStepS = 80, remainingDistanceM = 900, remainingTimeS = 600,
            etaEpochMs = null, route = route, startedAtMs = 0, updatedAtMs = 1,
        )
        for (s in listOf(p, fix, route, dest, sim, state).map { it.toString() }) {
            assertFalse(s, s.contains("45.46") || s.contains("9.18"))
        }
    }

    @Test
    fun impronteInEsadecimaleMaiuscolo() {
        assertEquals("3191B4DF", NavKeys.hexUpper(byteArrayOf(0x31, 0x91.toByte(), 0xB4.toByte(), 0xDF.toByte())))
    }
}
