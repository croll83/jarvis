package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regola del pilota "mai una sveglia nel passato" ([PilotWake], review della 0.7.4 punto 10), con
 * un pilota simulato: coda di sveglie, tick a 1 Hz della navigazione, un giro per sveglia, e a fine
 * giro la sveglia dello spegnimento scelta dalla regola. Lo stato di [LensAutoOff] è quello del P2
 * del 15/12: una live finita, la sua ultima frase scaduta, offAt nel passato.
 */
class PilotWakeTest {

    private var now = 0L
    private val off = LensAutoOff({ LensAutoOff.Config() }, { now })

    /**
     * Giri del pilota in [durationMs] con la regola [rule] (ritardo della sveglia o null), al più
     * [cap]. Come in `driveLensOnce` la sveglia dello spegnimento è una sola: ogni giro cancella
     * quella di prima e ne mette al più una nuova.
     */
    private fun pilotLoops(durationMs: Long, cap: Int = 100_000, rule: (Long?, Long) -> Long?): Int {
        val end = now + durationMs
        var nextTick = now
        var offWake: Long? = null
        var loops = 0
        while (loops < cap) {
            val at = listOfNotNull(nextTick, offWake).minOrNull()!!
            if (at > end) break
            if (at == offWake) offWake = null else nextTick += 1_000
            now = maxOf(now, at)
            loops++
            offWake = rule(off.offAt(), now)?.let { now + it }
        }
        return loops
    }

    private fun expiredAnswer() {
        val answer = LensStatus.content(HeadState.IDLE, live = false, answer = "Ciao")
        off.update(answer, busy = false)
        now += LensAutoOff.DEFAULT_AFTER_TURN_MS + 1_000
        assertNull(off.current())
        assertTrue("offAt resta nel passato", off.offAt()!! < now)
    }

    @Test fun pastOffAt_noWake() {
        assertNull(PilotWake.offDelayMs(null, 1_000))
        assertNull(PilotWake.offDelayMs(1_000, 1_000))
        assertNull(PilotWake.offDelayMs(999, 1_000))
        assertEquals(500L, PilotWake.offDelayMs(1_500, 1_000))
    }

    @Test fun arrivalWindow_afterAnExpiredLive_onlyTheTicks() {
        expiredAnswer()
        // 8 s dell'arrivo: solo i 9 tick, nessun giro in più
        assertEquals(9, pilotLoops(8_000) { at, n -> PilotWake.offDelayMs(at, n) })
    }

    @Test fun oldRule_wakeAtOffAt_spinsWithoutEnd() {
        expiredAnswer()
        // La regola fino alla 0.7.3: sveglia a offAt anche nel passato ("fra 0 ms"). Il pilota
        // simulato non arriva mai al secondo tick: si ferma solo al tetto della simulazione
        val loops = pilotLoops(8_000, cap = 50_000) { at, n -> at?.let { (it - n).coerceAtLeast(0) } }
        assertEquals(50_000, loops)
    }

    @Test fun pendingAnswer_oneWakeAtTheOff() {
        val answer = LensStatus.content(HeadState.IDLE, live = false, answer = "Ciao")
        off.update(answer, busy = false)
        // Risposta visibile per 8 s: tick più una sveglia allo spegnimento, poi niente
        assertEquals(9 + 1, pilotLoops(8_000) { at, n -> PilotWake.offDelayMs(at, n) })
        assertNull(off.current())
    }
}
