package com.jarvis.voice.mobile.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** device_id derivati dal telefono: watch +1, occhiali +2, sempre in formato MAC. */
class JarvisConfigIdsTest {

    @Test fun siblingId_incrementsLastHexDigit() {
        assertEquals("AABBCCDDEEF1", JarvisConfig.siblingId("AABBCCDDEEF0", 1))
        assertEquals("AABBCCDDEEF2", JarvisConfig.siblingId("AABBCCDDEEF0", 2))
        assertEquals("AABBCCDDEEFB", JarvisConfig.siblingId("AABBCCDDEEF9", 2))
    }

    @Test fun siblingId_wrapsModulo16() {
        assertEquals("AABBCCDDEEF0", JarvisConfig.siblingId("AABBCCDDEEFF", 1))
        assertEquals("AABBCCDDEEF1", JarvisConfig.siblingId("AABBCCDDEEFF", 2))
    }

    @Test fun phoneWatchGlasses_alwaysDistinct() {
        for (d in "0123456789ABCDEF") {
            val phone = "AABBCCDDEEF$d"
            val watch = JarvisConfig.siblingId(phone, 1)
            val glasses = JarvisConfig.siblingId(phone, 2)
            assertNotEquals(phone, watch)
            assertNotEquals(phone, glasses)
            assertNotEquals(watch, glasses)
            assertEquals(12, glasses.length)
        }
    }

    @Test fun siblingId_nonHexEnding_unchanged() {
        assertEquals("CUSTOM-XYZ", JarvisConfig.siblingId("CUSTOM-XYZ", 2))
        assertEquals("", JarvisConfig.siblingId("", 2))
    }
}
