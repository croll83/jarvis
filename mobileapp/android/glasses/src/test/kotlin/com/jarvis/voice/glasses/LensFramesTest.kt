package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stato del controller in card per la lente: risposta finale, errori a riposo, chiave di novità. */
class LensFramesTest {

    private var now = 100_000L
    private val frames = LensFrames(clock = { now }, errorWindowMs = { 8_000L })

    /** Storico finto: l'identità dell'ultimo elemento dice se è arrivata una risposta nuova. */
    private class Turn(val jarvis: String?)

    private fun idle(last: Turn? = null) =
        frames.next(HeadState.IDLE, false, null, false, null, last, last?.jarvis)
    private fun state(st: HeadState, last: Turn? = null, err: String? = null) =
        frames.next(st, false, null, false, err, last, last?.jarvis)
    private fun live(st: HeadState, line: String?, fromUser: Boolean = false, last: Turn? = null) =
        frames.next(st, true, line, fromUser, null, last, last?.jarvis)

    @Test fun startup_nothingToShow() {
        val f = idle(Turn("vecchia risposta"))
        assertNull(f.card)
        assertFalse(f.busy)
    }

    @Test fun turn_answerArrivedDuringTurnIsShown() {
        val old = Turn("vecchia")
        idle(old)
        assertTrue(state(HeadState.LISTENING, old).busy)
        state(HeadState.THINKING, old)
        val fresh = Turn("Sono le 15.")
        val f = idle(fresh)
        assertFalse(f.busy)
        assertEquals("Sono le 15.", f.card?.body)
    }

    @Test fun turn_withoutNewAnswer_nothing() {
        val old = Turn("vecchia")
        state(HeadState.LISTENING, old)
        assertNull(idle(old).card)
    }

    /** Comando veloce in attesa: il tocco annulla, e il tasto lo dice. */
    @Test fun quickCommand_theButtonSaysCancelWhileListening() {
        fun action(st: HeadState, live: Boolean, cancels: Boolean) =
            frames.next(st, live, null, false, null, null, null, cancels = cancels).card?.actionLabel
        assertEquals("Annulla", action(HeadState.LISTENING, live = false, cancels = true))
        assertEquals("Ho finito", action(HeadState.LISTENING, live = false, cancels = false))
        assertEquals("Muto", action(HeadState.LISTENING, live = true, cancels = true))
    }

    @Test fun live_lastLineAfterEnd_andUserPrefix() {
        live(HeadState.LISTENING, null)
        live(HeadState.LISTENING, "Spegni la luce", fromUser = true)
        val f = frames.next(HeadState.IDLE, false, "Spegni la luce", true, null, null, null)
        assertEquals("Tu: Spegni la luce", f.card?.body)
    }

    @Test fun live_keyIsTheLineNotTheState() {
        val a = live(HeadState.LISTENING, "Ciao")
        val b = live(HeadState.SPEAKING, "Ciao")
        assertNotEquals(a.card, b.card)
        assertEquals(a.key, b.key)
        val c = live(HeadState.SPEAKING, "Altro")
        assertNotEquals(b.key, c.key)
    }

    @Test fun turn_keyIsTheCard() {
        val f = state(HeadState.LISTENING)
        assertEquals(f.card, f.key)
    }

    @Test fun errorClosingTurn_isShown() {
        state(HeadState.CONNECTING)
        now += 500
        val f = state(HeadState.ERROR, err = "Orchestratore irraggiungibile")
        assertFalse(f.busy)
        assertEquals(LensIcon.ERROR, f.card?.icon)
    }

    @Test fun errorAtRest_withoutUserInput_isNotShown() {
        state(HeadState.LISTENING)
        idle()
        now += 5 * 60_000   // WebSocket aperta 10 minuti dopo il turno: cade a riposo
        assertNull(state(HeadState.ERROR, err = "Orchestratore irraggiungibile").card)
        // mai visto un turno: nemmeno
        val fresh = LensFrames(clock = { now }, errorWindowMs = { 8_000L })
        assertNull(fresh.next(HeadState.ERROR, false, null, false, "x", null, null).card)
    }

    @Test fun errorRightAfterUserInput_isShown() {
        // Configurazione mancante: ERROR direttamente da IDLE, ma subito dopo un tap
        frames.userInput()
        now += 100
        assertEquals(LensIcon.ERROR, state(HeadState.ERROR, err = "Configura l'indirizzo").card?.icon)
        now += 8_000
        assertNull(state(HeadState.ERROR, err = "altro").card)
    }
}
