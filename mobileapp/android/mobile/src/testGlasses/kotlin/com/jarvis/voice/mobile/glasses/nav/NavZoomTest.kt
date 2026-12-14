package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Test

class NavZoomTest {

    private fun kmh(v: Float) = v / 3.6f

    @Test
    fun obiettiviPerVelocitaEDistanza() {
        val d = NavTravelMode.DRIVING
        assertEquals(17, NavMapZoom.target(kmh(5f), 2_000, NavTravelMode.WALKING).zoom)
        // A piedi resta 17 anche correndo
        assertEquals(17, NavMapZoom.target(kmh(20f), 2_000, NavTravelMode.WALKING).zoom)
        assertEquals(17, NavMapZoom.target(kmh(10f), 2_000, d).zoom)
        assertEquals(16, NavMapZoom.target(kmh(30f), 2_000, d).zoom)
        assertEquals(NavMapZoom.Target(17, true), NavMapZoom.target(kmh(30f), 120, d))
        assertEquals(15, NavMapZoom.target(kmh(70f), 120, d).zoom)
        assertEquals(14, NavMapZoom.target(kmh(110f), 2_000, d).zoom)
        assertEquals(NavMapZoom.Target(15, true), NavMapZoom.target(kmh(110f), 400, d))
        // Senza velocità si tiene il precedente
        assertEquals(14, NavMapZoom.target(null, 2_000, d, previous = 14).zoom)
        assertEquals(16, NavMapZoom.target(null, 2_000, d).zoom)
    }

    @Test
    fun isteresiDiCinqueSecondi() {
        val z = NavMapZoom()
        val d = NavTravelMode.DRIVING
        assertEquals(16.0, z.update(0, kmh(30f), 2_000, d), 1e-9)
        // Sopra 50 km/h per 4 s: resta 16
        var t = 0L
        repeat(4) {
            t += 1_000
            assertEquals(16.0, z.update(t, kmh(60f), 2_000, d), 1e-9)
        }
        // Torna sotto per un secondo: il conteggio riparte
        t += 1_000
        z.update(t, kmh(40f), 2_000, d)
        repeat(4) {
            t += 1_000
            z.update(t, kmh(60f), 2_000, d)
        }
        assertEquals(16, z.adoptedZoom())
        t += 1_000
        z.update(t, kmh(60f), 2_000, d)
        assertEquals(16, z.adoptedZoom())
        // Cinque secondi pieni dal primo fotogramma sopra 50: adotta 15
        t += 1_000
        z.update(t, kmh(60f), 2_000, d)
        assertEquals(15, z.adoptedZoom())
    }

    @Test
    fun vicinoAllaManovraStringeSubitoEScorreGradualmente() {
        val z = NavMapZoom()
        val d = NavTravelMode.DRIVING
        z.update(0, kmh(40f), 1_000, d)
        assertEquals(16, z.adoptedZoom())
        // Entro 150 m: 17 adottato subito, ma lo zoom mostrato sale di 0,5 al secondo
        assertEquals(16.5, z.update(1_000, kmh(40f), 140, d), 1e-9)
        assertEquals(17, z.adoptedZoom())
        assertEquals(17.0, z.update(2_000, kmh(40f), 100, d), 1e-9)
        assertEquals(17.0, z.update(3_000, kmh(40f), 80, d), 1e-9)
    }

    @Test
    fun unBuconeDiTempoNonFaSaltare() {
        val z = NavMapZoom()
        val d = NavTravelMode.DRIVING
        z.update(0, kmh(30f), 2_000, d)
        z.update(1_000, kmh(30f), 100, d) // adotta 17 subito
        // Dieci secondi senza fotogrammi: al più due secondi di passo (1 livello)
        assertEquals(17.0, z.update(11_000, kmh(30f), 100, d), 1e-9)
        z.reset()
        assertEquals(null, z.adoptedZoom())
    }
}
