package com.jarvis.voice.mobile.ws

import com.jarvis.voice.mobile.config.ControllerConfig
import com.jarvis.voice.mobile.live.LiveAudioPort
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.audio.DoneChime
import com.jarvis.voice.shared.hub.HubIpc
import com.jarvis.voice.shared.protocol.EndReason
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * Comandi veloci prima della live (DESIGN-comandi-veloci-v2.md) contro un orchestrator finto (WS vera)
 * e un hub finto. L'orchestrator tiene testi e frame binari in una coda sola: conta l'ordine.
 */
class JarvisControllerQuickCommandTest {

    private var server = MockWebServer()
    private val cfg = Cfg()
    private val hubServer = ServerSocket(0)
    private val orch = FakeOrchestrator()
    private val port = FakePort()
    private val played = LinkedBlockingQueue<ShortArray>()
    /** Card di conferma mostrate e tolte. */
    private val cards = LinkedBlockingQueue<String>()
    private lateinit var c: JarvisController

    private class Cfg : ControllerConfig {
        @Volatile override var url = ""
        override val token = ""
        override val ttlMillis = 600_000L
        override val deviceId = "AABBCCDDEEFF"
        override val isConfigured = true
    }

    private class FakePort : LiveAudioPort {
        val calls = LinkedBlockingQueue<String>()
        /** Microfono della live acceso. */
        @Volatile var micOn = false
        /** Al tap il microfono c'è. */
        @Volatile var micFree = true
        override fun capture(): Boolean { micOn = micFree; calls.add("capture"); return micFree }
        override fun start(onPlaybackLevel: (Float) -> Unit): Boolean { micOn = true; calls.add("start"); return true }
        override fun play(pcm: ShortArray) {}
        override fun clear() {}
        override fun stop() { micOn = false; calls.add("stop") }
    }

    private inner class FakeOrchestrator : WebSocketListener() {
        /** JSONObject o ByteString, nell'ordine di arrivo. */
        val inbound = LinkedBlockingQueue<Any>()
        @Volatile var ws: WebSocket? = null
        fun expectConnection() { server.enqueue(MockResponse().withWebSocketUpgrade(this)) }
        override fun onOpen(webSocket: WebSocket, response: Response) {
            ws = webSocket
            webSocket.send("""{"type":"welcome","live_on_wake":false}""")
        }
        override fun onMessage(webSocket: WebSocket, text: String) { inbound.add(JSONObject(text)) }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) { inbound.add(bytes) }
        fun send(json: String) { assertTrue(ws!!.send(json)) }

        /** Prossimo messaggio [type]; un frame binario prima di lui è un errore. */
        fun next(type: String, timeoutMs: Long = 3_000): JSONObject {
            val until = System.currentTimeMillis() + timeoutMs
            while (true) {
                val m = inbound.poll(until - System.currentTimeMillis(), TimeUnit.MILLISECONDS)
                    ?: throw AssertionError("nessun '$type' dal device")
                if (m is ByteString) throw AssertionError("frame binario fuori ascolto aspettando '$type'")
                if ((m as JSONObject).optString("type") == type) return m
            }
        }

        /** Audio ricevuto: esattamente [expected], nell'ordine. */
        fun expectAudio(expected: ByteArray) {
            val got = ByteArrayOutputStream()
            while (got.size() < expected.size) {
                val m = inbound.poll(3, TimeUnit.SECONDS) ?: throw AssertionError("audio: ${got.size()} byte su ${expected.size}")
                got.write((m as? ByteString ?: throw AssertionError("atteso audio, arrivato $m")).toByteArray())
            }
            assertArrayEquals(expected, got.toByteArray())
        }

