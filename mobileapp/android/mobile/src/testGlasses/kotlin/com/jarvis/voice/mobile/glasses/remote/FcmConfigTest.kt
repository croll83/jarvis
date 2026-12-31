package com.jarvis.voice.mobile.glasses.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FcmConfigTest {

    @Test fun `build senza valori di Firebase`() {
        val c = FcmConfig("", "", "", "")
        assertFalse(c.complete)
        assertEquals(listOf("fcm_project_id", "fcm_application_id", "fcm_api_key", "fcm_sender_id"), c.missing())
    }

    @Test fun `un valore mancante basta a spegnere Firebase`() {
        val c = FcmConfig("jarvis-remote", "1:123:android:abc", " ", "123")
        assertFalse(c.complete)
        assertEquals(listOf("fcm_api_key"), c.missing())
    }

    @Test fun `configurato`() {
        assertTrue(FcmConfig("jarvis-remote", "1:123:android:abc", "AIzaFake", "123").complete)
    }
}
