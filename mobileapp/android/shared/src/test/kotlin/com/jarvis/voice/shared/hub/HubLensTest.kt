package com.jarvis.voice.shared.hub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Fasi 3 e 4 (DESIGN-fase3-4.md, sezione 7.1) lato HubClient contro un hub finto: `peer_tools` e
 * `caps` nell'offer e nell'accept, `tool_call` e `tool_result`, conferme, `budget_ms` e `src`,
 * messaggi nuovi dall'app.
 */
class HubLensTest {

    private val server = ServerSocket(0)
    private val events = LinkedBlockingQueue<String>()
    @Volatile private var outcome: HubClient.ToolOutcome = HubClient.ToolOutcome.ok("mostrata sulla lente")
    @Volatile private var toolThread = ""
    @Volatile private var shot: HubClient.Snapshot? = null

    private val listener = object : HubClient.Listener {
        override fun onAccepted() { events.add("accepted") }
        override fun onAudio(pcm: ShortArray) {}
        override fun onClear() {}
        override fun onEnded(reason: String) { events.add("ended:$reason") }
        override fun onSnapshot(reqId: String, fresh: Boolean, budgetMs: Long?): HubClient.Snapshot? {
            events.add("snapshot:$reqId:$budgetMs")
            return shot
        }
        override fun onToolCall(reqId: String, name: String, args: JSONObject): HubClient.ToolOutcome {
            toolThread = Thread.currentThread().name
            events.add("tool:$reqId:$name:${args.optString("titolo")}")
            return outcome
        }
        override fun onConfirmRequest(id: String, text: String, ttlS: Int) { events.add("confirm:$id:$text:$ttlS") }
        override fun onConfirmDone(id: String, outcome: String) { events.add("done:$id:$outcome") }
    }

    private class Peer(val sock: Socket) {
        val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
        val out: OutputStream = sock.getOutputStream()
        fun json(): JSONObject {
            while (true) {
                val f = HubIpc.readFrame(input) ?: throw AssertionError("stream chiuso")
                if (f is HubIpc.Frame.Json) return JSONObject(f.text)
            }
        }
        fun send(json: String) { out.write(HubIpc.encodeJson(json)); out.flush() }
    }

    private val spec = HubLiveStart.Start(CALL, "hermes-marco", "Marco", "", "napoli", "studio", emptyList(), "127.0.0.1", 1,
        device = HubLiveStart.DEVICE_GLASSES, video = true,
        peerTools = HubClient.LENS_PEER_TOOLS, caps = HubClient.LENS_CAPS)

    private fun next(): String? = events.poll(3, TimeUnit.SECONDS)

    private fun active(accept: String = """{"type":"accept","call_id":"$CALL","video":true,
            "peer_tools":["glasses_show_card","glasses_show_list","glasses_clear"],
            "caps":["captions_phrase","confirm_tap","look"]}""".replace("\n", "")): Pair<HubClient, Peer> {
        val c = HubClient("127.0.0.1", server.localPort, CALL, spec.offerJson(), listener, 2_000, 3_000, 300)
        c.start()
        server.soTimeout = 3_000
        val hub = Peer(server.accept().also { it.soTimeout = 3_000 })
        hub.json()
        hub.send(accept)
        assertEquals("accepted", next())
        return c to hub
    }

    @After fun tearDown() { server.close() }

    // ── offer ───────────────────────────────────────────────────────────────

    @Test fun offer_peerToolsAndCapsAtTopLevel_removedFromOfferExtra() {
        val fromOrch = spec.copy(origin = "tap",
            offerExtra = """{"origin":"tap","peer_tools":["x"],"caps":["y"],"command":false}""")
        val offer = JSONObject(fromOrch.offerJson(command = true))
        assertEquals(HubClient.LENS_PEER_TOOLS, offer.getJSONArray("peer_tools").toList())
        assertEquals(HubClient.LENS_CAPS, offer.getJSONArray("caps").toList())
        val extra = offer.getJSONObject("offer_extra")
        assertFalse(extra.has("peer_tools"))
        assertFalse(extra.has("caps"))
        assertTrue(extra.getBoolean("command"))
    }