        /** Per [ms] nessun messaggio, né testo né audio. */
        fun assertSilent(ms: Long = 250) {
            inbound.poll(ms, TimeUnit.MILLISECONDS)?.let { fail("messaggio inatteso: ${if (it is ByteString) "binario" else it}") }
        }
    }

    private class HubPeer(sock: Socket) {
        private val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
        private val out = sock.getOutputStream()
        fun json(): JSONObject = JSONObject((HubIpc.readFrame(input) as HubIpc.Frame.Json).text)
        fun send(json: String) { out.write(HubIpc.encodeJson(json)); out.flush() }
        fun audio(size: Int): ByteArray {
            val got = ByteArrayOutputStream()
            while (got.size() < size) got.write((HubIpc.readFrame(input) as HubIpc.Frame.Audio).pcm)
            return got.toByteArray()
        }
    }

    private fun build(
        quick: Boolean = true,
        answerTimeoutMs: Long = 2_500,
        listenMarginMs: Long = 10_000,
        decisionMs: Long = 15_000,
        holdMs: Long = 120_000,
    ) {
        startServer()
        c = JarvisController(
            cfg,
            hubClientFactory = { spec, offer, l ->
                JarvisController.defaultHubClient(spec, offer, l, connectTimeoutMs = 2_000, acceptTimeoutMs = 2_500, endGraceMs = 300)
            },
            liveAnswerTimeoutMs = answerTimeoutMs,
            commandWindowMs = 200,
            listenMarginMs = listenMarginMs,
            decisionMs = decisionMs,
            holdMs = holdMs,
        ).also {
            it.liveAudio = port
            it.remoteTtsWriter = { pcm -> played.add(pcm) }   // niente AudioTrack nei test JVM
            it.quickCommands = { quick }
            it.confirmHandler = object : JarvisController.ConfirmHandler {
                override fun onRequest(id: String, text: String, ttlS: Int) { cards.add("card $id $text $ttlS") }
                override fun onDone(id: String, outcome: String) { cards.add("via $id $outcome") }
            }
        }
    }

    private fun startServer() {
        server.start()
        orch.expectConnection()
        cfg.url = "ws://${server.hostName}:${server.port}"
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
        hubServer.close()
    }

    // ── helper ───────────────────────────────────────────────────────────────

    private fun await(what: String, timeoutMs: Long = 3_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) fail("$what (stato ${c.state.value})")
            Thread.sleep(5)
        }
    }

    private fun awaitState(s: HeadState) = await("atteso $s") { c.state.value == s }
    private fun awaitMic(on: Boolean) = await("microfono della live acceso=$on") { port.micOn == on }

    private var ph = 0
    private fun voice(level: Int): ByteArray = ByteArray(640).also { out ->
        for (i in 0 until 320) {
            val v = (level * sin(2 * PI * 220 * (ph++) / 16_000.0)).toInt()
            out[i * 2] = v.toByte(); out[i * 2 + 1] = (v shr 8).toByte()
        }
    }

    /** Frase di [frames] frame dal microfono, voce e poi un quarto di pausa; ritorna i byte. */
    private fun speak(frames: Int): ByteArray {
        val all = ByteArrayOutputStream()
        repeat(frames) { voice(if (it * 4 < frames * 3) 3_000 else 30).also { f -> all.write(f); c.feedMicFrame(f) } }
        return all.toByteArray()
    }

    /** Avvio della live: ritorna il req_id del live_start, col microfono già acceso. */
    private fun request(): String {
        c.requestLive()
        val req = orch.next("live_start").getString("req_id")
        awaitMic(true)
        return req
    }

    private fun listen(req: String, maxMs: Long = 10_000) =
        orch.send("""{"type":"live_listen","req_id":"$req","max_ms":$maxMs}""")

    private fun speechEnd() {
        orch.send("""{"type":"speech_end"}""")
        awaitState(HeadState.THINKING)
    }

    private fun phraseTurn(req: String) {
        orch.send("""{"type":"phrase_turn","req_id":"$req"}""")
        awaitMic(false)
        awaitState(HeadState.THINKING)
    }

    /** Fino a phrase_turn: live_listen, frase, speech_end. Ritorna req_id e audio detto. */
    private fun requestUpToTurn(): Pair<String, ByteArray> {
        val req = request()
        listen(req)
        awaitState(HeadState.LISTENING)
        val said = speak(40)
        orch.expectAudio(said)
        speechEnd()
        phraseTurn(req)
        return req to said
    }

    private fun tts() {
        orch.send("""{"type":"tts_start"}""")
        awaitState(HeadState.SPEAKING)
    }

    private fun ttsDone() {
        orch.send("""{"type":"tts_done"}""")
        awaitState(HeadState.IDLE)
    }

    private val opus = OpusEncoder(16_000, 1, OpusApplication.OPUS_APPLICATION_VOIP)

    /** Un frame di TTS dall'orchestrator. */
    private fun ttsFrame() {
        val pcm = ShortArray(320) { (3_000 * sin(2 * PI * 220 * it / 16_000.0)).toInt().toShort() }
        val out = ByteArray(1_000)
        val n = opus.encode(pcm, 0, 320, out, 0, out.size)
        assertTrue(orch.ws!!.send(out.toByteString(0, n)))
    }

    private fun assertTtsPlayed() = assertTrue(played.poll(2, TimeUnit.SECONDS).let { it != null && it !== DoneChime.pcm })
    private fun assertChime() = assertSame(DoneChime.pcm, played.poll(2, TimeUnit.SECONDS))
    private fun assertNothingPlayed(ms: Long = 100) = assertNull(played.poll(ms, TimeUnit.MILLISECONDS))

    private fun phraseDone(req: String, ok: Boolean = true, text: String? = null) =
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":$ok,"text":${text?.let { "\"$it\"" }}}""")

    private fun declined(req: String, reason: String) =
        orch.send("""{"type":"live_declined","req_id":"$req","reason":"$reason"}""")

    /** Microfono del turno classico. */
    private val turnMic = LinkedBlockingQueue<String>()

    private fun triggerListen() = orch.send("""{"type":"trigger_listen"}""")

    /** trigger_listen > audio_start > ready: microfono del turno aperto. */
    private fun openTurnMic() {
        c.onLocalMicStart = { turnMic.add("on") }
        c.onLocalMicStop = { turnMic.add("off") }
        triggerListen()
        orch.next("audio_start")
        turnMic.clear()
        orch.send("""{"type":"ready"}""")
        assertEquals("on", turnMic.poll(3, TimeUnit.SECONDS))
        assertFalse("il turno classico non usa il mic della live", port.micOn)
    }

    /** Risposta a voce nel turno riaperto da trigger_listen. */
    private fun classicAnswer(): ByteArray {
        openTurnMic()
        val said = speak(40)
        orch.expectAudio(said)
        speechEnd()
        return said
    }

    private fun confirm(req: String, id: String = "c1", ttlS: Int = 20) =
        orch.send("""{"type":"phrase_confirm","req_id":"$req","id":"$id","text":"Apro la porta?","ttl_s":$ttlS}""")

    private fun confirmDone(req: String, outcome: String, id: String = "c1") =
        orch.send("""{"type":"phrase_confirm_done","req_id":"$req","id":"$id","outcome":"$outcome"}""")

    private fun expectCard(what: String) = assertEquals(what, cards.poll(3, TimeUnit.SECONDS))
    private fun assertNoCard(ms: Long = 100) = assertNull(cards.poll(ms, TimeUnit.MILLISECONDS))

    /** Fino alla card di conferma, dopo phrase_turn. Ritorna il req_id. */
    private fun requestUpToConfirm(ttlS: Int = 20): String {
        val (req, _) = requestUpToTurn()
        confirm(req, ttlS = ttlS)
        expectCard("card c1 Apro la porta? $ttlS")
        return req
    }

    private fun tapReply(answer: String = "yes", id: String = "c1") = c.sendConfirmReply(id, answer, "neural_band")

    /** La risposta a tocco è arrivata all'orchestrator, e nient'altro (né speaker_stop né audio_end). */
    private fun expectReply(req: String, answer: String = "yes") {
        val m = orch.inbound.poll(3, TimeUnit.SECONDS) as JSONObject
        assertEquals("phrase_confirm_reply", m.getString("type"))
        assertEquals(setOf("type", "req_id", "id", "answer", "source"), m.keys().asSequence().toSet())
        assertEquals(listOf(req, "c1", answer, "neural_band"), listOf("req_id", "id", "answer", "source").map { m.getString(it) })
        orch.assertSilent()
        assertEquals(HeadState.THINKING, c.state.value)
    }

    private fun startLive(
        req: String, replay: String? = null, origin: String = "tap", request: String? = null, port: Int = hubServer.localPort,
    ) = orch.send(
        """{"type":"live_session_start","backend":"hub","call_id":"$CALL","profile":"p","name":"n",""" +
            """"hub":{"host":"127.0.0.1","port":$port},"origin":"$origin","offer_extra":{"origin":"$origin","command":true""" +
            """${request?.let { ""","request":$it""" } ?: ""}},"req_id":"$req"${replay?.let { ""","replay":"$it"""" } ?: ""}}"""
    )

    private fun acceptHub(): HubPeer {
        hubServer.soTimeout = 3_000
        return HubPeer(hubServer.accept().also { it.soTimeout = 3_000 })
    }

    /** Offer dell'hub, poi [during] detto nell'handshake, accept: verifica `command` e audio all'hub. */
    private fun expectLive(command: Boolean, replayed: ByteArray, req: String, heardInHandshake: Boolean = true): JSONObject {
        val hub = acceptHub()
        val offer = hub.json()
        assertEquals("command", command, offer.getJSONObject("offer_extra").getBoolean("command"))
        awaitMic(heardInHandshake)
        val during = if (heardInHandshake) speak(5) else ByteArray(0)   // detto durante l'handshake: va sempre all'hub
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals(req, orch.next("live_session_active").getString("req_id"))
        val live = speak(3)
        val expected = replayed + during + live
        assertArrayEquals(expected, hub.audio(expected.size))
        assertEquals(HeadState.LISTENING, c.state.value)
        assertTrue(port.micOn)
        orch.assertSilent()   // in live niente frame all'orchestrator
        c.endLiveSession()
        assertEquals(EndReason.BUTTON, orch.next("live_session_end").getString("reason"))
        awaitState(HeadState.IDLE)
        assertFalse(port.micOn)
        return offer
    }

    // ── spenta, server vecchio ───────────────────────────────────────────────

    @Test fun spenta_liveStartIdentico_eMessaggiNuoviIgnorati() {
        build(quick = false)
        c.requestLive()
        val ls = orch.next("live_start")
        assertEquals(setOf("type", "req_id", "trigger", "via"), ls.keys().asSequence().toSet())
        val req = ls.getString("req_id")
        awaitMic(true)
        val said = speak(40)
        listen(req)
        orch.send("""{"type":"speech_end"}""")
        orch.send("""{"type":"phrase_turn","req_id":"$req"}""")
        confirm(req)
        phraseDone(req)
        orch.assertSilent()
        assertFalse(tapReply())
        assertNoCard()
        assertFalse(c.quickPending.value)
        assertEquals(HeadState.LISTENING, c.state.value)
        assertTrue(port.micOn)
        startLive(req, replay = "none")   // ignorato anche replay
        expectLive(command = true, replayed = said, req = req)
        assertNothingPlayed()
    }

    @Test fun serverVecchio_capsNelLiveStart_eGiroDiOggi() {
        build()
        c.requestLive()
        val ls = orch.next("live_start")
        assertEquals("""["phrase","confirm_tap"]""", ls.getJSONArray("caps").toString())
        awaitMic(true)
        val said = speak(40)
        orch.assertSilent()
        startLive(ls.getString("req_id"))
        expectLive(command = true, replayed = said, req = ls.getString("req_id"))
    }

    @Test fun microfonoOccupatoAlTap_nienteCaps_eGiroDiOggi() {
        build()
        port.micFree = false
        c.requestLive()
        val ls = orch.next("live_start")
        assertFalse("senza microfono la frase non arriverebbe", ls.has("caps"))
        startLive(ls.getString("req_id"))
        // il microfono si riprova all'accept
        expectLive(command = false, replayed = ByteArray(0), req = ls.getString("req_id"), heardInHandshake = false)
    }

    @Test fun serverVecchio_nessunaRisposta_classicoComeOggi() {
        build(answerTimeoutMs = 300)
        val req = request()
        assertTrue(c.quickPending.value)
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        orch.next("audio_start")
        assertFalse(port.micOn)
        assertFalse(c.quickPending.value)
    }

    @Test fun spenta_ilBufferSiFermaA8Secondi() {
        build(quick = false)
        val req = request()
        val said = speak(450)   // 9 s
        startLive(req)
        val hub = acceptHub()
        hub.json()
        awaitMic(true)
        speak(5)                // buffer pieno: come oggi si perde
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        orch.next("live_session_active")
        val expected = said.copyOf(640 * 400) + speak(3)
        assertArrayEquals(expected, hub.audio(expected.size))
    }

    // ── ascolto e audio ──────────────────────────────────────────────────────

    @Test fun silenzio_poiLive_tuttoAllHub() {
        build()
        val req = request()
        val zeros = ByteArray(640 * 10)
        repeat(10) { c.feedMicFrame(ByteArray(640)) }
        listen(req)
        val noise = ByteArrayOutputStream()
        repeat(10) { voice(30).also { f -> noise.write(f); c.feedMicFrame(f) } }
        orch.expectAudio(noise.toByteArray())
        startLive(req, replay = "all")   // nessuna voce: niente speech_end
        expectLive(command = false, replayed = zeros + noise.toByteArray(), req = req)
        assertNothingPlayed()
    }

    @Test fun nonDomotica_replayNone_allHubLaRichiestaESoloLAudioDopo() {
        build()
        val req = request()
        listen(req)
        orch.expectAudio(speak(40))
        speechEnd()
        val after = speak(6)
        orch.assertSilent()
        startLive(req, replay = "none", request = """{"testo":"che ore sono","esito":"non_domotica"}""")
        val offer = expectLive(command = false, replayed = after, req = req)
        val r = offer.getJSONObject("offer_extra").getJSONObject("request")
        assertEquals("che ore sono", r.getString("testo"))
        assertEquals("non_domotica", r.getString("esito"))
        assertEquals("tap", offer.getJSONObject("offer_extra").getString("via"))
    }

    @Test fun replayAssenteOSconosciuto_senzaPhraseTurn_tutto() {
        for (replay in listOf(null, "boh")) {
            if (replay == null) build()
            val req = request()
            listen(req)
            val said = speak(40)
            orch.expectAudio(said)
            speechEnd()
            startLive(req, replay)
            expectLive(command = true, replayed = said, req = req)
        }
    }

    @Test fun ascolto_primaIlBufferPoiIlVivo_nienteDopoSpeechEnd() {
        build()
        val req = request()
        val before = speak(15)
        orch.assertSilent(150)   // niente frame prima di live_listen
        listen(req)
        orch.expectAudio(before)
        assertEquals(HeadState.LISTENING, c.state.value)
        listen(req)              // doppione: niente di ripetuto
        orch.expectAudio(speak(40))
        speechEnd()
        speak(5)
        listen(req)              // doppione dopo la fine della frase: non riapre l'ascolto
        speak(5)
        orch.assertSilent()
        assertEquals(HeadState.THINKING, c.state.value)
    }

    @Test fun ordineDeiFrame_conIlMicrofonoCheContinuaDuranteLoSvuotamento() {
        build()
        val req = request()
        val all = ByteArrayOutputStream()
        all.write(speak(400))
        val mic = Thread { repeat(600) { all.write(speak(1)); if (it % 20 == 0) Thread.sleep(1) } }
        mic.start()
        listen(req)
        mic.join()
        orch.expectAudio(all.toByteArray())
        orch.assertSilent()
    }

    @Test fun bufferPieno_iFrameDalVivoArrivano_eLoHandshakeCiSta() {
        build()
        val req = request()
        val before = speak(1_010)   // 20,2 s: il tetto è 20
        listen(req)
        orch.expectAudio(before.copyOfRange(640 * 10, before.size))
        orch.expectAudio(speak(10))
        speechEnd()
        val after = speak(8)
        startLive(req, replay = "none")
        expectLive(command = false, replayed = after, req = req)
    }

    // ── zeri in testa ────────────────────────────────────────────────────────

    @Test fun zeriInTesta_nonPartonoFinoAlPrimoFrameNonNullo() {
        build()
        val req = request()
        repeat(8) { c.feedMicFrame(ByteArray(640)) }
        listen(req)
        repeat(8) { c.feedMicFrame(ByteArray(640)) }
        orch.assertSilent()
        val said = speak(10)
        orch.expectAudio(said)
        c.feedMicFrame(ByteArray(640))   // dopo il primo non nullo passa tutto
        orch.expectAudio(ByteArray(640))
        startLive(req, replay = "all")   // all'hub resta tutto il buffer, zeri compresi
        expectLive(command = false, replayed = ByteArray(640 * 16) + said + ByteArray(640), req = req)
    }

    @Test fun zeriInTesta_dopoUnSecondoEMezzoPassanoTutti() {
        build()
        listen(request())
        awaitState(HeadState.LISTENING)
        c.feedMicFrame(ByteArray(640))
        orch.assertSilent(1_000)
        c.feedMicFrame(ByteArray(640))
        orch.assertSilent(600)
        c.feedMicFrame(ByteArray(640))
        orch.expectAudio(ByteArray(640))
        orch.assertSilent()
    }

    // ── timer ────────────────────────────────────────────────────────────────

    @Test fun ascoltoScaduto_maxMsPiuMargine_ilDoppioneRinnova() {
        build(listenMarginMs = 300)
        val req = request()
        listen(req, maxMs = 1)   // al meno 1 s
        orch.assertSilent(900)
        listen(req, maxMs = 1_000)
        orch.assertSilent(1_000)   // il primo timer sarebbe scaduto
        assertEquals(HeadState.LISTENING, c.state.value)
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        awaitState(HeadState.ERROR)
        assertEquals("Jarvis non ha risposto. Riprova.", c.statusMessage.value)
        assertFalse(port.micOn)
        speak(3)
        orch.assertSilent()        // niente turno classico
    }

    @Test fun speechEnd_ilTimerRiparteDallaDecisione() {
        build(listenMarginMs = 0, decisionMs = 1_500)
        val req = request()
        listen(req, maxMs = 1_000)
        orch.expectAudio(speak(5))
        speechEnd()
        orch.assertSilent(1_200)   // quello dell'ascolto sarebbe scaduto
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        awaitState(HeadState.ERROR)
        assertFalse(port.micOn)
    }

    @Test fun maxMs_tra1E30Secondi() {
        fun ms(json: String) = JarvisController.listenMs(JSONObject(json))
        assertEquals(1_000L, ms("""{"max_ms":1}"""))
        assertEquals(12_000L, ms("""{"max_ms":12000}"""))
        assertEquals(30_000L, ms("""{"max_ms":55000}"""))
        assertEquals(30_000L, ms("{}"))
    }

    @Test fun rinnoviFitti_maiDueRichiesteAnnullate() {
        build(listenMarginMs = 0)
        val req = request()
        repeat(200) { listen(req, maxMs = 1_000) }
        orch.assertSilent(700)
        orch.next("live_cancel")
        orch.assertSilent(500)
    }

    @Test fun parteConservata_scade() {
        build(holdMs = 500)
        val req = requestUpToConfirm()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        expectCard("via c1 cancelled")
        awaitState(HeadState.IDLE)
        startLive(req, origin = "phrase")
        orch.assertSilent()
        assertFalse(port.micOn)
    }

    // ── phrase_done ──────────────────────────────────────────────────────────

    @Test fun phraseDone_inAscolto_ilSuonoAspettaLaRottaDelMicrofono() {
        build()
        val req = request()
        listen(req)
        phraseDone(req, text = "Luce accesa")
        awaitState(HeadState.IDLE)
        assertFalse(port.micOn)
        assertEquals("Luce accesa", c.history.value.last().jarvis)
        assertNothingPlayed(400)
        assertChime()

        // Nell'attesa parte altro: il suono non ci va sopra
        val req2 = request()
        listen(req2)
        phraseDone(req2)
        awaitState(HeadState.IDLE)
        assertEquals("Fatto", c.history.value.last().jarvis)
        request()
        assertNothingPlayed(1_200)
    }

    @Test fun phraseDone_fallito_restaComeRisposta() {
        build()
        val req = request()
        listen(req)
        phraseDone(req, ok = false)
        awaitState(HeadState.IDLE)   // un ERROR a riposo la lente lo nasconde
        assertEquals("Non riuscito", c.history.value.last().jarvis)
        assertFalse(port.micOn)
        assertNothingPlayed(1_000)
        orch.assertSilent()
    }

    @Test fun phraseTurn_senzaTts_suonoAllaFine() {
        build()
        val (req, _) = requestUpToTurn()
        orch.send("""{"type":"transcript","text":"accendi"}""")
        phraseDone(req)
        awaitState(HeadState.IDLE)
        assertEquals(DialogTurn("accendi", "Fatto", c.history.value.last().ts), c.history.value.last())
        assertChime()
        orch.assertSilent()
    }

    @Test fun phraseDone_colMicrofonoSpentoDaTempo_suonoSubito() {
        build()
        val (req, _) = requestUpToTurn()
        Thread.sleep(900)            // la casa esegue, intanto la rotta si è chiusa
        phraseDone(req)
        assertSame(DoneChime.pcm, played.poll(400, TimeUnit.MILLISECONDS))
    }

    @Test fun tts_subitoDopoPhraseTurn_aspettaLaRottaEPoiSiSenteTutto() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        repeat(3) { ttsFrame() }
        phraseDone(req)
        assertNothingPlayed(400)
        repeat(3) { assertTtsPlayed() }
        awaitState(HeadState.IDLE)
        assertNothingPlayed(1_000)   // ha parlato: niente suono
    }

    @Test fun tts_nellAttesaDellaRotta_ilTapEIlToccoLoFermano() {
        build()
        requestUpToTurn()
        tts()
        ttsFrame()
        Thread.sleep(150)            // il frame è già nell'attesa
        c.onTap()
        orch.next("live_cancel")
        assertNothingPlayed(1_000)
        assertEquals(HeadState.IDLE, c.state.value)

        requestUpToConfirm()
        tts()
        ttsFrame()
        Thread.sleep(150)
        assertTrue(tapReply())
        assertNothingPlayed(1_000)
        assertEquals(HeadState.THINKING, c.state.value)
    }

    @Test fun phraseDone_mentreIlTtsSuona_aRiposoSubitoESenzaTroncarlo() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        orch.send("""{"type":"response","text":"Ok, alzo la tenda"}""")
        ttsFrame()
        assertTtsPlayed()
        phraseDone(req)
        awaitState(HeadState.IDLE)   // tts_done può non arrivare
        ttsFrame()
        assertTtsPlayed()            // la coda del TTS si sente
        orch.send("""{"type":"tts_done"}""")
        assertNothingPlayed(1_000)   // niente suono
        assertEquals(HeadState.IDLE, c.state.value)
        assertEquals("Ok, alzo la tenda", c.history.value.last().jarvis)
        orch.assertSilent()
    }

    @Test fun phraseDone_dopoTtsDone_nienteSuono() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        orch.send("""{"type":"response","text":"Ci provo"}""")
        ttsDone()                    // da solo non chiude la richiesta
        phraseDone(req, ok = false, text = "La tenda non risponde")
        await("esito nello storico") { c.history.value.last().jarvis == "La tenda non risponde" }
        assertEquals(HeadState.IDLE, c.state.value)
        assertNothingPlayed(1_000)
        orch.assertSilent()
    }

    @Test fun esitoSenzaTrascrizione_nonSiAttaccaAUnTurnoVecchio() {
        build()
        c.ask()
        orch.next("audio_start")
        orch.send("""{"type":"transcript","text":"domanda interrotta"}""")
        ttsDone()
        val req = request()
        listen(req)
        phraseDone(req)
        await("esito nello storico") { c.history.value.size == 2 }
        assertNull(c.history.value.first().jarvis)
        assertEquals("Fatto", c.history.value.last().jarvis)
    }

    @Test fun ripeti_ilComandoRiuscitoSuonaAncheSePrimaHaParlato() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        orch.send("""{"type":"response","text":"Puoi ripetere?"}""")
        classicAnswer()
        phraseDone(req)
        awaitState(HeadState.IDLE)
        assertChime()
        assertEquals("Fatto", c.history.value.last().jarvis)
    }

    // ── conferma ─────────────────────────────────────────────────────────────

    @Test fun conferma_aVoce() {
        build()
        val req = requestUpToConfirm()
        tts()
        ttsFrame()
        assertTtsPlayed()
        classicAnswer()
        confirmDone(req, "yes")
        expectCard("via c1 yes")
        assertFalse("già risposto a voce", tapReply())
        phraseDone(req)
        awaitState(HeadState.IDLE)
        assertChime()
        orch.assertSilent()
        assertNoCard()
    }

    @Test fun conferma_colToccoDuranteLaDomanda() {
        build()
        val req = requestUpToConfirm()
        tts()
        orch.send("""{"type":"response","text":"Apro la porta, confermi?"}""")
        ttsFrame()
        assertTtsPlayed()
        assertTrue(tapReply())
        expectReply(req)
        // il resto della domanda, partito prima della risposta: zitto e senza effetti
        ttsFrame()
        orch.send("""{"type":"tts_done"}""")
        triggerListen()
        orch.assertSilent(1_000)
        assertEquals(HeadState.THINKING, c.state.value)
        confirmDone(req, "yes")
        expectCard("via c1 yes")
        ttsFrame()
        assertNothingPlayed()
        phraseDone(req)
        awaitState(HeadState.IDLE)
        assertChime()
        assertEquals("Fatto", c.history.value.last().jarvis)
    }

    @Test fun conferma_colToccoPrimaDellaDomanda_poiLEsitoAVoceSiSente() {
        build()
        val req = requestUpToConfirm()
        assertTrue(tapReply("no"))
        expectReply(req, "no")
        orch.send("""{"type":"tts_start"}""")   // la domanda era già in viaggio
        ttsFrame()
        assertNothingPlayed(200)
        assertEquals(HeadState.THINKING, c.state.value)
        confirmDone(req, "no")
        expectCard("via c1 no")
        tts()
        ttsFrame()
        assertTtsPlayed()
        phraseDone(req, ok = false, text = "Ok, annullato.")
        awaitState(HeadState.IDLE)
        assertEquals("Ok, annullato.", c.history.value.last().jarvis)
        ttsDone()
        assertNothingPlayed(1_000)
    }

    @Test fun conferma_colToccoAMicrofonoAperto() {
        build()
        val req = requestUpToConfirm()
        tts()
        openTurnMic()
        orch.expectAudio(speak(5))
        assertTrue(tapReply())
        assertEquals("off", turnMic.poll())
        speak(5)                 // niente più frame, né audio_end o speaker_stop
        expectReply(req)
        orch.send("""{"type":"tts_done"}""")   // il server chiude il suo ascolto
        orch.assertSilent()
        assertEquals(HeadState.THINKING, c.state.value)
        confirmDone(req, "yes")
        phraseDone(req)
        awaitState(HeadState.IDLE)
        assertChime()
    }

    @Test fun conferma_colToccoConReadyInViaggio() {
        build()
        val req = requestUpToConfirm()
        tts()
        c.onLocalMicStart = { turnMic.add("on") }
        triggerListen()
        orch.next("audio_start")
        assertTrue(tapReply())
        expectReply(req)
        orch.send("""{"type":"ready"}""")
        speak(3)
        orch.assertSilent()
        assertTrue(turnMic.isEmpty())
        assertEquals(HeadState.THINKING, c.state.value)
    }

    @Test fun conferma_colToccoConTriggerListenInAttesa() {
        build()
        val req = requestUpToConfirm()
        tts()
        triggerListen()
        Thread.sleep(300)
        assertTrue(tapReply())
        confirmDone(req, "yes")   // anche se done arriva prima degli 800 ms
        expectReply(req)
        orch.assertSilent(1_000)
        assertEquals(HeadState.THINKING, c.state.value)
        // chiusa la conferma il giro può riaprire il microfono
        triggerListen()
        orch.next("audio_start")
    }

    @Test fun conferma_primaDiPhraseTurn() {
        build()
        val req = request()
        listen(req)
        orch.expectAudio(speak(5))
        speechEnd()
        confirm(req)
        expectCard("card c1 Apro la porta? 20")
        phraseTurn(req)
        assertNoCard()            // phrase_turn non la toglie
        assertTrue(tapReply())
        expectReply(req)
    }

    @Test fun conferma_unaRispostaSolaPerId_eIdVecchio() {
        build()
        val req = requestUpToConfirm()
        assertFalse(tapReply(id = "c0"))
        assertTrue(tapReply())
        assertFalse(tapReply())
        expectReply(req)
        confirm(req)              // sollecito già in viaggio: la card non torna
        assertNoCard()
        assertFalse(tapReply())
        confirmDone(req, "yes")
        expectCard("via c1 yes")
        // una domanda nuova sostituisce la vecchia
        confirm(req, id = "c2")
        expectCard("card c2 Apro la porta? 20")
        confirmDone(req, "expired", id = "c1")
        assertNoCard()
        assertFalse(tapReply(id = "c1"))
        assertTrue(tapReply(id = "c2"))
        assertEquals("c2", orch.next("phrase_confirm_reply").getString("id"))
    }

    @Test fun conferma_scadeEIlSollecitoRinnova() {
        build()
        val req = requestUpToConfirm(ttlS = 1)
        Thread.sleep(1_100)
        assertFalse(tapReply())
        orch.assertSilent()
        confirm(req, ttlS = 5)
        expectCard("card c1 Apro la porta? 5")
        assertTrue(tapReply())
        expectReply(req)
    }

    @Test fun conferma_scadutaPerIlServer_aRiposo() {
        build()
        val req = requestUpToConfirm()
        confirmDone(req, "expired")
        expectCard("via c1 expired")
        assertFalse(tapReply())
        declined(req, "voice_gate")
        awaitState(HeadState.IDLE)
        orch.assertSilent()
    }

    @Test fun conferma_laFineDellaRichiestaTogliePerSempreLaCard() {
        build()
        val ends = listOf<(String) -> Unit>(
            { phraseDone(it); awaitState(HeadState.IDLE) },
            { declined(it, "voice_gate"); awaitState(HeadState.IDLE) },
            { c.onTap(); orch.next("live_cancel"); awaitState(HeadState.IDLE) },
            { startLive(it, "none", origin = "phrase"); expectLive(command = false, replayed = ByteArray(0), req = it) },
        )
        for (end in ends) {
            val req = requestUpToConfirm()
            end(req)
            expectCard("via c1 cancelled")
            assertFalse(tapReply())
            confirm(req)
            assertNoCard()
            orch.assertSilent()
        }
    }

    // ── live dopo phrase_turn ────────────────────────────────────────────────

    @Test fun liveDopoPhraseTurn_colMicrofonoDelTurnoAperto() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        openTurnMic()
        orch.expectAudio(speak(10))
        speechEnd()
        assertEquals("off", turnMic.poll(1, TimeUnit.SECONDS))
        startLive(req, "none", origin = "phrase")
        expectLive(command = false, replayed = ByteArray(0), req = req)
    }

    @Test fun liveDopoPhraseTurn_laFrasePrecedenteNonVaAllHub() {
        for (replay in listOf("none", null, "boh")) {
            if (replay == "none") build()
            val req = request()
            listen(req)
            orch.expectAudio(speak(40))
            speechEnd()
            speak(5)                 // prima di phrase_turn: il turno classico ha già chiuso la frase
            phraseTurn(req)
            startLive(req, replay, origin = "phrase", request = """{"testo":"apri","esito":"fallito","motivo":"spenta"}""")
            val offer = expectLive(command = false, replayed = ByteArray(0), req = req)
            assertEquals("spenta", offer.getJSONObject("offer_extra").getJSONObject("request").getString("motivo"))
        }
    }

    @Test fun liveDopoIlTts_aspettaLaCodaDellaVoce() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        ttsFrame()
        assertTtsPlayed()
        startLive(req, "none", origin = "phrase")
        Thread.sleep(400)
        assertFalse(port.micOn)
        expectLive(command = false, replayed = ByteArray(0), req = req)

        val (req2, _) = requestUpToTurn()
        tts()
        ttsDone()
        startLive(req2, "none", origin = "phrase")
        awaitState(HeadState.THINKING)
        c.onTap()                // nell'attesa: niente live
        assertEquals(req2, orch.next("live_cancel").getString("req_id"))
        orch.assertSilent(1_000)
        assertFalse(port.micOn)
        assertEquals(HeadState.IDLE, c.state.value)
    }

    @Test fun liveDopoPhraseTurn_hubCheRifiuta_loDiceLOrchestrator() {
        build()
        val (req, _) = requestUpToTurn()
        startLive(req, "none", origin = "phrase")
        val hub = acceptHub()
        hub.json()
        hub.send("""{"type":"rejected","call_id":"$CALL","reason":"busy"}""")
        val end = orch.next("live_session_end")
        assertEquals(EndReason.HUB_REJECTED, end.getString("reason"))
        awaitState(HeadState.THINKING)   // come "avvia una sessione live": aspetta l'orchestrator
        await("mic spento") { !port.micOn }
        tts()
        ttsDone()
        orch.assertSilent()              // nessun turno classico
    }

    @Test fun liveDopoPhraseTurn_messaggioInutilizzabile_comeLeLiveDellOrchestrator() {
        build()
        val (req, _) = requestUpToTurn()
        startLive(req, "none", origin = "phrase", port = 0)
        assertEquals(EndReason.HUB_UNREACHABLE, orch.next("live_session_end").getString("reason"))
        awaitState(HeadState.THINKING)
        assertFalse(port.micOn)
        phraseDone(req)                  // la richiesta è chiusa
        assertNothingPlayed(1_000)
        orch.assertSilent()
    }

    // ── live_declined ────────────────────────────────────────────────────────

    @Test fun declined_inAscolto_comeOggi() {
        build()
        val req = request()
        listen(req)
        awaitState(HeadState.LISTENING)
        declined(req, "voice_gate")
        awaitState(HeadState.IDLE)
        assertFalse(port.micOn)
        orch.assertSilent()
        val req2 = request()
        listen(req2)
        orch.expectAudio(speak(5))
        speechEnd()
        declined(req2, "busy")
        orch.next("audio_start")
        assertFalse(port.micOn)
    }

    @Test fun declined_dopoPhraseTurn_aRiposoInSilenzio() {
        build()
        for (reason in listOf("voice_gate", "busy")) {
            val (req, _) = requestUpToTurn()
            declined(req, reason)
            awaitState(HeadState.IDLE)
            phraseDone(req)   // la richiesta è chiusa
            assertNothingPlayed(1_000)
            orch.assertSilent()
        }
        // col microfono del turno aperto (nessuna ripetizione)
        val (req, _) = requestUpToTurn()
        openTurnMic()
        orch.expectAudio(speak(5))
        declined(req, "voice_gate")
        awaitState(HeadState.IDLE)
        assertEquals("off", turnMic.poll(1, TimeUnit.SECONDS))
        speak(3)
        orch.assertSilent()
    }

    // ── tap in ogni fase ─────────────────────────────────────────────────────

    @Test fun tap_primaDellAscolto_inAscolto_eDopoSpeechEnd() {
        build()
        for (phase in 0..2) {
            val req = request()
            if (phase > 0) { listen(req); orch.expectAudio(speak(5)) }
            if (phase > 1) speechEnd()
            assertTrue(c.quickPending.value)
            c.onTap()
            assertEquals(req, orch.next("live_cancel").getString("req_id"))
            awaitState(HeadState.IDLE)
            assertFalse(c.quickPending.value)
            assertFalse(port.micOn)
            speak(3)
            // esiti tardivi della richiesta annullata
            phraseDone(req)
            listen(req)
            startLive(req)
            orch.assertSilent()
            assertEquals(HeadState.IDLE, c.state.value)
            assertNothingPlayed()
        }
    }

    @Test fun tap_dopoPhraseTurn_fermaIlTurnoEAnnulla() {
        build()
        for (speaking in listOf(false, true)) {
            val (req, _) = requestUpToTurn()
            if (speaking) tts()
            c.onTap()
            orch.next("speaker_stop")
            assertEquals(req, orch.next("live_cancel").getString("req_id"))
            awaitState(HeadState.IDLE)
            phraseDone(req)
            orch.assertSilent()
            assertNothingPlayed()
        }
    }

    @Test fun tap_colTriggerListenInViaggio_ilMicrofonoNonSiRiapre() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        c.onTap()
        orch.next("speaker_stop")
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        triggerListen()                        // partito prima che il server leggesse lo stop
        orch.assertSilent(1_200)
        assertEquals(HeadState.IDLE, c.state.value)
        orch.send("""{"type":"tts_done"}""")   // risposta a speaker_stop: da qui valgono di nuovo
        triggerListen()
        orch.next("audio_start")
    }

    @Test fun tap_mentreLaLiveRiprendeLaRichiesta_annullaLaLive() {
        build()
        val (req, _) = requestUpToTurn()
        var first = true
        // Chiamato da bargeStop, che ha già visto "nessuna richiesta": qui la live la riprende
        c.onLocalMicStop = {
            if (first) {
                first = false
                startLive(req, "none", origin = "phrase")
                acceptHub().json()
                awaitMic(true)
            }
        }
        c.onTap()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        awaitState(HeadState.IDLE)
        assertFalse(port.micOn)
        assertFalse(c.liveHub.value)
    }

    @Test fun tap_nelTurnoRiaperto_chiudeLAscoltoETieneLaRichiesta() {
        build()
        val (req, _) = requestUpToTurn()
        openTurnMic()
        c.onTap()
        orch.next("audio_flush")
        phraseDone(req)
        awaitState(HeadState.IDLE)
        assertChime()
    }

    @Test fun tap_aRiposoConLEsitoInAttesa_richiestaNuova() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        ttsDone()
        c.requestLive()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        val req2 = orch.next("live_start").getString("req_id")
        awaitMic(true)
        phraseDone(req)   // della vecchia
        orch.assertSilent()
        assertEquals(HeadState.LISTENING, c.state.value)
        listen(req2)
        orch.expectAudio(speak(5))
    }

    @Test fun tap_nellaCodaDelTrigger_ilTurnoClassicoNonParte() {
        build()
        requestUpToTurn()
        tts()
        ttsDone()
        triggerListen()
        Thread.sleep(200)
        c.requestLive()
        orch.next("live_cancel")
        orch.next("live_start")
        orch.assertSilent(1_000)
        assertTrue(port.micOn)
    }

    @Test fun tap_duranteLHandshakeDopoPhraseTurn() {
        build()
        val (req, _) = requestUpToTurn()
        startLive(req, "none", origin = "phrase")
        acceptHub().json()
        awaitMic(true)
        c.onTap()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        awaitState(HeadState.IDLE)
        await("mic spento") { !port.micOn }
        orch.assertSilent()
    }

    @Test fun chiudi_aRiposoConLEsitoInAttesa_nienteLive() {
        build()
        for (close in listOf(c::endLiveSession, c::dropQuickCommand)) {
            val (req, _) = requestUpToTurn()
            tts()
            ttsDone()
            close()
            assertEquals(req, orch.next("live_cancel").getString("req_id"))
            startLive(req, "none", origin = "phrase")
            orch.assertSilent()
            assertFalse(port.micOn)
            assertEquals(HeadState.IDLE, c.state.value)
        }
    }

    @Test fun dropQuickCommand_nonToccaUnaRichiestaNormale() {
        build(quick = false)
        c.dropQuickCommand()
        request()
        c.dropQuickCommand()
        orch.assertSilent()
        assertTrue(port.micOn)
        assertEquals(HeadState.LISTENING, c.state.value)
    }

    // ── req_id sbagliato, WS caduta ──────────────────────────────────────────

    @Test fun reqIdSbagliato_ignorato() {
        build()
        val req = request()
        val before = speak(5)
        fun wrong() {
            listen("altro")
            orch.send("""{"type":"phrase_turn","req_id":"altro"}""")
            phraseDone("altro")
            orch.send("""{"type":"phrase_done","ok":true}""")
            declined("altro", "busy")
            confirm("altro")
            startLive("altro")
            orch.assertSilent()
            assertNothingPlayed()
            assertNoCard()
        }
        wrong()
        assertTrue(port.micOn)
        listen(req)
        orch.expectAudio(before)
        wrong()
        assertEquals(HeadState.LISTENING, c.state.value)
        speechEnd()
        phraseTurn(req)
        confirm(req)
        expectCard("card c1 Apro la porta? 20")
        confirmDone("altro", "yes")
        wrong()
        assertEquals(HeadState.THINKING, c.state.value)
        phraseDone(req)
        awaitState(HeadState.IDLE)
    }

    private fun wsLost(reach: () -> String) {
        build()
        val req = reach()
        server.shutdown()   // chiude i socket di colpo
        awaitState(HeadState.ERROR)
        await("mic spento") { !port.micOn }
        speak(3)
        assertFalse(tapReply())
        // alla connessione dopo l'orchestrator sa che la richiesta vecchia non vale più
        orch.inbound.clear()
        server = MockWebServer()
        startServer()
        c.requestLive()
        orch.next("hello")
        val seen = listOf(orch.inbound.poll(3, TimeUnit.SECONDS), orch.inbound.poll(3, TimeUnit.SECONDS)).map { it as JSONObject }
        assertEquals(setOf("live_cancel", "live_start"), seen.map { it.getString("type") }.toSet())
        assertEquals(req, seen.first { it.getString("type") == "live_cancel" }.getString("req_id"))
        orch.assertSilent()
    }

    @Test fun wsCaduta_primaDellAscolto() = wsLost { request() }
    @Test fun wsCaduta_inAscolto() = wsLost { request().also { listen(it); orch.expectAudio(speak(5)) } }
    @Test fun wsCaduta_dopoSpeechEnd() = wsLost { request().also { listen(it); awaitState(HeadState.LISTENING); orch.expectAudio(speak(5)); speechEnd() } }
    @Test fun wsCaduta_dopoPhraseTurn() = wsLost { requestUpToTurn().first }
    @Test fun wsCaduta_nellaConferma() {
        wsLost { requestUpToConfirm() }
        expectCard("via c1 cancelled")
    }
    @Test fun wsCaduta_nellHandshakeDopoPhraseTurn() = wsLost {
        requestUpToTurn().first.also { startLive(it, "none", origin = "phrase"); acceptHub().json(); awaitMic(true) }
    }

    private companion object {
        const val CALL = "ab12cd34"
    }
}
