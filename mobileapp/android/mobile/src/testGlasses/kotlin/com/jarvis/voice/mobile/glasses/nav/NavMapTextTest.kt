package com.jarvis.voice.mobile.glasses.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class NavMapTextTest {

    @Test
    fun arrotondamentoDistanze() {
        assertEquals("10 m", NavMapText.formatDistance(3))
        assertEquals("80 m", NavMapText.formatDistance(83))
        assertEquals("90 m", NavMapText.formatDistance(85))
        assertEquals("100 m", NavMapText.formatDistance(97))
        assertEquals("150 m", NavMapText.formatDistance(160))
        assertEquals("300 m", NavMapText.formatDistance(296))
        assertEquals("400 m", NavMapText.formatDistance(351))
        assertEquals("1,0 km", NavMapText.formatDistance(960))
        assertEquals("1,2 km", NavMapText.formatDistance(1_234))
        assertEquals("9,9 km", NavMapText.formatDistance(9_920))
        assertEquals("10 km", NavMapText.formatDistance(9_960))
        assertEquals("23 km", NavMapText.formatDistance(23_400))
    }

    @Test
    fun orarioEDurata() {
        val utc = TimeZone.getTimeZone("UTC")
        // 2026-12-14 13:05:00 UTC
        val t = 1_797_253_500_000L
        assertEquals("13:05", NavMapText.formatClock(t, utc))
        assertEquals("1 min", NavMapText.formatDuration(10))
        assertEquals("18 min", NavMapText.formatDuration(18 * 60 + 10))
        assertEquals("1 h 05", NavMapText.formatDuration(65 * 60))
        assertEquals("arrivo 13:05 · 12 km", NavMapText.arrivalLine(t, 600, 12_300, utc))
        assertEquals("10 min · 800 m", NavMapText.arrivalLine(null, 600, 800, utc))
        assertEquals("", NavMapText.arrivalLine(null, null, null, utc))
    }

    @Test
    fun tagliEARighe() {
        // Un carattere = 10 px
        val m: (String) -> Float = { it.length * 10f }
        assertEquals("Via Dante", NavMapText.ellipsize("Via Dante", 100f, m))
        assertEquals("Corso Buen…", NavMapText.ellipsize("Corso Buenos Aires", 110f, m))
        val lines = NavMapText.wrap("Chiave mancante: navigazione non disponibile in questa build", 200f, 2, m)
        assertEquals(2, lines.size)
        assertTrue(lines.all { m(it) <= 200f })
        assertTrue(lines.last().endsWith("…"))
        assertEquals(listOf("Sei arrivato"), NavMapText.wrap("Sei arrivato", 200f, 2, m))
    }
}
