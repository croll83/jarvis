package com.jarvis.voice.mobile.glasses.remote

import com.jarvis.voice.glasses.GlassesLinkState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteCommandTest {

    @Test fun `comandi ammessi`() {
        assertEquals(RemoteCmd.ASK, RemoteCmd.of("ask"))
        assertEquals(RemoteCmd.LIVE, RemoteCmd.of("live"))
        assertEquals(RemoteCmd.STOP, RemoteCmd.of("stop"))
        assertEquals(RemoteCmd.CASA, RemoteCmd.of("casa"))
        assertNull(RemoteCmd.of("status"))
        assertNull(RemoteCmd.of("ASK"))
        assertNull(RemoteCmd.of(null))
    }

    @Test fun `ack per il servizio`() {
        val ok = RemoteAck.ok("i1", RemoteAck.RESULT_STARTED, PushMeta(PushMeta.HIGH, 420)).toJson()
        assertEquals("i1", ok.getString("id"))
        assertTrue(ok.getBoolean("ok"))
        assertEquals("started", ok.getString("result"))
        assertEquals("high", ok.getString("prio"))
        assertEquals(420L, ok.getLong("lat_ms"))
        assertFalse(ok.has("reason"))
        assertFalse(ok.has("t"))

        val ko = RemoteAck.fail("i2", RemoteReason.TAP_NEEDED, null).toJson()
        assertFalse(ko.getBoolean("ok"))
        assertEquals("tap_needed", ko.getString("reason"))
        assertFalse(ko.has("result"))
        assertFalse(ko.has("prio"))
        assertFalse(ko.has("lat_ms"))
        // latenza negativa (orologi): mai sotto zero
        assertEquals(0L, RemoteAck.fail("i3", RemoteReason.EXPIRED, PushMeta(PushMeta.NORMAL, -50)).toJson().getLong("lat_ms"))
    }

    @Test fun `codice di abbinamento scritto`() {
        assertTrue(PairCode.matches("012345", "012345"))
        assertTrue(PairCode.matches("012 345", "012345"))
        assertFalse(PairCode.matches("012346", "012345"))
        assertFalse(PairCode.matches("01234", "012345"))
        assertFalse(PairCode.matches("", "012345"))
        assertEquals("012345", PairCode.normalize("0a1 2-3456789"))
    }

    @Test fun `stato degli occhiali`() {
        val c = GlassesLinkState.CONNECTED
        val g = GlassesLinkState.CONNECTING
        val d = GlassesLinkState.DISCONNECTED
        assertEquals(RemoteState.GLASSES_CONNECTED, RemoteState.glassesOf(true, listOf(d, c)))
        assertEquals(RemoteState.GLASSES_UNKNOWN, RemoteState.glassesOf(true, listOf(g)))
        assertEquals(RemoteState.GLASSES_DISCONNECTED, RemoteState.glassesOf(true, listOf(d)))
        assertEquals(RemoteState.GLASSES_DISCONNECTED, RemoteState.glassesOf(true, emptyList()))
        assertEquals(RemoteState.GLASSES_UNKNOWN, RemoteState.glassesOf(false, emptyList()))
    }

    @Test fun `messaggio di stato`() {
        val s = RemoteState(micArmed = false, glasses = "connected", audioOnGlasses = true, mode = RemoteState.modeOf(true, true), remoteOn = true).toJson()
        assertFalse(s.has("t"))
        assertEquals("not_armed", s.getString("mic"))
        assertEquals("glasses", s.getString("audio"))
        assertEquals("live", s.getString("mode"))
        assertEquals(true, s.getBoolean("remote_on"))
        assertEquals("turn", RemoteState.modeOf(false, true))
        assertEquals("idle", RemoteState.modeOf(false, false))
    }

    @Test fun `stato finale alla chiusura del service`() {
        val s = RemoteState.closed(remoteOn = true).toJson()
        assertEquals("not_armed", s.getString("mic"))
        assertEquals("idle", s.getString("mode"))
        assertEquals(true, s.getBoolean("remote_on"))
    }

    @Test fun `richiesta di abbinamento`() {
        val ok = JSONObject("""{"pair_id":"p1","code":"012345","ua":"Chrome","ip":"1.2.3.4","exp":5}""")
        assertEquals(PairRequest("p1", "012345", "Chrome", "1.2.3.4", 5), PairRequest.parse(ok))
        assertNull(PairRequest.parse(JSONObject("""{"pair_id":"p1","code":"12345"}""")))
        assertNull(PairRequest.parse(JSONObject("""{"pair_id":"p1","code":"12345a"}""")))
        assertNull(PairRequest.parse(JSONObject("""{"code":"123456"}""")))
    }

    @Test fun `lista degli occhiali abbinati`() {
        val m = JSONObject("""{"list":[{"device_id":"d1","name":"RB","created":1,"last_used":2},{"name":"senza id"}]}""")
        assertEquals(listOf(PairedDevice("d1", "RB", 1, 2)), PairedDevice.parseList(m))
        assertEquals(emptyList<PairedDevice>(), PairedDevice.parseList(JSONObject("""{}""")))
    }
}
