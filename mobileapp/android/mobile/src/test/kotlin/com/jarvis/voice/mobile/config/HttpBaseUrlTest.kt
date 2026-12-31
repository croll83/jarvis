package com.jarvis.voice.mobile.config

import org.junit.Assert.assertEquals
import org.junit.Test

/** Indirizzo dell'orchestrator: gli stessi casi accettati da sempre dalla connessione audio. */
class HttpBaseUrlTest {
    @Test fun schemi() {
        assertEquals("http://esempio:5000", httpBaseUrl("ws://esempio:5000"))
        assertEquals("https://esempio", httpBaseUrl("wss://esempio"))
        assertEquals("http://esempio:5000", httpBaseUrl("http://esempio:5000"))
        assertEquals("https://esempio", httpBaseUrl("https://esempio"))
        assertEquals("http://esempio:5000", httpBaseUrl("  esempio:5000 "))
    }
}
