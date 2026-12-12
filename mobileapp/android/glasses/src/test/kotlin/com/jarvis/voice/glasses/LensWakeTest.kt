package com.jarvis.voice.glasses

import org.junit.Assert.assertEquals
import org.junit.Test

class LensWakeTest {

    @Test fun default_isNone() {
        assertEquals(LensWake.None, LensWake.DEFAULT)
        assertEquals(LensWake.None, LensWake.parse(null))
    }

    @Test fun roundTrip() {
        for (w in LensWake.CHOICES) assertEquals(w, LensWake.parse(w.encode()))
        assertEquals("keepalive:15", LensWake.KeepAlive(15).encode())
        assertEquals(LensWake.KeepAlive(15), LensWake.parse(" KeepAlive:15 "))
    }

    @Test fun invalid_fallsBackToDefault() {
        assertEquals(LensWake.DEFAULT, LensWake.parse("keepalive:2"))     // sotto il minimo
        assertEquals(LensWake.DEFAULT, LensWake.parse("keepalive:600"))   // sopra il massimo
        assertEquals(LensWake.DEFAULT, LensWake.parse("keepalive:x"))
        assertEquals(LensWake.DEFAULT, LensWake.parse("sempre"))
    }
}
