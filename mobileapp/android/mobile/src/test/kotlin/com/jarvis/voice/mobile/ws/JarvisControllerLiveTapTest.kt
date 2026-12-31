package com.jarvis.voice.mobile.ws

import com.jarvis.voice.mobile.config.ControllerConfig
import com.jarvis.voice.mobile.live.LiveAudioPort
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.hub.HubClient
import com.jarvis.voice.shared.hub.HubIpc
import com.jarvis.voice.shared.hub.HubLiveStart
import com.jarvis.voice.shared.hub.LiveGeo
import com.jarvis.voice.shared.protocol.EndReason
import com.jarvis.voice.shared.protocol.LiveWake
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Fase 3 lato app (design-voice-live-hub.md 19, decisioni 19.12): il tap apre direttamente la
 * sessione hub. Orchestrator finto (MockWebServer, WS vera) e hub finto (ServerSocket, framing
 * di voice_live_hub), con il contratto come lo implementano main.py e il wakeword-server.
 */
class JarvisControllerLiveTapTest {

    private val server = MockWebServer()
    private val hubServer = ServerSocket(0)
    private val orch = FakeOrchestrator()
    private val port = FakePort()
    private val cfg = Cfg()
    private var controller: JarvisController? = null
    private val c: JarvisController get() = controller!!

    private class Cfg : ControllerConfig {
        override var url = ""
        override val token = ""
        override val ttlMillis = 600_000L
        override val deviceId = "AABBCCDDEEFF"
        override val isConfigured = true
        @Volatile var allowed = true
        override val liveOnTapAllowed: Boolean get() = allowed
        val cache = ConcurrentHashMap<String, Boolean>()
        override fun cachedLiveOnWake(deviceId: String) = cache[deviceId] ?: false
        override fun cacheLiveOnWake(deviceId: String, enabled: Boolean) { cache[deviceId] = enabled }
    }

    private class FakePort : LiveAudioPort {
        val calls = LinkedBlockingQueue<String>()
        override fun prepare() { calls.add("prepare") }
        override fun capture(): Boolean { calls.add("capture"); return true }
        override fun start(onPlaybackLevel: (Float) -> Unit): Boolean { calls.add("start"); return true }
        override fun play(pcm: ShortArray) {}
        override fun clear() {}
        override fun stop() { calls.add("stop") }
        fun drain(): List<String> = mutableListOf<String>().also { calls.drainTo(it) }
    }

    /** Orchestrator finto: welcome con live_on_wake all'apertura, raccoglie i messaggi del device. */
    private inner class FakeOrchestrator : WebSocketListener() {
        val inbound = LinkedBlockingQueue<JSONObject>()
        @Volatile var ws: WebSocket? = null
        @Volatile var liveOnWake = true
        fun expectConnection() { server.enqueue(MockResponse().withWebSocketUpgrade(this)) }
        override fun onOpen(webSocket: WebSocket, response: Response) {
            ws = webSocket
            webSocket.send("""{"type":"welcome","server_time":0,"wake_voice_gate":false,"live_on_wake":$liveOnWake}""")
        }
        override fun onMessage(webSocket: WebSocket, text: String) { inbound.add(JSONObject(text)) }
        fun send(json: String) { assertTrue(ws!!.send(json)) }

        fun next(type: String, timeoutMs: Long = 3_000): JSONObject {
            val until = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = until - System.currentTimeMillis()
                if (left <= 0) fail("nessun '$type' dal device")
                val m = inbound.poll(left, TimeUnit.MILLISECONDS) ?: throw AssertionError("nessun '$type' dal device")
                if (m.optString("type") == type) return m
            }
        }

        /** Prossimo messaggio qualsiasi (per controllare l'ordine). */
        fun nextAny(timeoutMs: Long = 3_000): JSONObject =
            inbound.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw AssertionError("nessun messaggio dal device")

