package com.jarvis.voice.mobile.glasses.nav

/**
 * Cadenza dei fotogrammi della navigazione verso la lente (DESIGN-navigazione.md 1.4, "Cadenza").
 * Logica pura, test JVM. Il DAT non riconosce i doppioni: ogni invio ricomprime la bitmap in JPEG
 * e la manda tutta sul Bluetooth, quindi "solo se è cambiato qualcosa" è necessario.
 *
 * Si disegna circa una volta al secondo; un fotogramma nuovo va sulla lente ([shouldAdopt]) solo se
 * rispetto all'ultimo MANDATO dello stesso modo:
 *  - è cambiato [NavFrameInfo.textKey] (passo, distanza arrotondata, via, uscita, "Ricalcolo",
 *    "GPS debole", ETA al minuto);
 *  - la mappa si è spostata di più di [SHIFT_PX] o ruotata di più di [ROTATION_DEG];
 *  - in movimento, sono passati [MOVING_REFRESH_MS];
 *  - mancano meno tile di prima ([NavFrameInfo.tilesMissing]): un fotogramma mandato con dei buchi
 *    (cache fredda dopo un cambio di livello, primo fotogramma) si rimanda appena i tile arrivano,
 *    anche da fermi (semaforo rosso dopo lo zoom).
 * Il limite di un invio al secondo è del pilota della lente (`GlassesLink.MIN_SEND_INTERVAL_MS`,
 * contato dall'inizio dell'invio precedente). Durante una foto (`capturePhoto`) il pilota non manda
 * niente: il DAT terrebbe gli aggiornamenti e li applicherebbe a raffica dopo (known issues).
 *
 * Soglie [NON VERIFICATO], da tarare in P1. Tempi in `SystemClock.elapsedRealtime()`.
 */
class NavLensFrames {

    private class Sent(val textKey: String, val atMs: Long, val tilesMissing: Int)

    private val lastSent = HashMap<NavFrameMode, Sent>()

    /** true = il fotogramma [info] merita la lente (diventa la card di navigazione corrente). */
    fun shouldAdopt(info: NavFrameInfo, nowMs: Long): Boolean {
        val last = lastSent[info.mode] ?: return true
        if (info.textKey != last.textKey) return true
        if (info.shiftSincePx > SHIFT_PX) return true
        if (info.rotationSinceDeg > ROTATION_DEG) return true
        if (info.tilesMissing < last.tilesMissing) return true
        return info.moving && nowMs - last.atMs >= MOVING_REFRESH_MS
    }

    /** Il fotogramma [info] è arrivato sulla lente (sendContent riuscito). */
    fun onSent(info: NavFrameInfo, nowMs: Long) {
        lastSent[info.mode] = Sent(info.textKey, nowMs, info.tilesMissing)
    }

    /** Dimentica tutto (nuova navigazione, lente riaperta). */
    fun reset() {
        lastSent.clear()
    }

    /**
     * Tempi di `sendContent` dei fotogrammi (M1): ultimi [capacity] valori per p50 e p95. Il peso
     * del JPEG si misura a parte, ogni [MEASURE_EVERY] fotogrammi, su una copia.
     */
    class SendStats(private val capacity: Int = 50) {
        private val values = ArrayDeque<Long>()

        /** Fotogrammi mandati da [reset]. */
        var count: Long = 0
            private set

        fun add(ms: Long) {
            count++
            values.addLast(ms)
            while (values.size > capacity) values.removeFirst()
        }

        /** Percentile [p] (0-100) degli ultimi valori, nearest-rank; null senza valori. */
        fun percentile(p: Int): Long? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val rank = Math.ceil(p.coerceIn(0, 100) / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }

        /** Il fotogramma appena aggiunto è da misurare (peso del JPEG, riga nel log). */
        fun measureNow(): Boolean = count > 0 && count % MEASURE_EVERY == 0L

        fun reset() {
            values.clear()
            count = 0
        }
    }

    companion object {
        const val SHIFT_PX = 12f
        const val ROTATION_DEG = 4f
        const val MOVING_REFRESH_MS = 3_000L
        /** Ogni tanti fotogrammi mandati: peso del JPEG (copia, qualità 85) e tempi nel log. */
        const val MEASURE_EVERY = 10L

        /**
         * Riga breve della navigazione per la conferma fuori dalla finestra di manovra ("Tra 300 m a
         * destra"). Vuota se non c'è un passo. Mai coordinate: solo distanza arrotondata e manovra.
         */
        fun navLine(state: NavState): String {
            val g = state as? NavState.Guiding ?: return when (state) {
                is NavState.Routing -> "Calcolo il percorso"
                else -> ""
            }
            if (g.rerouting) return "Ricalcolo il percorso"
            val step = g.step ?: return ""
            val what = maneuverText(step)
            val d = g.distanceToStepM ?: return what.replaceFirstChar { it.uppercase() }
            return "Tra ${distanceText(d)} $what".trim()
        }

        /**
         * Distanza arrotondata come sulla banda (DESIGN 1.3): passi di 10 m sotto i 100 m, di 50 m
         * sotto i 300 m, di 100 m sotto 1 km, poi 0,1 km.
         */
        fun distanceText(m: Int): String {
            val d = m.coerceAtLeast(0)
            return when {
                d < 100 -> "${roundTo(d, 10)} m"
                d < 300 -> "${roundTo(d, 50)} m"
                d < 1_000 -> roundTo(d, 100).let { if (it >= 1_000) "1 km" else "$it m" }
                else -> {
                    val tenths = Math.round(d / 100.0).toInt()
                    if (tenths % 10 == 0) "${tenths / 10} km" else "${tenths / 10},${tenths % 10} km"
                }
            }
        }

        private fun roundTo(v: Int, step: Int): Int = Math.round(v.toDouble() / step).toInt() * step

        /** Manovra in parole, minuscole ("a destra", "alla rotonda, 2a uscita"). */
        fun maneuverText(step: NavStep): String {
            val n = step.maneuver.name
            val side = when {
                n.contains("LEFT") -> "sinistra"
                n.contains("RIGHT") -> "destra"
                else -> ""
            }
            return when {
                n.startsWith("DESTINATION") -> if (side.isEmpty()) "arrivo" else "arrivo a $side"
                n.startsWith("ROUNDABOUT") -> step.roundaboutExit?.let { "alla rotonda, ${it}a uscita" } ?: "alla rotonda"
                n.contains("U_TURN") -> "inversione a U"
                n.startsWith("OFF_RAMP") -> if (side.isEmpty()) "esci" else "esci a $side"
                n.startsWith("ON_RAMP") -> if (side.isEmpty()) "entra" else "entra a $side"
                n.startsWith("MERGE") -> if (side.isEmpty()) "immettiti" else "immettiti a $side"
                n.startsWith("FORK") -> "tieni la $side"
                n.startsWith("FERRY") -> "traghetto"
                n == "DEPART" -> "parti"
                n.contains("KEEP") -> "tieni la $side"
                n.contains("SHARP") -> "stretta a $side"
                n.contains("SLIGHT") -> "leggermente a $side"
                side.isNotEmpty() -> "a $side"
                n == "STRAIGHT" || n == "NAME_CHANGE" -> "dritto"
                else -> ""
            }
        }
    }
}
