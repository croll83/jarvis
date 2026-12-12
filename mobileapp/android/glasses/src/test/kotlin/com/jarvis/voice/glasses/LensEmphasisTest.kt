package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Aggiornamenti che si notano: lampeggio solo quando cambia soltanto il testo, e tasti della card. */
class LensEmphasisTest {

    private val a = LensStatus.card(HeadState.SPEAKING, live = true, line = "Accendo la luce.")
    private val b = LensStatus.card(HeadState.SPEAKING, live = true, line = "Fatto, luce accesa.")

    @Test fun flash_whenOnlyTheTextChanges() {
        assertTrue(LensEmphasis.needsFlash(a, b, novelty = true, userScroll = false))
    }

    @Test fun noFlash_whenTitleOrIconChange_orNothingNew() {
        // Lente appena accesa: si nota da sola
        assertFalse(LensEmphasis.needsFlash(null, b, novelty = true, userScroll = false))
        // Stato del VAD (meta) senza frase nuova: non è una novità
        assertFalse(LensEmphasis.needsFlash(a, a.copy(meta = "Ti ascolto"), novelty = false, userScroll = false))
        // Pagina chiesta da chi legge
        assertFalse(LensEmphasis.needsFlash(a, b, novelty = true, userScroll = true))
        // Titolo o icona diversi: il cambio si vede già
        val thinking = LensStatus.card(HeadState.THINKING, live = false)
        val speaking = LensStatus.card(HeadState.SPEAKING, live = false)
        assertFalse(LensEmphasis.needsFlash(thinking, speaking, novelty = true, userScroll = false))
        assertFalse(LensEmphasis.needsFlash(a, LensStatus.muted(b), novelty = true, userScroll = false))
        // Stesso testo
        assertFalse(LensEmphasis.needsFlash(a, a.copy(meta = "x"), novelty = true, userScroll = false))
    }

    @Test fun blank_keepsTheButtons() {
        val blank = LensStatus.blank(b)
        assertEquals("", blank.title)
        assertEquals("", blank.body)
        assertEquals(LensIcon.NONE, blank.icon)
        assertEquals(b.actionLabel, blank.actionLabel)
        assertEquals(b.closeLabel, blank.closeLabel)
    }

    @Test fun cards_alwaysInteractive_singleTapActionLabelled() {
        assertEquals(LensStatus.ACTION_MUTE, LensStatus.card(HeadState.LISTENING, live = true).actionLabel)
        assertEquals(LensStatus.ACTION_DONE, LensStatus.card(HeadState.LISTENING, live = false).actionLabel)
        assertEquals(LensStatus.ACTION_STOP, LensStatus.card(HeadState.SPEAKING, live = false).actionLabel)
        assertEquals("", LensStatus.content(HeadState.IDLE, live = false, answer = "Sono le 15.")!!.actionLabel)
        val muted = LensStatus.muted(b)
        assertEquals(LensStatus.ACTION_UNMUTE, muted.actionLabel)
        assertEquals(LensIcon.MUTED, muted.icon)
        assertEquals(b.body, muted.body)
        assertEquals("Jarvis non ti sente", LensStatus.muted(null).body)
        // "Chiudi" mai vuoto: senza pulsanti la lente non dà comandi
        assertEquals("Chiudi", LensStatus.closeLabelOf(b.copy(closeLabel = "")))
    }
}
