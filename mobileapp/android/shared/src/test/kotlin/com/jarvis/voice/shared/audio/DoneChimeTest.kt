package com.jarvis.voice.shared.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DoneChimeTest {
    @Test fun dueNoteBrevi_poiSilenzio_senzaScatti() {
        val pcm = DoneChime.pcm
        assertEquals(700 * 16, pcm.size)
        val sound = pcm.take(220 * 16)
        assertTrue(sound.maxOf { abs(it.toInt()) } in 6_000..8_192)
        assertEquals(0, sound.first().toInt())
        assertEquals(0, sound.last().toInt())
        assertTrue(pcm.drop(220 * 16).all { it.toInt() == 0 })
    }
}
