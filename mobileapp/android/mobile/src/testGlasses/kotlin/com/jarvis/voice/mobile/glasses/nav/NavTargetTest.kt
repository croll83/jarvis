package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.mobile.glasses.nav.NavStart.Facts
import com.jarvis.voice.mobile.glasses.nav.NavStart.Need
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Posto aperto, condivisione, controlli prima di Avvia e testi. */
class NavTargetTest {

    private val duomo = GeoPoint(45.46415, 9.1916)

    @Test
    fun destinazione() {
        assertEquals(NavDestination.Place("ChIJ1", "Duomo"), NavTarget("Duomo", point = duomo, placeId = "ChIJ1").destination())
        assertEquals(NavDestination.Coordinates(duomo, "Duomo"), NavTarget("Duomo", point = duomo).destination())
        assertNull(NavTarget("Duomo").destination())
    }

    @Test
    fun linkDiCondivisione() {
        val place = NavTarget("Caffè Città & Co", "Piazza Libertà 1, Milano", duomo, "ChIJ_1")
        assertEquals(
            "Caffè Città & Co\nhttps://www.google.com/maps/search/?api=1&query=" +
                "Caff%C3%A8%20Citt%C3%A0%20%26%20Co%2C%20Piazza%20Libert%C3%A0%201%2C%20Milano&query_place_id=ChIJ_1",
            NavShare.text(place),
        )
        assertEquals("https://www.google.com/maps/search/?api=1&query=45.464150%2C9.191600", NavShare.link(NavTarget("Punto", point = duomo)))
        assertNull(NavShare.text(NavTarget("Niente")))
    }

    @Test
    fun controlliPrimaDiAvvia() {
        val all = Facts(hasKey = true, termsAccepted = true, preciseLocation = true, locationOn = true, navigating = false)
        assertNull(NavStart.next(all))
        assertEquals(Need.KEY, NavStart.next(Facts(false, false, false, false, true)))
        assertEquals(Need.TERMS, NavStart.next(Facts(true, false, false, false, true)))
        assertEquals(Need.PRECISE_LOCATION, NavStart.next(Facts(true, true, false, false, true)))
        assertEquals(Need.LOCATION_ON, NavStart.next(Facts(true, true, true, false, true)))
        assertEquals(Need.CHANGE_DESTINATION, NavStart.next(all.copy(navigating = true)))
        assertNull(NavStart.next(all.copy(navigating = true), changeConfirmed = true))
        // Confermare il cambio non salta gli altri controlli
        assertEquals(Need.LOCATION_ON, NavStart.next(all.copy(navigating = true, locationOn = false), changeConfirmed = true))
    }

    @Test
    fun avviaDuePerLoStessoPosto() {
        val auto = NavTravelMode.DRIVING
        fun again(t: NavTarget, d: NavDestination?, m: NavTravelMode = auto) = NavStart.alreadyComputing(t, auto, d?.let { NavComputing(it, m) })
        val google = NavTarget("Duomo", point = duomo, placeId = "ChIJ1")
        assertTrue(again(google, NavDestination.Place("ChIJ1", "Duomo di Milano")))
        assertFalse(again(google, NavDestination.Place("ChIJ2", "Duomo")))
        // un preferito a coordinate e lo stesso posto trovato da Google
        assertTrue(again(google, NavDestination.Coordinates(duomo, "Il mio Duomo")))
        assertFalse(again(google, NavDestination.Coordinates(GeoPoint(45.4655, 9.1916), "Altro")))
        // altro mezzo, o niente in calcolo: i controlli di sempre
        assertFalse(again(google, NavDestination.Place("ChIJ1", "Duomo"), NavTravelMode.WALKING))
        assertFalse(again(google, null))
        assertEquals("NavComputing(destination=Place(***), mode=DRIVING)", NavComputing(NavDestination.Place("ChIJ1", "Duomo"), auto).toString())
    }

    @Test
    fun mezzoDiPartenza() {
        assertEquals(NavTravelMode.WALKING, NavStart.mode(null, 499))
        assertEquals(NavTravelMode.DRIVING, NavStart.mode(null, 500))
        assertEquals(NavTravelMode.DRIVING, NavStart.mode(null, null))
        assertEquals(NavTravelMode.CYCLING, NavStart.mode(NavTravelMode.CYCLING, 100))
    }

    @Test
    fun quandoNonSiSenteNiente() {
        assertFalse(NavStart.silent(glassesConnected = true, phoneVoice = false, NavTravelMode.WALKING))
        assertFalse(NavStart.silent(glassesConnected = false, phoneVoice = null, NavTravelMode.DRIVING))
        assertTrue(NavStart.silent(glassesConnected = false, phoneVoice = null, NavTravelMode.WALKING))
        assertTrue(NavStart.silent(glassesConnected = false, phoneVoice = false, NavTravelMode.DRIVING))
        assertFalse(NavStart.silent(glassesConnected = false, phoneVoice = true, NavTravelMode.CYCLING))
    }

    @Test
    fun testi() {
        assertEquals("1 min", NavText.duration(0))
        assertEquals("12 min", NavText.duration(740))
        assertEquals("1 h", NavText.duration(3_590))
        assertEquals("1 h 5 min", NavText.duration(3_900))
        assertEquals("41 min", NavText.duration(2_436))
        assertEquals("12 min · 3,4 km · arrivo 14:32", NavText.remaining(720, 3_400, "14:32"))
        assertEquals("", NavText.remaining(null, null, ""))
        assertEquals("Nessun preferito", NavText.favorites(0))
        assertEquals("1 preferito", NavText.favorites(1))
        assertEquals("4 preferiti", NavText.favorites(4))
    }

    @Test
    fun `lo stesso posto da un'altra parte`() {
        val p = GeoPoint(45.0, 9.0)
        val google = NavTarget("Museo", "Via Uno", p, "P1")
        assertTrue(google.samePlace(NavTarget("Il mio museo", "", p, "P1", favoriteId = "f")))
        assertFalse(google.samePlace(NavTarget("Museo", "", p, "P2")))
        assertFalse(google.samePlace(NavTarget("Museo", "", p)))
        assertTrue(NavTarget("A", point = p).samePlace(NavTarget("B", point = p)))
        assertFalse(NavTarget("A").samePlace(NavTarget("A")))
        assertFalse(google.samePlace(null))
    }
}
