package com.jarvis.voice.shared.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pulsante "Jarvis occhiali" dell'orologio: payload di PATH_GLASSES e PATH_GLASSES_ACK (7.4). */
class WatchGlassesTest {

    @Test fun command_roundTrip() {
        val id = WatchGlasses.newId()
        assertTrue(Regex("^[0-9a-f]{8}$").matches(id))
        for (cmd in listOf("live", "ask", "stop")) {
            assertEquals(WatchGlasses.Command(cmd, id), WatchGlasses.parseCommand(WatchGlasses.commandBytes(cmd, id)))
        }
        val o = org.json.JSONObject(String(WatchGlasses.commandBytes("live", "a1b2c3d4")))
        assertEquals("live", o.getString("cmd"))
        assertEquals("a1b2c3d4", o.getString("id"))
    }

    @Test fun command_invalid_isNull() {
        assertNull(WatchGlasses.parseCommand("""{"cmd":"open","id":"a1b2c3d4"}""".toByteArray()))
        assertNull(WatchGlasses.parseCommand("""{"cmd":"live","id":"A1B2C3D4"}""".toByteArray()))
        assertNull(WatchGlasses.parseCommand("""{"cmd":"live","id":"a1b2"}""".toByteArray()))
        assertNull(WatchGlasses.parseCommand("non json".toByteArray()))
    }

    @Test fun ack_roundTrip_andMessages() {
        val ok = WatchGlasses.Ack.ok("a1b2c3d4", WatchGlasses.RESULT_STARTED)
        val o = org.json.JSONObject(String(WatchGlasses.ackBytes(ok)))
        assertEquals(setOf("id", "ok", "result"), o.keys().asSequence().toSet())
        assertEquals(ok, WatchGlasses.parseAck(WatchGlasses.ackBytes(ok)))
        val ko = WatchGlasses.Ack.fail("a1b2c3d4", WatchGlasses.REASON_TAP_NEEDED)
        val back = WatchGlasses.parseAck(WatchGlasses.ackBytes(ko))!!
        assertFalse(back.ok)
        assertEquals("tap_needed", back.reason)
        assertEquals("Tocca la notifica sul telefono", WatchGlasses.message("live", back))
        assertEquals("Live avviata", WatchGlasses.message("live", ok))
        assertEquals("Telefono non raggiungibile", WatchGlasses.message("live", null))
        assertEquals("Occhiali non collegati",
            WatchGlasses.message("ask", WatchGlasses.Ack.fail("x", WatchGlasses.REASON_GLASSES_DISCONNECTED)))
        assertEquals("Occhiali fermati", WatchGlasses.message("stop", WatchGlasses.Ack.ok("x", WatchGlasses.RESULT_STOPPED)))
    }
}
