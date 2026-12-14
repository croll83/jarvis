package com.jarvis.voice.mobile.glasses.nav

import java.util.Calendar
import java.util.TimeZone

/**
 * Testi della lente (DESIGN-navigazione.md, 1.3), logica pura con test JVM: distanze arrotondate
 * come le scrive la banda, ETA, tempo rimanente. Sono anche la base di [NavFrameInfo.textKey]:
 * cambia il testo, si manda subito.
 */
object NavMapText {

    /**
     * Distanza arrotondata come si scrive: passi di 10 m sotto i 100 m, di 50 m sotto i 300, di 100
     * m sotto il km, poi di 100 m (scritti 0,1 km) fino a 10 km, poi al km.
     */
    fun roundDistanceM(meters: Int): Int {
        val m = meters.coerceAtLeast(0)
        return when {
            m < 100 -> roundTo(m, 10)
            m < 300 -> roundTo(m, 50)
            m < 10_000 -> roundTo(m, 100)
            else -> roundTo(m, 1_000)
        }
    }

    /** "80 m", "250 m", "1,2 km", "12 km". Sotto i 10 m arrotonda a "10 m" (mai "0 m"). */
    fun formatDistance(meters: Int): String {
        val r = roundDistanceM(meters).coerceAtLeast(10)
        return when {
            r < 1_000 -> "$r m"
            r < 10_000 -> "${r / 1_000},${(r % 1_000) / 100} km"
            else -> "${r / 1_000} km"
        }
    }

    /** Ora d'arrivo "14:32" nel fuso [zone]. */
    fun formatClock(epochMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val c = Calendar.getInstance(zone)
        c.timeInMillis = epochMs
        return "%02d:%02d".format(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    }

    /** "1 min", "18 min", "1 h 05". */
    fun formatDuration(seconds: Int): String {
        val min = ((seconds.coerceAtLeast(0) + 30) / 60).coerceAtLeast(1)
        return if (min < 60) "$min min" else "${min / 60} h %02d".format(min % 60)
    }

    /**
     * Riga dell'arrivo nella banda in basso: "arrivo 14:32 · 12 km", o il tempo se manca l'ETA.
     * Vuota se non c'è niente.
     */
    fun arrivalLine(
        etaEpochMs: Long?, remainingTimeS: Int?, remainingDistanceM: Int?,
        zone: TimeZone = TimeZone.getDefault(),
    ): String {
        val parts = ArrayList<String>(2)
        when {
            etaEpochMs != null -> parts += "arrivo ${formatClock(etaEpochMs, zone)}"
            remainingTimeS != null -> parts += formatDuration(remainingTimeS)
        }
        if (remainingDistanceM != null) parts += formatDistance(remainingDistanceM)
        return parts.joinToString(" · ")
    }

    /** Taglia [text] con "…" finché [measure] non sta in [maxWidth]. */
    fun ellipsize(text: String, maxWidth: Float, measure: (String) -> Float): String {
        if (text.isEmpty() || measure(text) <= maxWidth) return text
        var end = text.length
        while (end > 0) {
            val t = text.substring(0, end).trimEnd() + "…"
            if (measure(t) <= maxWidth) return t
            end--
        }
        return ""
    }

    /** Spezza [text] in al più [maxLines] righe larghe al più [maxWidth]; l'ultima con "…" se avanza. */
    fun wrap(text: String, maxWidth: Float, maxLines: Int, measure: (String) -> Float): List<String> {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val lines = ArrayList<String>()
        var line = ""
        for ((idx, w) in words.withIndex()) {
            val candidate = if (line.isEmpty()) w else "$line $w"
            if (line.isEmpty() || measure(candidate) <= maxWidth) {
                line = candidate
                continue
            }
            if (lines.size == maxLines - 1) {
                // Ultima riga: tutto il resto, tagliato
                lines += ellipsize((listOf(line) + words.drop(idx)).joinToString(" "), maxWidth, measure)
                return lines
            }
            lines += ellipsize(line, maxWidth, measure)
            line = w
        }
        if (line.isNotEmpty()) lines += ellipsize(line, maxWidth, measure)
        return lines
    }

    private fun roundTo(v: Int, step: Int): Int = ((v + step / 2) / step) * step
}