        fun assertNone(type: String, ms: Long) {
            val until = System.currentTimeMillis() + ms
            while (true) {
                val left = until - System.currentTimeMillis()
                if (left <= 0) return
                val m = inbound.poll(left, TimeUnit.MILLISECONDS) ?: return
                if (m.optString("type") == type) fail("'$type' inatteso: $m")
            }
        }
    }

    private class HubPeer(val sock: Socket) {
        val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
        val out: OutputStream = sock.getOutputStream()
        fun read(): HubIpc.Frame? = HubIpc.readFrame(input)
        fun json(): JSONObject = JSONObject((read() as HubIpc.Frame.Json).text)
        fun send(json: String) { out.write(HubIpc.encodeJson(json)); out.flush() }
        fun nextJson(): JSONObject? {
            while (true) {
                when (val f = read() ?: return null) {
                    is HubIpc.Frame.Json -> return JSONObject(f.text)
                    is HubIpc.Frame.Audio -> {}
                }
            }
        }
    }

    private fun build(
        answerTimeoutMs: Long = 2_500,
        commandWindowMs: Long = 400,
        fallbackWaitMs: Long = 10_000,   // lungo: con origine tap non si deve MAI aspettare il ripiego
        relay: Boolean = false,
        deviceIdOverride: String? = null,
        phraseMinMs: Long = JarvisController.PHRASE_MIN_MS,
    ) {
        server.start()
        orch.expectConnection()
        cfg.url = "ws://${server.hostName}:${server.port}"
        controller = JarvisController(
            cfg,
            deviceIdOverride = deviceIdOverride,
            hubClientFactory = { spec, offer, l ->
                JarvisController.defaultHubClient(spec, offer, l,
                    connectTimeoutMs = 2_000, acceptTimeoutMs = if (spec.fromRequest) 2_500 else 2_000, endGraceMs = 300)
            },
            fallbackWaitMs = fallbackWaitMs,
            liveAnswerTimeoutMs = answerTimeoutMs,
            commandWindowMs = commandWindowMs,
            phraseMinMs = phraseMinMs,
        ).also {
            it.liveAudio = port
            it.remoteTtsWriter = {}   // niente AudioTrack nei test JVM
            it.relayMode = relay
        }
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
        hubServer.close()
    }

    private fun awaitState(s: HeadState, timeoutMs: Long = 3_000) {
        val until = System.currentTimeMillis() + timeoutMs
        while (c.state.value != s) {
            if (System.currentTimeMillis() > until) fail("stato ${c.state.value}, atteso $s")
            Thread.sleep(5)
        }
    }

    private fun awaitCall(name: String) {
        val until = System.currentTimeMillis() + 3_000
        while (true) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) fail("il lato audio non ha ricevuto $name")
            if (port.calls.poll(left, TimeUnit.MILLISECONDS) == name) return
        }
    }

    // ── audio di prova ───────────────────────────────────────────────────────

    private val rnd = Random(3)
    private var ph = 0
    private fun frame(sample: () -> Int): ByteArray {
        val out = ByteArray(640)
        for (i in 0 until 320) {
            val v = sample()
            out[i * 2] = (v and 0xFF).toByte(); out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }
    private fun noise() = frame { rnd.nextInt(-40, 41) }
    private fun voice() = frame { (3_000 * sin(2 * PI * 220 * (ph++) / 16_000.0)).toInt() }

    // ── helper di flusso ─────────────────────────────────────────────────────

    /** Prima connessione: un turno classico, il welcome mette live_on_wake in cache, poi a riposo. */
    private fun learnFlag() {
        c.onTap()
        orch.next("hello")
        orch.next("audio_start")
        orch.send("""{"type":"tts_done"}""")
        awaitState(HeadState.IDLE)
        port.drain()
    }

    /** Tap con il flag in cache: live_start{req_id, trigger:"tap"}. */
    private fun tapLive(): String {
        c.onTap()
        val ls = orch.next("live_start")
        assertEquals("tap", ls.getString("trigger"))
        // Origine della live per i log (DIAGNOSI-066.md, 7): il tap del telefono è "tap"
        assertEquals("tap", ls.getString("via"))
        assertFalse("telefono e orologio: niente comandi veloci", ls.has("caps"))
        val req = ls.getString("req_id")
        assertTrue(req.isNotEmpty() && req.length <= 64)
        awaitCall("capture")
        return req
    }

    private fun hubStart(req: String, callId: String = CALL, hubPort: Int = hubServer.localPort, identified: Boolean = true) = """
        {"type":"live_session_start","backend":"hub","call_id":"$callId","profile":"hermes-marco",
         "name":"Marco","voice":"","location_id":"napoli","room":"Unknown","deliver":["orchestrator"],
         "hub":{"host":"127.0.0.1","port":$hubPort},"origin":"tap","identified":$identified,
         "offer_extra":{"origin":"tap","identified":$identified,"command":false,"quick":true},"req_id":"$req"}
    """.trimIndent().replace("\n", "")

    private fun acceptHub(): HubPeer {
        hubServer.soTimeout = 3_000
        return HubPeer(hubServer.accept().also { it.soTimeout = 3_000 })
    }

    // ── flag spento = oggi ───────────────────────────────────────────────────

    @Test fun flagOff_tapIsTodaysClassicTurn() {
        orch.liveOnWake = false
        build()
        learnFlag()
        c.onTap()
        orch.next("audio_start")
        orch.assertNone("live_start", 300)
        assertNull(port.calls.poll())   // nessun capture/prepare/start: mic di oggi
        assertFalse(cfg.cachedLiveOnWake(cfg.deviceId))
    }

    @Test fun firstTapWithoutCache_isClassic_thenWelcomeEnablesLive() {
        build()
        c.onTap()
        orch.next("hello")
        orch.next("audio_start")   // cache vuota: classico
        orch.assertNone("live_start", 200)
        assertTrue(cfg.cachedLiveOnWake(cfg.deviceId))   // dal welcome, persistito
        orch.send("""{"type":"tts_done"}""")
        awaitState(HeadState.IDLE)
        tapLive()
    }

    @Test fun appSwitchOff_classicEvenWithFlagOn() {
        build()
        learnFlag()
        cfg.allowed = false
        c.onTap()
        orch.next("audio_start")
        orch.assertNone("live_start", 300)
    }

    @Test fun pushedFlag_takesEffectWithoutReconnecting() {
        orch.liveOnWake = false
        build()
        learnFlag()
        orch.send("""{"type":"live_on_wake","live_on_wake":true}""")
        Thread.sleep(150)
        tapLive()
        orch.send("""{"type":"live_declined","req_id":"x","reason":"busy"}""")   // req vecchio: ignorato
        orch.send("""{"type":"live_on_wake","live_on_wake":false}""")
        Thread.sleep(150)
        c.onTap()   // annulla la richiesta in corso
        orch.next("live_cancel")
        awaitState(HeadState.IDLE)
        c.onTap()
        orch.next("audio_start")   // flag tolto: di nuovo classico
    }

    // ── percorso felice: accept, buffer del comando, live_session_active ────

    @Test fun tapLive_commandBufferFirst_offerExtraCommand_andSessionActive() {
        build()
        learnFlag()
        val req = tapLive()
        assertEquals(HeadState.LISTENING, c.state.value)
        assertFalse(c.liveHub.value)
        // "accendi la luce" detto subito dopo il tap, prima della risposta dell'orchestrator
        val buffered = ByteArrayOutputStream()
        repeat(15) { noise().also { buffered.write(it); c.feedMicFrame(it) } }
        repeat(30) { voice().also { buffered.write(it); c.feedMicFrame(it) } }
        orch.send(hubStart(req))
        val hub = acceptHub()
        val offer = hub.json()
        assertEquals("offer", offer.getString("type"))
        assertEquals(CALL, offer.getString("call_id"))
        val extra = offer.getJSONObject("offer_extra")
        assertEquals("tap", extra.getString("origin"))
        assertTrue(extra.getBoolean("identified"))
        assertTrue(extra.getBoolean("quick"))
        assertTrue("VAD del peer: c'è un comando", extra.getBoolean("command"))
        assertTrue(offer.getBoolean("command"))      // anche al primo livello
        assertEquals("tap", offer.getString("origin"))
        assertFalse(offer.has("vad"))                // telefono: VAD di default dell'hub
        // durante l'handshake il mic continua nel buffer
        repeat(5) { voice().also { buffered.write(it); c.feedMicFrame(it) } }
        assertTrue(c.liveHub.value)
        orch.assertNone("live_session_active", 100)  // non prima dell'accept

        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        awaitCall("start")
        val active = orch.next("live_session_active")
        assertEquals(CALL, active.getString("call_id"))
        assertEquals(req, active.getString("req_id"))
        // dopo l'accept: mic dal vivo, DOPO tutto il buffer
        val live = ByteArray(640) { 9 }
        c.feedMicFrame(live)
        val got = ByteArrayOutputStream()
        val expected = buffered.toByteArray() + live
        while (got.size() < expected.size) {
            val f = hub.read() as HubIpc.Frame.Audio
            assertEquals(CALL, f.callId)
            got.write(f.pcm)
        }
        assertArrayEquals(expected, got.toByteArray())
        assertEquals(HeadState.LISTENING, c.state.value)

        // il tap a sessione avviata la chiude come oggi
        c.onTap()
        assertEquals(EndReason.BUTTON, orch.next("live_session_end").getString("reason"))
        assertEquals("ended", hub.nextJson()!!.getString("type"))
        awaitState(HeadState.IDLE)
    }

    @Test fun noSpeechAfterTap_commandFalse_offerWaitsAtMostTheWindow() {
        build(commandWindowMs = 400)
        learnFlag()
        val req = tapLive()
        val t0 = System.currentTimeMillis()
        repeat(20) { c.feedMicFrame(noise()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        val offer = hub.json()
        assertFalse(offer.getJSONObject("offer_extra").getBoolean("command"))
        assertFalse(offer.getBoolean("command"))
        assertTrue("offer entro la finestra del comando", System.currentTimeMillis() - t0 < 1_500)
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        orch.next("live_session_active")
    }

    // ── rifiuti e guasti: subito il classico ─────────────────────────────────

    @Test fun declinedBusy_startsClassicTurnAtOnce() {
        build()
        learnFlag()
        val req = tapLive()
        orch.send("""{"type":"live_declined","req_id":"$req","reason":"busy"}""")
        val t0 = System.currentTimeMillis()
        orch.next("audio_start", timeoutMs = 1_000)
        assertTrue(System.currentTimeMillis() - t0 < 1_000)
        awaitCall("stop")   // mic della live spento prima del classico
        awaitState(HeadState.LISTENING)
        orch.assertNone("live_cancel", 200)   // l'orchestrator lo sa già
    }

    @Test fun declinedDuplicateOrVoiceGate_restsWithoutClassic() {
        build()
        learnFlag()
        for (reason in listOf("duplicate", "voice_gate")) {
            val req = tapLive()
            orch.send("""{"type":"live_declined","req_id":"$req","reason":"$reason"}""")
            awaitCall("stop")
            awaitState(HeadState.IDLE)
            orch.assertNone("audio_start", 300)
        }
    }

    @Test fun hubRejectedWithOriginTap_reportsDetail_andClassicWithoutWaiting() {
        build(fallbackWaitMs = 10_000)
        learnFlag()
        val req = tapLive()
        orch.send(hubStart(req))
        val hub = acceptHub()
        hub.json()
        hub.send("""{"type":"rejected","call_id":"$CALL","reason":"provider_unavailable"}""")
        val end = orch.next("live_session_end")
        assertEquals(CALL, end.getString("call_id"))
        assertEquals(EndReason.HUB_REJECTED, end.getString("reason"))
        assertEquals("provider_unavailable", end.getString("detail"))
        // subito dopo, e nell'ordine: il turno classico (nessuna attesa in THINKING)
        val next = orch.nextAny(timeoutMs = 1_000)
        assertEquals("audio_start", next.getString("type"))
        assertNotEquals(HeadState.THINKING, c.state.value)
        awaitState(HeadState.LISTENING)
        assertFalse(c.liveHub.value)
        orch.assertNone("live_session_active", 200)
    }

    @Test fun hubUnreachableWithOriginTap_classicAtOnce() {
        build()
        learnFlag()
        val dead = ServerSocket(0).let { val p = it.localPort; it.close(); p }
        val req = tapLive()
        orch.send(hubStart(req, hubPort = dead))
        assertEquals(EndReason.HUB_UNREACHABLE, orch.next("live_session_end").getString("reason"))
        orch.next("audio_start", timeoutMs = 1_000)
    }

    @Test fun acceptTimeoutWithOriginTap_isHubUnreachable_thenClassic() {
        build()
        learnFlag()
        val req = tapLive()
        orch.send(hubStart(req))
        val hub = acceptHub()
        hub.json()   // offer, poi niente accept: scade l'accept tardivo (2,5 s nel test, 7 s in app)
        assertEquals(EndReason.HUB_UNREACHABLE, orch.next("live_session_end", timeoutMs = 5_000).getString("reason"))
        orch.next("audio_start", timeoutMs = 1_000)
    }

    @Test fun answerTimeout_sendsLiveCancel_thenClassic() {
        build(answerTimeoutMs = 300)
        learnFlag()
        val req = tapLive()
        val cancel = orch.next("live_cancel", timeoutMs = 2_000)
        assertEquals(req, cancel.getString("req_id"))
        orch.next("audio_start", timeoutMs = 1_000)
        awaitCall("stop")
        // risposta tardiva col req vecchio: ignorata, nessun hub
        orch.send(hubStart(req))
        hubServer.soTimeout = 400
        try { hubServer.accept().close(); fail("connessione all'hub con un req_id scaduto") } catch (_: SocketTimeoutException) {}
    }

    @Test fun staleReqId_ignored_pendingStillWaits() {
        build()
        learnFlag()
        val req = tapLive()
        orch.send(hubStart("vecchio"))
        orch.send("""{"type":"live_declined","req_id":"vecchio","reason":"busy"}""")
        hubServer.soTimeout = 400
        try { hubServer.accept().close(); fail("connessione all'hub con un req_id diverso") } catch (_: SocketTimeoutException) {}
        orch.assertNone("audio_start", 100)
        // la risposta giusta invece apre la sessione
        orch.send(hubStart(req))
        val hub = acceptHub()
        assertEquals("offer", hub.json().getString("type"))
    }

    // ── rinuncia dell'utente ─────────────────────────────────────────────────

    @Test fun tapWhileWaitingForOrchestrator_liveCancel_andIdle() {
        build()
        learnFlag()
        val req = tapLive()
        c.onTap()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        awaitCall("stop")
        awaitState(HeadState.IDLE)
        orch.assertNone("audio_start", 300)
    }

    @Test fun tapDuringHubHandshake_liveCancel_endedToHub_noLiveSessionEnd() {
        build()
        learnFlag()
        val req = tapLive()
        orch.send(hubStart(req))
        val hub = acceptHub()
        hub.json()
        c.onTap()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        assertEquals("ended", hub.nextJson()!!.getString("type"))
        awaitState(HeadState.IDLE)
        assertFalse(c.liveHub.value)
        orch.assertNone("live_session_end", 300)
        orch.assertNone("audio_start", 100)
    }

    // ── sessione avviata: annunci e guasti ───────────────────────────────────

    private fun openTapSession(): Pair<String, HubPeer> {
        learnFlag()
        val req = tapLive()
        orch.send(hubStart(req))
        val hub = acceptHub()
        hub.json()
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        orch.next("live_session_active")
        return req to hub
    }

    @Test fun announce_relayedToHub_onlyForTheCurrentCall() {
        build()
        val (_, hub) = openTapSession()
        orch.send("""{"type":"announce","call_id":"altra","text":"non mio","urgent":false}""")
        orch.send("""{"type":"announce","call_id":"$CALL","text":"La lavatrice ha finito","urgent":true}""")
        val a = hub.nextJson()!!
        assertEquals("announce", a.getString("type"))
        assertEquals(CALL, a.getString("call_id"))
        assertEquals("La lavatrice ha finito", a.getString("text"))
        assertTrue(a.getBoolean("urgent"))
    }

    @Test fun errorAfterAccept_withOriginTap_goesIdle_noClassic() {
        build()
        val (_, hub) = openTapSession()
        hub.sock.close()   // hub che cade a sessione avviata
        assertEquals(EndReason.ERROR, orch.next("live_session_end").getString("reason"))
        awaitState(HeadState.IDLE, timeoutMs = 1_000)   // niente THINKING: con origine tap non c'è ripiego
        orch.assertNone("audio_start", 300)
    }

    @Test fun turnEventsDuringPending_ignored() {
        build()
        learnFlag()
        tapLive()
        orch.send("""{"type":"tts_done"}""")
        Thread.sleep(200)
        assertEquals(HeadState.LISTENING, c.state.value)
    }

    // ── watch (relay) ────────────────────────────────────────────────────────

    @Test fun watchTap_capturesViaLiveMode_connectingState_lowSensitivityVad() {
        build(relay = true)
        c.onTap()
        orch.next("hello")
        orch.next("audio_start")
        orch.send("""{"type":"tts_done"}""")
        awaitState(HeadState.IDLE)
        port.drain()
        val req = tapLive()
        // Watch: niente LISTENING durante l'attesa, così non apre il mic di oggi (x8)
        awaitState(HeadState.CONNECTING)
        repeat(15) { c.feedMicFrame(noise()) }   // mic AEC del watch dal canale
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        val offer = hub.json()
        assertEquals("START_SENSITIVITY_LOW", offer.getJSONObject("vad").getString("startOfSpeechSensitivity"))
        assertTrue(offer.getJSONObject("offer_extra").getBoolean("command"))
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals(req, orch.next("live_session_active").getString("req_id"))
        assertEquals(HeadState.LISTENING, c.state.value)
    }

    // ── occhiali: live esplicito, offer con device e VAD, transcript, snapshot ──

    private fun awaitLiveLine(text: String) {
        val until = System.currentTimeMillis() + 3_000
        while (c.liveLine.value?.text != text) {
            if (System.currentTimeMillis() > until) fail("liveLine ${c.liveLine.value}, attesa \"$text\"")
            Thread.sleep(5)
        }
    }

    @Test fun requestLive_withoutCachedFlag_sendsLiveStart_glassesOffer() {
        orch.liveOnWake = false
        build()
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        c.liveVadOverride = HubLiveStart.SPEAKER_NEAR_MIC_VAD
        c.liveVideo = { true }
        c.requestLive(LiveWake.VIA_HEY_META)
        orch.next("hello")
        val ls = orch.next("live_start")
        assertEquals("tap", ls.getString("trigger"))
        // "Hey Meta": via dedicato, origin resta tap
        assertEquals("hey_meta", ls.getString("via"))
        val req = ls.getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        val offer = hub.json()
        assertEquals("hey_meta", offer.getJSONObject("offer_extra").getString("via"))
        assertEquals("tap", offer.getJSONObject("offer_extra").getString("origin"))
        assertEquals("glasses", offer.getString("device"))
        assertEquals("START_SENSITIVITY_LOW", offer.getJSONObject("vad").getString("startOfSpeechSensitivity"))
        assertTrue(offer.getBoolean("video"))
        assertFalse(offer.getJSONObject("offer_extra").has("video"))
        hub.send("""{"type":"accept","call_id":"$CALL","video":true}""")
        assertEquals(req, orch.next("live_session_active").getString("req_id"))

        // occhiali in pausa da un tap: l'hub lo sa (offer con video, accept che la prende)
        c.sendLiveVideoState(on = true, paused = true)
        val video = hub.nextJson()!!
        assertEquals("video", video.getString("type"))
        assertEquals(CALL, video.getString("call_id"))
        assertTrue(video.getBoolean("paused"))

        hub.send("""{"type":"transcript","call_id":"$CALL","role":"caller","text":"Ci sei?"}""")
        awaitLiveLine("Ci sei?")
        assertTrue(c.liveLine.value!!.fromUser)
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Eccomi."}""")
        awaitLiveLine("Eccomi.")
        assertEquals("assistant", c.liveLine.value!!.role)
        assertFalse(c.liveLine.value!!.fromUser)

        // nessuna fotocamera collegata: l'hub riceve no_video
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n1","fresh":true}""")
        val frame = hub.nextJson()!!
        assertEquals("frame", frame.getString("type"))
        assertEquals(HubClient.FRAME_NO_VIDEO, frame.getString("error"))

        // con il provider (hook fotocamera acceso) parte il JPEG
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7)
        c.snapshotProvider = { _, _ -> HubClient.Snapshot(jpeg, 360, 640) }
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n2","fresh":true}""")
        val shot = hub.nextJson()!!
        assertEquals("n2", shot.getString("req_id"))
        assertArrayEquals(jpeg, java.util.Base64.getDecoder().decode(shot.getString("jpeg_b64")))

        c.endLiveSession()
        assertEquals(EndReason.BUTTON, orch.next("live_session_end").getString("reason"))
        awaitState(HeadState.IDLE)
    }

    @Test fun liveVideo_decidedOnHubThread_andLiveVideoActiveFollowsAccept() {
        // Il permesso può essere riletto (fino a 500 ms): mai sul thread della WS dell'orchestrator
        orch.liveOnWake = false
        build()
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        var thread = ""
        c.liveVideo = { thread = Thread.currentThread().name; true }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        assertTrue(hub.json().getBoolean("video"))
        assertEquals("jarvis-hub-rx", thread)
        assertTrue(c.liveVideoActive)   // prima dell'accept vale l'offer
        hub.send("""{"type":"accept","call_id":"$CALL","video":true}""")
        orch.next("live_session_active")
        assertTrue(c.liveVideoActive)
        c.endLiveSession()
        orch.next("live_session_end")
        awaitState(HeadState.IDLE)
        assertFalse(c.liveVideoActive)
    }

    @Test fun liveGeo_inTheOfferOnHubThread_thenGeoMessagesDuringTheLive() {
        orch.liveOnWake = false
        build()
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        var thread = ""
        c.liveGeo = { thread = Thread.currentThread().name; LiveGeo(45.464211, 9.191383, 35.0, 4) }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        val offer = hub.json()
        val geo = offer.getJSONObject("geo")
        assertEquals(45.464211, geo.getDouble("lat"), 1e-9)
        assertEquals(35, geo.getInt("acc_m"))
        assertEquals(4, geo.getInt("age_s"))
        assertEquals("glasses", offer.getString("device"))
        assertEquals("jarvis-hub-rx", thread)
        assertEquals(45.464211, c.liveOfferGeo!!.lat, 1e-9)
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        orch.next("live_session_active")
        // spostamento durante la live: messaggio `geo` con il call_id
        assertTrue(c.sendLiveGeo(LiveGeo(45.470496, 9.179293, 12.0, 1)))
        val m = hub.nextJson()!!
        assertEquals("geo", m.getString("type"))
        assertEquals(CALL, m.getString("call_id"))
        assertEquals(45.470496, m.getDouble("lat"), 1e-9)
        assertEquals(12, m.getInt("acc_m"))
        c.endLiveSession()
        orch.next("live_session_end")
        awaitState(HeadState.IDLE)
        assertNull(c.liveOfferGeo)
        assertFalse(c.sendLiveGeo(LiveGeo(45.0, 9.0, null, 0)))
    }

    @Test fun liveGeo_nullOrThrowing_offerWithoutGeo() {
        orch.liveOnWake = false
        build()
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        c.liveGeo = { throw SecurityException("permesso revocato") }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        assertFalse(hub.json().has("geo"))
        assertNull(c.liveOfferGeo)
    }

    @Test fun hubWithoutDeviceFrames_acceptWithoutVideo_noVideoMessages() {
        // Hub precedente a f7ae9f2: accept senza `video`, la fotocamera non c'è per lui
        orch.liveOnWake = false
        build()
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        c.liveVideo = { true }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        assertTrue(hub.json().getBoolean("video"))
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        orch.next("live_session_active")
        // il tasto di cattura degli occhiali non promette la foto
        assertFalse(c.liveVideoActive)
        c.sendLiveVideoState(on = true, paused = true)
        // nessun `video` all'hub: il prossimo frame JSON è la risposta allo snapshot
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n1","fresh":true}""")
        assertEquals("frame", hub.nextJson()!!.getString("type"))
        c.endLiveSession()
        orch.next("live_session_end")
    }

    @Test fun hubRefusesVideo_acceptVideoFalse_noVideoMessages() {
        orch.liveOnWake = false
        build()
        c.liveVideo = { true }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        hub.json()
        hub.send("""{"type":"accept","call_id":"$CALL","video":false}""")
        orch.next("live_session_active")
        assertFalse(c.liveVideoActive)
        c.sendLiveVideoState(on = false, paused = true)
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n1","fresh":true}""")
        assertEquals("frame", hub.nextJson()!!.getString("type"))
        c.endLiveSession()
        orch.next("live_session_end")
    }

    // ── occhiali: Chiedi = sempre il turno classico ─────────────────────────

    @Test fun ask_withLiveFlagOn_isAlwaysClassicTurn() {
        build()
        learnFlag()
        assertTrue(cfg.cachedLiveOnWake(cfg.deviceId))
        c.ask()
        orch.next("audio_start")
        orch.assertNone("live_start", 300)
        assertNull(port.calls.poll())   // niente mic della live: mic del turno di oggi
        // il tap di telefono e watch resta quello di prima: con il flag apre la live
        orch.send("""{"type":"tts_done"}""")
        awaitState(HeadState.IDLE)
        tapLive()
    }

    @Test fun tapIfActive_atRest_withLiveFlagOn_startsNothing() {
        // Tocco degli occhiali deciso su un turno che intanto è finito: a riposo non apre la live
        build()
        learnFlag()
        assertTrue(cfg.cachedLiveOnWake(cfg.deviceId))
        awaitState(HeadState.IDLE)
        c.tapIfActive()
        orch.assertNone("live_start", 300)
        orch.assertNone("audio_start", 100)
        assertEquals(HeadState.IDLE, c.state.value)
        assertNull(port.calls.poll())
    }

    @Test fun tapIfActive_duringTurn_actsLikeATap() {
        build()
        learnFlag()
        c.ask()
        orch.next("audio_start")
        awaitState(HeadState.LISTENING)
        c.tapIfActive()   // secondo tap: chiude l'ascolto come onTap
        orch.next("audio_flush")
        orch.assertNone("live_start", 300)
    }

    @Test fun ask_duringLiveRequest_cancelsLikeATap() {
        build()
        learnFlag()
        tapLive()
        c.ask()
        orch.next("live_cancel")
        awaitState(HeadState.IDLE)
    }

    // ── hello: device con id suo (watch, occhiali) ─────────────────────────

    @Test fun hello_ownDeviceId_carriesParentAndKind() {
        build(deviceIdOverride = "AABBCCDDEEF1")
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        c.ask()
        val hello = orch.next("hello")
        assertEquals("AndroidPhone", hello.getString("device_type"))
        assertEquals(cfg.deviceId, hello.getString("parent_device_id"))
        assertEquals("glasses", hello.getString("device_kind"))
    }

    @Test fun hello_phone_unchanged() {
        build()
        c.onTap()
        val hello = orch.next("hello")
        assertFalse(hello.has("parent_device_id"))
        assertFalse(hello.has("device_kind"))
        assertEquals("AndroidPhone", hello.getString("device_type"))
    }

    @Test fun requestLive_declined_startsClassicTurn() {
        orch.liveOnWake = false
        build()
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        orch.send("""{"type":"live_declined","req_id":"$req","reason":"disabled"}""")
        orch.next("audio_start")   // turno classico: lì "avvia una sessione live" come oggi
        awaitCall("stop")
    }

    @Test fun requestLive_appSwitchOff_isATap() {
        build()
        cfg.allowed = false
        c.requestLive()
        orch.next("audio_start")
        orch.assertNone("live_start", 300)
    }

    @Test fun phoneController_offerUnchanged_withoutGlassesHooks() {
        build()
        learnFlag()
        val req = tapLive()
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val offer = acceptHub().json()
        assertFalse(offer.has("device"))
        assertFalse(offer.has("vad"))
        assertFalse(offer.has("video"))
    }

    // ── fasi 3 e 4: peer_tools e caps, strumenti della lente, conferme, frasi, video ──

    /** Live degli occhiali con l'hub nuovo: offer con peer_tools e caps, accept che li prende. */
    private fun glassesLive(accept: String): HubPeer {
        orch.liveOnWake = false
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        c.livePeerTools = HubClient.LENS_PEER_TOOLS
        c.liveCaps = HubClient.LENS_CAPS
        c.liveVideo = { true }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        val offer = hub.json()
        assertEquals(HubClient.LENS_PEER_TOOLS, (0 until offer.getJSONArray("peer_tools").length()).map { offer.getJSONArray("peer_tools").getString(it) })
        assertEquals(HubClient.LENS_CAPS, (0 until offer.getJSONArray("caps").length()).map { offer.getJSONArray("caps").getString(it) })
        assertFalse(offer.getJSONObject("offer_extra").has("peer_tools"))
        hub.send(accept)
        assertEquals(req, orch.next("live_session_active").getString("req_id"))
        return hub
    }

    private val fullAccept = """{"type":"accept","call_id":"$CALL","video":true,
        "peer_tools":["glasses_show_card","glasses_show_list","glasses_clear"],
        "caps":["captions_phrase","confirm_tap","look"]}""".replace("\n", "").replace("        ", "")

    @Test fun phase34_toolsConfirmsLookSelectAndVideoReason() {
        build()
        val tools = LinkedBlockingQueue<String>()
        c.toolHandler = { req, name, args -> tools.add("$req:$name:${args.optString("titolo")}"); HubClient.ToolOutcome.ok("mostrata sulla lente") }
        val confirms = LinkedBlockingQueue<String>()
        c.confirmHandler = object : JarvisController.ConfirmHandler {
            override fun onRequest(id: String, text: String, ttlS: Int) { confirms.add("req:$id:$text:$ttlS") }
            override fun onDone(id: String, outcome: String) { confirms.add("done:$id:$outcome") }
        }
        val budgets = LinkedBlockingQueue<String>()
        c.snapshotProvider = { _, b -> budgets.add("$b"); null }
        val hub = glassesLive(fullAccept)
        assertTrue(c.liveAccepted.value)
        assertTrue(c.liveHasCap(HubClient.CAP_LOOK))

        // strumento della lente: andata e ritorno
        hub.send("""{"type":"tool_call","call_id":"$CALL","req_id":"p1","name":"glasses_show_card","args":{"titolo":"Meteo","testo":"Pioggia."}}""")
        assertEquals("p1:glasses_show_card:Meteo", tools.poll(3, TimeUnit.SECONDS))
        val r = hub.nextJson()!!
        assertEquals("tool_result", r.getString("type"))
        assertEquals("mostrata sulla lente", r.getString("output"))

        // conferma a tocco
        hub.send("""{"type":"confirm_request","call_id":"$CALL","id":"c3","text":"Apro il cancello","ttl_s":60}""")
        assertEquals("req:c3:Apro il cancello:60", confirms.poll(3, TimeUnit.SECONDS))
        assertTrue(c.sendConfirmReply("c3", "yes", HubClient.SOURCE_NEURAL_BAND))
        val rep = hub.nextJson()!!
        assertEquals("confirm_reply", rep.getString("type"))
        assertEquals("neural_band", rep.getString("source"))
        hub.send("""{"type":"confirm_done","call_id":"$CALL","id":"c3","outcome":"yes"}""")
        assertEquals("done:c3:yes", confirms.poll(3, TimeUnit.SECONDS))

        // tasto di cattura e scelta dalla lista
        assertTrue(c.sendLook())
        assertEquals("look", hub.nextJson()!!.getString("type"))
        assertTrue(c.sendLensSelect("p2", 1, "Parcheggio Garibaldi"))
        val sel = hub.nextJson()!!
        assertEquals("lens_select", sel.getString("type"))
        assertEquals(1, sel.getInt("index"))

        // stato della fotocamera con il motivo
        c.sendLiveVideoState(on = false, paused = false, reason = HubClient.VIDEO_THERMAL)
        val v = hub.nextJson()!!
        assertEquals("video", v.getString("type"))
        assertEquals("thermal", v.getString("reason"))
        assertFalse(v.getBoolean("on"))

        // budget_ms dello snapshot fino al provider
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n1","fresh":true,"budget_ms":4000}""")
        assertEquals("4000", budgets.poll(3, TimeUnit.SECONDS))
        assertEquals("frame", hub.nextJson()!!.getString("type"))

        c.endLiveSession()
        orch.next("live_session_end")
        awaitState(HeadState.IDLE)
        assertFalse(c.liveAccepted.value)
    }

    @Test fun phase34_withoutToolHandler_disabled_withoutCaps_noLookNoConfirm() {
        build()
        val hub = glassesLive("""{"type":"accept","call_id":"$CALL","video":true}""")
        hub.send("""{"type":"tool_call","call_id":"$CALL","req_id":"p1","name":"glasses_clear","args":{}}""")
        assertEquals("disabled", hub.nextJson()!!.getString("error"))
        // hub di oggi: niente caps, quindi niente look né confirm_reply
        assertFalse(c.sendLook())
        assertFalse(c.sendConfirmReply("c1", "yes", HubClient.SOURCE_TOUCHPAD))
        c.endLiveSession()
        orch.next("live_session_end")
    }

    private fun awaitLine(text: String, timeoutMs: Long = 3_000) {
        val until = System.currentTimeMillis() + timeoutMs
        while (c.liveLine.value?.text != text) {
            if (System.currentTimeMillis() > until) fail("liveLine ${c.liveLine.value}, attesa \"$text\"")
            Thread.sleep(5)
        }
    }

    @Test fun phase34_phraseQueue_onePerInterval_keptByCallerFlushedByClear() {
        build(phraseMinMs = 400)
        val hub = glassesLive(fullAccept)
        val t0 = System.currentTimeMillis()
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Per la carbonara servono uova."}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Poi guanciale e pecorino."}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Pepe a piacere."}""")
        awaitLine("Per la carbonara servono uova.")
        val firstTurn = c.liveLine.value!!.turn
        awaitLine("Poi guanciale e pecorino.")
        assertTrue("la seconda frase deve aspettare l'intervallo", System.currentTimeMillis() - t0 >= 350)
        assertEquals(firstTurn, c.liveLine.value!!.turn)
        awaitLine("Pepe a piacere.")
        assertTrue(System.currentTimeMillis() - t0 >= 750)

        // la riga del chiamante (spesso in ritardo) passa subito, ma le frasi del modello in coda
        // restano e arrivano dopo, una per intervallo (review 13/12)
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Altro?"}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Ancora una cosa."}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"caller","text":"Basta così"}""")
        awaitLine("Basta così")
        assertTrue(c.liveLine.value!!.fromUser)
        assertTrue(c.liveLine.value!!.turn > firstTurn)
        awaitLine("Ancora una cosa.")
        assertFalse(c.liveLine.value!!.fromUser)

        // barge-in: le frasi in coda non arrivano più
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Uno."}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Due."}""")
        awaitLine("Uno.")
        hub.send("""{"type":"clear","call_id":"$CALL"}""")
        Thread.sleep(900)
        assertEquals("Uno.", c.liveLine.value!!.text)

        c.endLiveSession()
        orch.next("live_session_end")
    }

    @Test fun phase34_withoutCaptionsPhrase_linesImmediate() {
        build(phraseMinMs = 2_000)
        val hub = glassesLive("""{"type":"accept","call_id":"$CALL","video":true,"caps":["look"]}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Uno."}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Due."}""")
        awaitLine("Due.", timeoutMs = 1_000)
        c.endLiveSession()
        orch.next("live_session_end")
    }

    private companion object {
        const val CALL = "ab12cd34"
    }

    @Test fun phase34_lensContentOff_offerWithoutPeerTools() {
        // Preferenza "Contenuti di Jarvis sulla lente" spenta: Gemini non vede gli strumenti
        build()
        orch.liveOnWake = false
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        c.livePeerTools = HubClient.LENS_PEER_TOOLS
        c.livePeerToolsEnabled = { false }
        c.liveCaps = HubClient.LENS_CAPS
        c.liveVideo = { true }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        val offer = hub.json()
        assertFalse(offer.has("peer_tools"))
        assertEquals(HubClient.LENS_CAPS.size, offer.getJSONArray("caps").length())
        hub.send("""{"type":"accept","call_id":"$CALL","video":true,"caps":["look"]}""")
        assertEquals(req, orch.next("live_session_active").getString("req_id"))
        c.endLiveSession()
        orch.next("live_session_end")
    }

    // ── navigazione a voce (DESIGN-nav-voce.md 3.2.1): nav_* e capacità nav insieme ──

    private fun navOffer(lensOn: Boolean, navOn: Boolean): Pair<HubPeer, JSONObject> {
        orch.liveOnWake = false
        c.liveDevice = HubLiveStart.DEVICE_GLASSES
        c.livePeerTools = HubClient.LENS_PEER_TOOLS
        c.livePeerToolsEnabled = { lensOn }
        c.liveNavTools = HubClient.NAV_PEER_TOOLS
        c.liveNavToolsEnabled = { navOn }
        c.liveCaps = HubClient.LENS_CAPS
        c.liveVideo = { true }
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitCall("capture")
        repeat(25) { c.feedMicFrame(voice()) }
        orch.send(hubStart(req))
        val hub = acceptHub()
        return hub to hub.json()
    }

    private fun JSONObject.list(key: String): List<String> =
        optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()

    @Test fun nav_offerConINavECapacita_eNavEvent() {
        build()
        val (hub, offer) = navOffer(lensOn = true, navOn = true)
        assertEquals(HubClient.LENS_PEER_TOOLS + HubClient.NAV_PEER_TOOLS, offer.list("peer_tools"))
        assertEquals(listOf("captions_phrase", "confirm_tap", "look", "nav"), offer.list("caps"))
        hub.send("""{"type":"accept","call_id":"$CALL","video":true,
            "peer_tools":["glasses_show_card","glasses_show_list","glasses_clear","nav_search","nav_choose","nav_start","nav_stop","nav_status"],
            "caps":["captions_phrase","confirm_tap","look","nav"]}""".replace("\n", "").replace("            ", ""))
        orch.next("live_session_active")
        // nav_event all'hub solo con la capacità presa
        assertTrue(c.sendNavEvent("chosen", "k3f9a2", 2, "walking", "neural_band", null))
        val e = hub.nextJson()!!
        assertEquals("nav_event", e.getString("type"))
        assertEquals("chosen", e.getString("event"))
        assertEquals(2, e.getInt("n"))
        c.endLiveSession()
        orch.next("live_session_end")
    }

    @Test fun nav_spenta_niente_nav_niente_capacita() {
        build()
        val (hub, offer) = navOffer(lensOn = true, navOn = false)
        assertEquals(HubClient.LENS_PEER_TOOLS, offer.list("peer_tools"))
        assertEquals(HubClient.LENS_CAPS, offer.list("caps"))
        // hub che non prende nav: niente nav_event
        hub.send(fullAccept)
        orch.next("live_session_active")
        assertFalse(c.sendNavEvent("chosen", "k3f9a2", 1, null, null, null))
        c.endLiveSession()
        orch.next("live_session_end")
    }

    @Test fun nav_senzaContenutiDellaLente_soloINav() {
        // le due preferenze sono separate: "Contenuti" spenta, navigazione a voce accesa
        build()
        val (hub, offer) = navOffer(lensOn = false, navOn = true)
        assertEquals(HubClient.NAV_PEER_TOOLS, offer.list("peer_tools"))
        assertTrue(offer.list("caps").contains("nav"))
        hub.send("""{"type":"accept","call_id":"$CALL","video":true}""")
        orch.next("live_session_active")
        c.endLiveSession()
        orch.next("live_session_end")
    }
}