    @Test fun offer_withoutPeerToolsAndCaps_unchanged() {
        val base = HubLiveStart.Start(CALL, "p", "n", "", "", "", emptyList(), "127.0.0.1", 1,
            offerExtra = """{"origin":"tap","peer_tools":["x"]}""")
        val offer = JSONObject(base.offerJson())
        assertFalse(offer.has("peer_tools"))
        assertFalse(offer.has("caps"))
        // una copia arrivata dall'orchestrator non risale al primo livello
        assertFalse(offer.getJSONObject("offer_extra").has("peer_tools"))
    }

    // ── accept ──────────────────────────────────────────────────────────────

    @Test fun accept_peerToolsAndCaps_readOrNull() {
        val (c, _) = active()
        assertEquals(HubClient.LENS_PEER_TOOLS, c.acceptPeerTools)
        assertEquals(HubClient.LENS_CAPS, c.acceptCaps)
        assertTrue(c.hasCap(HubClient.CAP_LOOK))
        c.end()
        events.clear()

        // hub di oggi (c2dcd0c): niente campi = niente presi
        val (old, _) = active("""{"type":"accept","call_id":"$CALL","video":true}""")
        assertNull(old.acceptPeerTools)
        assertNull(old.acceptCaps)
        assertFalse(old.hasCap(HubClient.CAP_CONFIRM_TAP))
        old.end()
        events.clear()

        // solo una parte presa (interruttori dell'hub)
        val (part, _) = active("""{"type":"accept","call_id":"$CALL","peer_tools":[],"caps":["look"]}""")
        assertEquals(emptyList<String>(), part.acceptPeerTools)
        assertTrue(part.hasCap(HubClient.CAP_LOOK))
        assertFalse(part.hasCap(HubClient.CAP_CAPTIONS_PHRASE))
        part.end()
    }

    // ── tool_call / tool_result ─────────────────────────────────────────────

    @Test fun toolCall_roundTrip_onItsOwnThread() {
        val (c, hub) = active()
        hub.send("""{"type":"tool_call","call_id":"$CALL","req_id":"p1","name":"glasses_show_card",
            "args":{"titolo":"Meteo","testo":"Pioggia fino alle 18.","icona":"meteo"}}""".replace("\n", ""))
        assertEquals("tool:p1:glasses_show_card:Meteo", next())
        val r = hub.json()
        assertEquals("tool_result", r.getString("type"))
        assertEquals(CALL, r.getString("call_id"))
        assertEquals("p1", r.getString("req_id"))
        assertEquals("mostrata sulla lente", r.getString("output"))
        assertFalse(r.has("error"))
        assertEquals("jarvis-hub-tool", toolThread)
        c.end()
    }

    @Test fun toolCall_error_andDefaultIsDisabled() {
        outcome = HubClient.ToolOutcome.error(HubClient.ToolOutcome.NO_LENS)
        val (c, hub) = active()
        hub.send("""{"type":"tool_call","call_id":"$CALL","req_id":"p2","name":"glasses_clear","args":{}}""")
        assertEquals("tool:p2:glasses_clear:", next())
        val r = hub.json()
        assertEquals("no_lens", r.getString("error"))
        assertFalse(r.has("output"))
        c.end()
        val def = object : HubClient.Listener {
            override fun onAccepted() {}
            override fun onAudio(pcm: ShortArray) {}
            override fun onClear() {}
            override fun onEnded(reason: String) {}
        }
        assertEquals(HubClient.ToolOutcome.DISABLED, def.onToolCall("p", "glasses_clear", JSONObject()).error)
    }

    @Test fun toolCall_otherCallOrBeforeAccept_ignored() {
        val (c, hub) = active()
        hub.send("""{"type":"tool_call","call_id":"zzz","req_id":"p3","name":"glasses_clear","args":{}}""")
        hub.send("""{"type":"tool_call","call_id":"$CALL","req_id":"","name":"glasses_clear"}""")
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
        c.end()
    }

    // ── conferme ────────────────────────────────────────────────────────────

