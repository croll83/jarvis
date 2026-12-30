package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conferma a tocco sulla lente: rinnovo, primi 800 ms, scadenza, eco. */
class ConfirmTapTest {

    private var now = 10_000L
    private val t = ConfirmTap { now }

    private fun shown(id: String = "c1", text: String = "Apro la porta?") =
        t.request(id, text, 20_000).also { t.shown(it) }

    @Test fun rinnovo_tieneFuocoEBlocco() {
        val r = shown()
        r.focus = ConfirmFocus.CANCEL
        now += 500
        assertEquals(r, t.request("c1", "Apro la porta?", 20_000))
        assertFalse("la card non ricompare", t.shown(r))
        assertEquals(30_500L, r.until)
        assertEquals(ConfirmFocus.CANCEL, r.focus)
        assertFalse(t.accepts(now))
        now += 300
        assertTrue(t.accepts(now))
    }

    @Test fun domandaNuova_riparteDaCapo() {
        shown().focus = ConfirmFocus.CANCEL
        now += 5_000
        val r = t.request("c2", "Apro il garage?", 20_000)
        assertEquals(ConfirmFocus.CONFIRM, r.focus)
        assertFalse("non ancora sulla lente", t.accepts(now))
        assertTrue(t.shown(r))
        assertFalse(t.accepts(now + ConfirmFocus.ARM_MS - 1))
        assertTrue(t.accepts(now + ConfirmFocus.ARM_MS))
    }

    /** Il touchpad riconosce il singolo 750 ms dopo: conta quando è arrivato, non quando è riconosciuto. */
    @Test fun toccoDelTouchpad_valeLOraDArrivo() {
        val taps = SelectClassifier().apply { wide = true }
        shown()
        val at = now + 60
        val pending = taps.onSelect(SelectClassifier.TOUCHPAD, 1) as SelectClassifier.Result.Pending
        now = at + taps.pendingDelayMs
        assertTrue(taps.expire(pending.token))
        assertFalse(t.accepts(at))
        assertFalse("arrivato prima della card", t.accepts(9_900))
    }

    @Test fun cardCopertaDaAltro_ilToccoNonVale() {
        shown()
        t.onLensId = null
        assertFalse(t.accepts(now + 5_000))
    }

    @Test fun sparitaNelTurno_ilPinchPartitoVersoLaCardEUnEco() {
        shown()
        now += 5_000
        assertFalse(t.isEcho())
        t.remove(turn = true)
        assertNull(t.current)
        assertFalse("scaduta: il tocco non risponde", t.accepts(now))
        assertTrue(t.isEcho())
        now += ConfirmFocus.ECHO_MS
        assertFalse(t.isEcho())
    }

    @Test fun sparitaNellaLive_iTocchiValgonoSubito() {
        shown()
        now += 5_000
        t.remove(turn = false)
        assertNull(t.current)
        assertFalse(t.isEcho())
    }
}
