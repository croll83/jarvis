package com.jarvis.voice.shared.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DoneChimeTest {
    @Test fun silenzioInTesta_dueNoteBrevi_poiSilenzio_senzaScatti() {
        val pcm = DoneChime.pcm
        assertEquals(880 * 16, pcm.size)
        assertTrue("il Bluetooth fermo taglierebbe l'attacco", pcm.take(180 * 16).all { it.toInt() == 0 })
        val sound = pcm.drop(180 * 16).take(220 * 16)
        assertTrue(sound.maxOf { abs(it.toInt()) } in 6_000..8_192)
        assertEquals(0, sound.first().toInt())
        assertEquals(0, sound.last().toInt())
        assertTrue(pcm.drop(400 * 16).all { it.toInt() == 0 })
    }
}