    @Test fun confirmRequestAndDone_toListener() {
        val (c, hub) = active()
        hub.send("""{"type":"confirm_request","call_id":"$CALL","id":"c3","text":"Apro il cancello di Albani","ttl_s":60}""")
        assertEquals("confirm:c3:Apro il cancello di Albani:60", next())
        hub.send("""{"type":"confirm_request","call_id":"$CALL","id":"c4","text":"x"}""")
        assertEquals("confirm:c4:x:${HubClient.CONFIRM_TTL_S}", next())
        hub.send("""{"type":"confirm_done","call_id":"$CALL","id":"c3","outcome":"cancelled"}""")
        assertEquals("done:c3:cancelled", next())
        c.end()
    }

    // ── snapshot: budget_ms e src ────────────────────────────────────────────

    @Test fun snapshot_budgetPassed_srcInFrame() {
        shot = HubClient.Snapshot(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1), 504, 896, ageMs = 300, src = "latest")
        val (c, hub) = active()
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n1","fresh":true,"budget_ms":9000}""")
        assertEquals("snapshot:n1:9000", next())
        val f = hub.json()
        assertEquals("latest", f.getString("src"))
        assertEquals(300, f.getInt("age_ms"))
        // hub di oggi: niente budget_ms
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n2","fresh":true}""")
        assertEquals("snapshot:n2:null", next())
        hub.json()
        c.end()
    }

    @Test fun snapshot_withoutSrc_frameUnchanged() {
        shot = HubClient.Snapshot(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1), 504, 896)
        val (c, hub) = active()
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n3","fresh":true,"budget_ms":4000}""")
        assertEquals("snapshot:n3:4000", next())
        assertFalse(hub.json().has("src"))
        c.end()
    }

    // ── messaggi dall'app ───────────────────────────────────────────────────

    @Test fun builders_matchTheInterface() {
        val ok = JSONObject(HubClient.toolResultJson(CALL, "p1", HubClient.ToolOutcome.ok("lente libera")))
        assertEquals(setOf("type", "call_id", "req_id", "output"), ok.keys().asSequence().toSet())
        val err = JSONObject(HubClient.toolResultJson(CALL, "p1", HubClient.ToolOutcome.error("bad_args")))
        assertEquals("bad_args", err.getString("error"))

        val sel = JSONObject(HubClient.lensSelectJson(CALL, "p2", 1, "Parcheggio Garibaldi"))
        assertEquals("lens_select", sel.getString("type"))
        assertEquals(1, sel.getInt("index"))
        assertEquals("Parcheggio Garibaldi", sel.getString("voce"))
        assertEquals("p2", sel.getString("req_id"))

        val rep = JSONObject(HubClient.confirmReplyJson(CALL, "c3", "yes", HubClient.SOURCE_NEURAL_BAND))
        assertEquals("confirm_reply", rep.getString("type"))
        assertEquals("c3", rep.getString("id"))
        assertEquals("yes", rep.getString("answer"))
        assertEquals("neural_band", rep.getString("source"))

        val look = JSONObject(HubClient.lookJson(CALL))
        assertEquals(setOf("type", "call_id"), look.keys().asSequence().toSet())
        assertEquals("look", look.getString("type"))

        val v = JSONObject(HubClient.videoJson(CALL, on = false, paused = false, reason = HubClient.VIDEO_THERMAL))
        assertEquals("thermal", v.getString("reason"))
        assertFalse(JSONObject(HubClient.videoJson(CALL, on = true, paused = true)).has("reason"))
    }

    @Test fun sentControls_reachTheHub() {
        val (c, hub) = active()
        assertTrue(c.sendControl(HubClient.lookJson(CALL)))
        assertEquals("look", hub.json().getString("type"))
        assertTrue(c.sendControl(HubClient.confirmReplyJson(CALL, "c3", "no", HubClient.SOURCE_TOUCHPAD)))
        assertEquals("confirm_reply", hub.json().getString("type"))
        c.end()
    }

    private fun JSONArray.toList(): List<String> = (0 until length()).map { getString(it) }

    private companion object {
        const val CALL = "a1b2c3d4"
    }
}
