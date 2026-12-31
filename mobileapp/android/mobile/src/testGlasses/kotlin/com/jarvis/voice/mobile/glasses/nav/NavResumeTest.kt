package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Navigazione interrotta dalla morte del processo: record salvato e scadenza (luoghi pubblici). */
class NavResumeTest {

    private val t0 = 1_800_000_000_000L

    @Test fun coordinate_andataERitorno() {
        val r = NavResumeRecord(NavDestination.Coordinates(GeoPoint(45.46415, 9.1916), "Duomo di Milano"), NavTravelMode.WALKING, t0)
        val back = NavResume.parse(NavResume.toJson(r))
        assertEquals(r, back)
    }

    @Test fun placeId_andataERitorno() {
        val r = NavResumeRecord(NavDestination.Place("ChIJxyz", "Castello Sforzesco"), NavTravelMode.DRIVING, t0)
        assertEquals(r, NavResume.parse(NavResume.toJson(r)))
    }

    @Test fun recordRotti_null() {
        assertNull(NavResume.parse(null))
        assertNull(NavResume.parse(""))
        assertNull(NavResume.parse("non json"))
        assertNull(NavResume.parse("""{"label":"x","mode":"DRIVING"}"""))
        assertNull(NavResume.parse("""{"label":"x","placeId":"p","mode":"VOLO"}"""))
    }

    @Test fun scadenzaDiMezzOra() {
        val r = NavResumeRecord(NavDestination.Place("p", "x"), NavTravelMode.DRIVING, t0)
        assertTrue(NavResume.fresh(r, t0))
        assertTrue(NavResume.fresh(r, t0 + NavResume.MAX_AGE_MS))
        assertFalse(NavResume.fresh(r, t0 + NavResume.MAX_AGE_MS + 1))
        // Orologio indietro (record "nel futuro"): non vale
        assertFalse(NavResume.fresh(r, t0 - 60_000))
    }

    @Test fun toString_senzaCoordinateNeNome() {
        val r = NavResumeRecord(NavDestination.Coordinates(GeoPoint(45.46415, 9.1916), "Duomo di Milano"), NavTravelMode.WALKING, t0)
        assertFalse(r.toString().contains("45.4"))
        assertFalse(r.toString().contains("Duomo"))
    }
}
