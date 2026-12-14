package com.jarvis.voice.shared.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Abbassamento di Gemini durante le istruzioni del navigatore ([Ducker], [LiveDuck]). */
class LiveDuckTest {

    @Test
    fun guadagnoPienoSenzaCopia() {
        val d = Ducker()
        val pcm = shortArrayOf(1, 2, 3)
        assertSame(pcm, d.apply(pcm))
    }

    @Test
    fun rampaVersoIlBersaglioESenzaScatti() {
        val d = Ducker(rampSamples = 4)
        d.setTarget(0.5f)
        val out = d.apply(ShortArray(8) { 1000 })
        // 1000 * (0.75, 0.5, 0.5, ...): la rampa scende di 0,25 a campione fino al bersaglio
        assertEquals(750, out[0].toInt())
        assertEquals(500, out[1].toInt())
        assertEquals(500, out[7].toInt())
        assertEquals(0.5f, d.current, 0f)
        // Ritorno al pieno con la stessa rampa, poi di nuovo nessuna copia
        d.setTarget(1f)
        val back = d.apply(ShortArray(4) { 1000 })
        assertArrayEquals(shortArrayOf(750, 1000, 1000, 1000), back)
        val pcm = shortArrayOf(5)
        assertSame(pcm, d.apply(pcm))
    }

    @Test
    fun dodiciDecibel() {
        assertEquals(0.251f, Ducker.dbToGain(-12f), 0.001f)
        assertEquals(1f, Ducker.dbToGain(0f), 0f)
    }

    @Test
    fun saturazione() {
        val d = Ducker(rampSamples = 0)
        d.setTarget(0.5f)
        val out = d.apply(shortArrayOf(Short.MAX_VALUE, Short.MIN_VALUE))
        assertTrue(out[0] > 0 && out[1] < 0)
    }

    @Test
    fun statoCondivisoSiAzzera() {
        LiveDuck.duck(true)
        LiveDuck.micMuted = true
        assertEquals(Ducker.dbToGain(LiveDuck.DEFAULT_DUCK_DB), LiveDuck.ducker.target, 0f)
        LiveDuck.reset()
        assertEquals(1f, LiveDuck.ducker.target, 0f)
        assertEquals(false, LiveDuck.micMuted)
    }
}
