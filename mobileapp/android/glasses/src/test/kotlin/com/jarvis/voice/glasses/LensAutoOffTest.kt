package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spegnimento automatico della lente (fase 0, T2/T2b: da sola non si spegne mai), con orologio finto. */
class LensAutoOffTest {

    private var now = 10_000L
    private var config = LensAutoOff.Config()
    private val off = LensAutoOff(config = { config }, clock = { now })

    private val listening = LensStatus.card(HeadState.LISTENING, live = false)
    private val thinking = LensStatus.card(HeadState.THINKING, live = false)
    private val answer = LensStatus.content(HeadState.IDLE, live = false, answer = "Sono le 15.")!!

    private fun live(line: String?) = LensStatus.card(HeadState.LISTENING, live = true, line = line)

    @Test fun defaults() {
        assertEquals(8_000L, LensAutoOff.Config().afterTurnMs)
        assertEquals(15_000L, LensAutoOff.Config().quietMs)
    }

    @Test fun nothingShown_lensOff() {
        assertNull(off.current())
        assertNull(off.offAt())
        // A riposo senza risposta (app appena avviata): niente da mostrare
        assertFalse(off.update(null, busy = false))
        assertNull(off.current())
    }

    @Test fun turn_finalAnswerStaysForAfterTurnMs() {
        assertTrue(off.update(listening, busy = true))
        now += 3_000
        assertTrue(off.update(thinking, busy = true))
        now += 2_000
        assertTrue(off.update(answer, busy = false))   // il turno torna a riposo
        assertEquals(now + 8_000, off.offAt())
        now += 7_999
        assertEquals(answer, off.current())
        now += 1
        assertNull(off.current())
    }

    @Test fun nextWakeAt_onlyInTheFuture_staleOffAtNeverWakes() {
        // P2 del 15/12 (0.7.4): dopo la prima live la risposta finale scade ma offAt() resta
        // nell'istante passato finché non arriva una novità; il pilota della lente rimetteva a ogni
        // giro una sveglia "fra 0 ms" e girava migliaia di volte al secondo con la navigazione
        assertNull(off.nextWakeAt(now))
        off.update(listening, busy = true)
        now += 2_000
        off.update(answer, busy = false)
        val at = now + 8_000
        assertEquals(at, off.nextWakeAt(now))
        now = at - 1
        assertEquals(at, off.nextWakeAt(now))
        now = at
        assertNull(off.current())
        assertEquals(at, off.offAt())          // offAt resta nel passato...
        assertNull(off.nextWakeAt(now))        // ...ma nessuna sveglia
        // Un pilota che a ogni giro rimette la sveglia: con offAt() la sveglia "fra 0 ms" ripartiva
        // a ogni giro, con nextWakeAt nessuna
        var immediate = 0
        repeat(10_000) {
            now += 1
            off.offAt()?.let { if (it - now <= 0) immediate++ }
        }
        assertEquals(10_000, immediate)
        assertNull(off.nextWakeAt(now))
        // La novità dopo rimette la sveglia nel futuro
        off.update(listening, busy = true)
        assertEquals(now + 15_000, off.nextWakeAt(now))
    }

    @Test fun turn_endsWithoutAnswer_offAtOnce() {
        off.update(listening, busy = true)
        now += 1_000
        assertFalse(off.update(null, busy = false))
        assertNull(off.current())
        assertNull(off.offAt())
    }

    @Test fun errorAtRest_thenNothing_errorStaysItsTime() {
        val error = LensStatus.card(HeadState.ERROR, live = false, error = "Orchestratore irraggiungibile")
        off.update(listening, busy = true)
        now += 1_000
        assertTrue(off.update(error, busy = false))
        now += 3_000
        // ERROR torna IDLE senza risposta: l'errore resta fino agli 8 s
        assertFalse(off.update(null, busy = false))
        assertEquals(error, off.current())
        now += 5_000
        assertNull(off.current())
    }

    @Test fun live_onWhileNewContent_offAfterQuietMs() {
        off.update(live(null), busy = true)
        now += 10_000
        assertTrue(off.update(live("Accendo la luce."), busy = true))
        now += 14_999
        assertEquals(live("Accendo la luce."), off.current())
        now += 1
        assertNull(off.current())   // 15 s senza novità: si spegne anche se la live continua
        // la stessa card (nessuna novità) non la riaccende
        assertFalse(off.update(live("Accendo la luce."), busy = true))
        assertNull(off.current())
        // una frase nuova sì
        now += 30_000
        assertTrue(off.update(live("Fatto."), busy = true))
        assertEquals(live("Fatto."), off.current())
        assertEquals(now + 15_000, off.offAt())
    }

