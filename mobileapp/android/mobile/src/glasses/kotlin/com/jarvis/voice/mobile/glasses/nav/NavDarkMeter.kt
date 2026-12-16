package com.jarvis.voice.mobile.glasses.nav

/**
 * Misura dei tratti con la lente nera (prova su strada del 16/12), per decidere sul campo se tenere
 * la sessione aperta conviene: quanto dura il nero con la sessione aperta, batteria degli occhiali e
 * collegamento a inizio e fine, se la sessione è finita durante il nero e quanto ci mette la mappa a
 * tornare. I metodi danno la riga da scrivere nel log, null = niente da dire. Nessun dato personale.
 *
 * Logica pura (test JVM), un thread solo (il pilota della lente).
 */
class NavDarkMeter {

    private class Stretch(val n: Int, val startedAt: Long, val battery: Int?, val link: String?) {
        /** Sessione aperta da (null = finita), e tempo aperto già chiuso. */
        var openSince: Long? = startedAt
        var openMs = 0L
        var lost = false
        var mapWantedAt: Long? = null
        fun open(now: Long): Long = openMs + (openSince?.let { now - it } ?: 0L)
    }

    private var cur: Stretch? = null
    private var count = 0
    private var doneOpenMs = 0L
    private var lostCount = 0

    /** Un tratto nero è in corso. */
    val running: Boolean get() = cur != null

    /** Card nera sulla lente. */
    fun onDark(nowMs: Long, battery: Int?, link: String?): String? {
        cur?.let { c ->
            if (c.openSince == null) c.openSince = nowMs
            return null
        }
        val c = Stretch(++count, nowMs, battery, link)
        cur = c
        return "lente nera inizio: tratto=${c.n} batt=${battery ?: "-"} link=${link ?: "-"}"
    }

    /** Sessione non più aperta (chiusa, caduta, lente persa). */
    fun onSessionDown(nowMs: Long): String? {
        val c = cur ?: return null
        val since = c.openSince ?: return null
        c.openMs += nowMs - since
        c.openSince = null
        c.lost = true
        lostCount++
        return "lente nera: tratto=${c.n} sessione finita dopo ${c.openMs / 1000} s, non la riapro per il nero"
    }

    /** L'arbitro vuole la mappa: da qui si misura il ritorno. */
    fun onMapWanted(nowMs: Long) {
        cur?.let { if (it.mapWantedAt == null) it.mapWantedAt = nowMs }
    }

    /** L'arbitro vuole di nuovo il nero o altro: la mappa non è più attesa. */
    fun onMapNotWanted() {
        cur?.mapWantedAt = null
    }

    /** Il tratto finisce: mappa ([map]) o altro sulla lente, oppure lente chiusa; [why] per il log. */
    fun onEnd(nowMs: Long, why: String, battery: Int?, link: String?, map: Boolean = false): String? {
        val c = cur ?: return null
        cur = null
        val open = c.open(nowMs)
        doneOpenMs += open
        return "lente nera fine: tratto=${c.n} esito=$why nero_s=${(nowMs - c.startedAt) / 1000} aperta_s=${open / 1000} " +
            "sessione=${if (c.lost) "finita" else "tenuta"} batt=${c.battery ?: "-"}->${battery ?: "-"} " +
            "link=${c.link ?: "-"}->${link ?: "-"}" +
            (if (map) c.mapWantedAt?.let { " mappa_ms=${nowMs - it}" }.orEmpty() else "")
    }

    /** Secondi di nero con la sessione aperta in questa navigazione (riga `stato`). */
    fun openS(nowMs: Long): Long = (doneOpenMs + (cur?.open(nowMs) ?: 0L)) / 1000

    /** Riepilogo a fine navigazione, null se la lente non è mai stata nera. */
    fun summary(nowMs: Long): String? =
        if (count == 0) null else "lente nera in tutto: tratti=$count aperta_s=${openS(nowMs)} sessioni_finite=$lostCount"

    fun reset() {
        cur = null
        count = 0
        doneOpenMs = 0L
        lostCount = 0
    }
}
