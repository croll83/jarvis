package com.jarvis.voice.mobile.glasses.remote

import com.jarvis.voice.glasses.GlassesLinkState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteCommandTest {

    private var now = 1_000_000L
    private val gate = RemoteCommandGate(clock = { now }, capacity = 4)

    private fun cmd(id: String?, cmd: String = "ask", exp: Long? = now + 10_000): JSONObject =
        JSONObject().put("t", "cmd").apply {
            if (id != null) put("id", id)
            put("cmd", cmd)
            if (exp != null) put("exp", exp)
        }

    @Test fun `comando valido accettato`() {
        assertEquals(RemoteCommandGate.Verdict.Accept("a1", RemoteCmd.ASK, now + 10_000), gate.check(cmd("a1")))
        assertEquals(RemoteCommandGate.Verdict.Accept("a2", RemoteCmd.LIVE, now + 10_000), gate.check(cmd("a2", "live")))
        assertEquals(RemoteCommandGate.Verdict.Accept("a3", RemoteCmd.STOP, now + 10_000), gate.check(cmd("a3", "stop")))
    }

    @Test fun `annullato o scaduto non piu valido all'esecuzione`() {
        val exp = now + 4_000
        assertTrue(gate.stillValid("v1", exp))
        gate.cancel("v1")
        assertFalse(gate.stillValid("v1", exp))
        assertTrue(gate.stillValid("v2", exp))
        now = exp
        assertFalse(gate.stillValid("v2", exp))
    }

    @Test fun `codice di abbinamento scritto`() {
        assertTrue(PairCode.matches("012345", "012345"))
        assertTrue(PairCode.matches("012 345", "012345"))
        assertFalse(PairCode.matches("012346", "012345"))
        assertFalse(PairCode.matches("01234", "012345"))
        assertFalse(PairCode.matches("", "012345"))
        assertEquals("012345", PairCode.normalize("0a1 2-3456789"))
    }

    @Test fun `scaduto rifiutato`() {
        assertEquals(RemoteCommandGate.Verdict.Reject("e1", RemoteReason.EXPIRED), gate.check(cmd("e1", exp = now)))
        assertEquals(RemoteCommandGate.Verdict.Reject("e2", RemoteReason.EXPIRED), gate.check(cmd("e2", exp = now - 1)))
        assertEquals(RemoteCommandGate.Verdict.Reject("e3", RemoteReason.EXPIRED), gate.check(cmd("e3", exp = null)))
    }

    @Test fun `scadenza troppo nel futuro rifiutata`() {
        val far = now + RemoteCommandGate.MAX_FUTURE_MS + 1
        assertEquals(RemoteCommandGate.Verdict.Reject("f1", RemoteReason.EXPIRED), gate.check(cmd("f1", exp = far)))
    }

    @Test fun `id ripetuto scartato senza risposta`() {
        gate.check(cmd("d1"))
        assertEquals(RemoteCommandGate.Verdict.Drop, gate.check(cmd("d1")))
        // Anche se la prima volta era stato rifiutato
        gate.check(cmd("d2", exp = 0))
        assertEquals(RemoteCommandGate.Verdict.Drop, gate.check(cmd("d2")))
    }

    @Test fun `id dimenticati oltre la capacita`() {
        for (i in 1..5) gate.check(cmd("c$i"))
        // c1 è uscito dagli ultimi 4
        assertEquals(RemoteCommandGate.Verdict.Accept("c1", RemoteCmd.ASK, now + 10_000), gate.check(cmd("c1")))
        assertEquals(RemoteCommandGate.Verdict.Drop, gate.check(cmd("c5")))
    }

    @Test fun `senza id o id troppo lungo scartato`() {
        assertEquals(RemoteCommandGate.Verdict.Drop, gate.check(cmd(null)))
        assertEquals(RemoteCommandGate.Verdict.Drop, gate.check(cmd("")))
        assertEquals(RemoteCommandGate.Verdict.Drop, gate.check(cmd("x".repeat(65))))
    }

    @Test fun `comando sconosciuto rifiutato`() {
        assertEquals(RemoteCommandGate.Verdict.Reject("u1", RemoteReason.UNKNOWN_CMD), gate.check(cmd("u1", "status")))
        assertEquals(RemoteCommandGate.Verdict.Reject("u2", RemoteReason.UNKNOWN_CMD), gate.check(cmd("u2", "ASK")))
        assertEquals(RemoteCommandGate.Verdict.Reject("u3", RemoteReason.UNKNOWN_CMD), gate.check(cmd("u3", "turn on lights")))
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
        assertEquals("state", s.getString("t"))
        assertEquals("not_armed", s.getString("mic"))
        assertEquals("glasses", s.getString("audio"))
        assertEquals("live", s.getString("mode"))
        assertEquals(true, s.getBoolean("remote_on"))
        assertEquals("turn", RemoteState.modeOf(false, true))
        assertEquals("idle", RemoteState.modeOf(false, false))
    }

    @Test fun `richiesta di abbinamento`() {
        val ok = JSONObject("""{"t":"pair_request","pair_id":"p1","code":"012345","ua":"Chrome","ip":"1.2.3.4","exp":5}""")
        assertEquals(PairRequest("p1", "012345", "Chrome", "1.2.3.4", 5), PairRequest.parse(ok))
        assertNull(PairRequest.parse(JSONObject("""{"pair_id":"p1","code":"12345"}""")))
        assertNull(PairRequest.parse(JSONObject("""{"pair_id":"p1","code":"12345a"}""")))
        assertNull(PairRequest.parse(JSONObject("""{"code":"123456"}""")))
    }

    @Test fun `lista degli occhiali abbinati`() {
        val m = JSONObject("""{"t":"devices","list":[{"device_id":"d1","name":"RB","created":1,"last_used":2},{"name":"senza id"}]}""")
        assertEquals(listOf(PairedDevice("d1", "RB", 1, 2)), PairedDevice.parseList(m))
        assertEquals(emptyList<PairedDevice>(), PairedDevice.parseList(JSONObject("""{"t":"devices"}""")))
    }
}