    @Test fun sameKey_updatesCardWithoutRestartingTime() {
        // Live: la chiave è la frase, il cambio di stato (VAD che oscilla) non è una novità
        val listeningLive = LensStatus.card(HeadState.LISTENING, live = true, line = "Ciao")
        val speakingLive = LensStatus.card(HeadState.SPEAKING, live = true, line = "Ciao")
        val key = Triple("live", "Ciao", false)
        assertTrue(off.update(listeningLive, busy = true, key = key))
        now += 10_000
        assertFalse(off.update(speakingLive, busy = true, key = key))
        assertEquals(speakingLive, off.current())   // card aggiornata sulla lente accesa
        now += 5_000
        assertFalse(off.update(listeningLive, busy = true, key = key))
        assertNull(off.current())                   // 15 s dalla frase: spenta
        assertTrue(off.update(listeningLive, busy = true, key = Triple("live", "Altro", false)))
        assertEquals(listeningLive, off.current())
    }

    @Test fun sameKey_busyChangeIsNews() {
        val card = LensStatus.card(HeadState.LISTENING, live = true, line = "Ciao")
        off.update(card, busy = true, key = "k")
        now += 20_000
        assertNull(off.current())
        val last = LensStatus.content(HeadState.IDLE, live = false, answer = "Ciao")!!
        assertTrue(off.update(last, busy = false, key = "k"))
        assertEquals(last, off.current())
    }

    @Test fun liveEnds_lastLineStaysAfterTurnMs() {
        off.update(live("Ciao"), busy = true)
        now += 20_000
        assertNull(off.current())
        val last = LensStatus.content(HeadState.IDLE, live = false, answer = "Ciao")
        assertTrue(off.update(last, busy = false))
        now += 7_000
        assertEquals(last, off.current())
        now += 1_000
        assertNull(off.current())
    }

    @Test fun dismiss_offUntilArm() {
        off.update(listening, busy = true)
        off.dismiss()   // "Chiudi"
        assertNull(off.current())
        // lo stop porta il controller a riposo con una risposta: non riaccende
        assertFalse(off.update(answer, busy = false))
        assertFalse(off.update(thinking, busy = true))
        assertNull(off.current())
        off.arm()       // nuovo ingresso
        assertTrue(off.update(listening, busy = true))
        assertEquals(listening, off.current())
    }

    @Test fun configIsReadLive() {
        off.update(answer, busy = false)
        config = LensAutoOff.Config(afterTurnMs = 20_000)
        now += 10_000
        assertEquals(answer, off.current())
        config = LensAutoOff.Config(afterTurnMs = 5_000)
        assertNull(off.current())
    }

    @Test fun configFromSeconds_validated() {
        assertEquals(LensAutoOff.Config(12_000, 30_000), LensAutoOff.Config.ofSeconds(12, 30))
        assertEquals(LensAutoOff.Config(), LensAutoOff.Config.ofSeconds(0, 0))
        assertEquals(LensAutoOff.Config(), LensAutoOff.Config.ofSeconds(600, 9_999))
        for (s in LensAutoOff.AFTER_TURN_CHOICES_S) assertTrue(s in LensAutoOff.AFTER_TURN_RANGE_S)
        for (s in LensAutoOff.QUIET_CHOICES_S) assertTrue(s in LensAutoOff.QUIET_RANGE_S)
        assertTrue(8 in LensAutoOff.AFTER_TURN_CHOICES_S)
        assertTrue(15 in LensAutoOff.QUIET_CHOICES_S)
    }

    @Test fun hide_offNow_nextNoveltyRelights() {
        assertTrue(off.update(live("ciao"), busy = true, key = "ciao"))
        off.hide()
        assertNull(off.current())
        // Stessa frase (la card si aggiorna per lo stato): resta spenta
        assertFalse(off.update(LensStatus.card(HeadState.SPEAKING, true, "ciao"), busy = true, key = "ciao"))
        assertNull(off.current())
        // Frase nuova: si riaccende
        assertTrue(off.update(live("altro"), busy = true, key = "altro"))
        assertEquals(live("altro"), off.current())
    }

    @Test fun hide_thenArm_sameKeyCountsAgain() {
        assertTrue(off.update(answer, busy = false))
        off.hide()
        off.arm()
        assertTrue(off.update(answer, busy = false))
    }

    @Test fun extend_restartsTheTime() {
        assertFalse(off.extend())
        assertTrue(off.update(answer, busy = false))
        now += 7_000
        assertTrue(off.extend())
        now += 7_000
        assertEquals(answer, off.current())
        now += 1_001
        assertNull(off.current())
    }
}
