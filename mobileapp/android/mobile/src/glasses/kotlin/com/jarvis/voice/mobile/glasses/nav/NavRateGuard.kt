package com.jarvis.voice.mobile.glasses.nav

/**
 * Limite di frequenza (0.7.4, DESIGN-navigazione.md sezione 11): al più [maxPerWindow] eventi in
 * [windowMs] (finestra scorrevole). Rete di sicurezza contro i cicli stretti: nel P2 del 15/12 il
 * pilota della lente girava a circa 6000 giri al secondo (una sveglia "fra 0 ms" rimessa a ogni
 * giro) e all'arrivo ogni giro ridisegnava: 50.000 fotogrammi in 8 s. Con la guardia un ciclo
 * stretto costa al più [maxPerWindow] disegni al secondo, qualunque sia la sveglia che lo causa.
 *
 * Logica pura (test JVM), un thread solo (il pilota della lente).
 */
class NavRateGuard(private val maxPerWindow: Int, private val windowMs: Long = 1_000L) {

    private val times = ArrayDeque<Long>()

    /** Eventi lasciati passare da sempre (o dall'ultimo [reset]). */
    var allowed = 0L
        private set

    /** Eventi fermati da sempre (o dall'ultimo [reset]). */
    var denied = 0L
        private set

    /** Fermati dall'ultima volta che si è chiesto ([takeDeniedSinceLast]), per il log. */
    private var deniedSinceLast = 0L

    init {
        require(maxPerWindow > 0) { "maxPerWindow" }
        require(windowMs > 0) { "windowMs" }
    }

    /** true = l'evento a [nowMs] può passare (e viene contato); false = troppi nell'ultima finestra. */
    fun tryAcquire(nowMs: Long): Boolean {
        drop(nowMs)
        if (times.size >= maxPerWindow) {
            denied++
            deniedSinceLast++
            return false
        }
        times.addLast(nowMs)
        allowed++
        return true
    }

    /** Primo istante in cui un evento potrà passare ([nowMs] se già adesso). */
    fun nextAllowedAt(nowMs: Long): Long {
        drop(nowMs)
        return if (times.size < maxPerWindow) nowMs else times.first() + windowMs
    }

    /** Eventi fermati dall'ultima chiamata (0 = nessuno), poi il conto riparte. */
    fun takeDeniedSinceLast(): Long = deniedSinceLast.also { deniedSinceLast = 0L }

    fun reset() {
        times.clear()
        allowed = 0L
        denied = 0L
        deniedSinceLast = 0L
    }

    private fun drop(nowMs: Long) {
        while (times.isNotEmpty() && nowMs - times.first() >= windowMs) times.removeFirst()
    }
}
