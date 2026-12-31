package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Righe del log per misurare la lente nera sul campo: secondi con la sessione aperta, batteria, ritorno della mappa. */
class NavDarkMeterTest {

    private val t0 = 500_000L

    @Test fun stretchEndedByTheMap() {
        val m = NavDarkMeter()
        assertEquals("lente nera inizio: tratto=1 batt=61 link=MEDIUM", m.onDark(t0, 61, "MEDIUM"))
        assertTrue(m.running)
        // Card nera rimandata (dopo una pausa): lo stesso tratto
        assertNull(m.onDark(t0 + 10_000, 61, "LOW"))
        assertEquals(30, m.openS(t0 + 30_000))
        m.onMapWanted(t0 + 65_000)
        m.onMapWanted(t0 + 65_200)
        assertEquals(
            "lente nera fine: tratto=1 esito=mappa nero_s=65 aperta_s=65 sessione=tenuta batt=61->60 link=MEDIUM->LOW mappa_ms=420",
            m.onEnd(t0 + 65_420, "mappa", 60, "LOW", map = true),
        )
        assertFalse(m.running)
        assertNull(m.onEnd(t0 + 66_000, "mappa", 60, "LOW", map = true))
    }

    @Test fun sessionEndedInTheDark_openTimeStops() {
        val m = NavDarkMeter()
        m.onDark(t0, 61, "LOW")
        assertEquals("lente nera: tratto=1 sessione finita dopo 38 s, non la riapro per il nero", m.onSessionDown(t0 + 38_000))
        assertNull(m.onSessionDown(t0 + 39_000))
        assertEquals(
            "lente nera fine: tratto=1 esito=mappa nero_s=100 aperta_s=38 sessione=finita batt=61->- link=LOW->- mappa_ms=2000",
            m.also { it.onMapWanted(t0 + 98_000) }.onEnd(t0 + 100_000, "mappa", null, null, map = true),
        )
        m.onDark(t0 + 120_000, 60, "LOW")
        assertEquals("lente nera in tutto: tratti=2 aperta_s=48 sessioni_finite=1", m.summary(t0 + 130_000))
    }

    @Test fun contentInTheDark_noMapTime() {
        val m = NavDarkMeter()
        m.onDark(t0, 50, "LOW")
        m.onMapWanted(t0 + 1_000)
        m.onMapNotWanted()
        assertEquals(
            "lente nera fine: tratto=1 esito=card nero_s=5 aperta_s=5 sessione=tenuta batt=50->50 link=LOW->LOW",
            m.onEnd(t0 + 5_000, "card", 50, "LOW"),
        )
        m.reset()
        assertNull(m.summary(t0 + 6_000))
        assertEquals(0, m.openS(t0 + 6_000))
    }
}
