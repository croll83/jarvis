package com.jarvis.voice.mobile.ws

import com.jarvis.voice.mobile.config.ControllerConfig
import com.jarvis.voice.mobile.live.LiveAudioPort
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.audio.DoneChime
import com.jarvis.voice.shared.hub.HubIpc
import com.jarvis.voice.shared.protocol.EndReason
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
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
 * Comandi veloci prima della live (DESIGN-comandi-veloci.md) contro un orchestrator finto (WS vera)
 * e un hub finto. L'orchestrator tiene testi e frame binari in una coda sola: conta l'ordine.
 */
class JarvisControllerQuickCommandTest {

    private var server = MockWebServer()
    private val cfg = Cfg()
    private val hubServer = ServerSocket(0)
    private val orch = FakeOrchestrator()
    private val port = FakePort()
    private val played = LinkedBlockingQueue<ShortArray>()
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
        override fun capture(): Boolean { micOn = true; calls.add("capture"); return true }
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
        totalListenMs: Long = 60_000,
        holdMs: Long = 90_000,
    ) {
        startServer()
        c = JarvisController(
            cfg,
            hubClientFactory = { spec, offer, l ->
                JarvisController.defaultHubClient(spec, offer, l, connectTimeoutMs = 2_000, acceptTimeoutMs = 2_500, endGraceMs = 300)
            },
            liveAnswerTimeoutMs = answerTimeoutMs,
            commandWindowMs = 200,
            totalListenMs = totalListenMs,
            holdMs = holdMs,
        ).also {
            it.liveAudio = port
            it.remoteTtsWriter = { pcm -> played.add(pcm) }   // niente AudioTrack nei test JVM
            it.quickCommands = { quick }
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

    private fun listen(req: String, maxMs: Long = 10_000, retry: Boolean = false) =
        orch.send("""{"type":"live_listen","req_id":"$req","max_ms":$maxMs,"retry":$retry}""")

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

    /** Riprova classica: trigger_listen, audio_start, ready, frase, speech_end. */
    private fun classicRetry(): ByteArray {
        val mic = LinkedBlockingQueue<String>()
        c.onLocalMicStart = { mic.add("on") }
        orch.send("""{"type":"trigger_listen"}""")
        orch.next("audio_start")
        orch.send("""{"type":"ready"}""")
        assertEquals("on", mic.poll(3, TimeUnit.SECONDS))
        val said = speak(40)
        orch.expectAudio(said)
        speechEnd()
        return said
    }

    private fun startLive(req: String, replay: String? = null) = orch.send(
        """{"type":"live_session_start","backend":"hub","call_id":"$CALL","profile":"p","name":"n",""" +
            """"hub":{"host":"127.0.0.1","port":${hubServer.localPort}},"origin":"tap",""" +
            """"offer_extra":{"origin":"tap","command":true},"req_id":"$req"${replay?.let { ""","replay":"$it"""" } ?: ""}}"""
    )

    private fun acceptHub(): HubPeer {
        hubServer.soTimeout = 3_000
        return HubPeer(hubServer.accept().also { it.soTimeout = 3_000 })
    }

    /** Offer dell'hub, poi [during] detto nell'handshake, accept: verifica `command` e audio all'hub. */
    private fun expectLive(command: Boolean, replayed: ByteArray, req: String) {
        val hub = acceptHub()
        assertEquals("command", command, hub.json().getJSONObject("offer_extra").getBoolean("command"))
        awaitMic(true)
        val during = speak(5)   // detto durante l'handshake: va sempre all'hub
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
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
        orch.assertSilent()
        assertEquals(HeadState.LISTENING, c.state.value)
        assertTrue(port.micOn)
        startLive(req, replay = "none")   // ignorato anche replay
        expectLive(command = true, replayed = said, req = req)
        assertTrue(played.isEmpty())
    }

    @Test fun serverVecchio_capsNelLiveStart_eGiroDiOggi() {
        build()
        c.requestLive()
        val ls = orch.next("live_start")
        assertEquals("""["phrase"]""", ls.getJSONArray("caps").toString())
        awaitMic(true)
        val said = speak(40)
        orch.assertSilent()
        startLive(ls.getString("req_id"))
        expectLive(command = true, replayed = said, req = ls.getString("req_id"))
    }

    @Test fun serverVecchio_nessunaRisposta_classicoComeOggi() {
        build(answerTimeoutMs = 300)
        val req = request()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        orch.next("audio_start")
        assertFalse(port.micOn)
    }

    // ── ascolto ──────────────────────────────────────────────────────────────

    @Test fun silenzio_poiLive_tuttoAllHub() {
        build()
        val req = request()
        val before = ByteArray(640 * 10)
        repeat(10) { c.feedMicFrame(ByteArray(640)) }
        listen(req)
        orch.expectAudio(before)
        startLive(req, replay = "all")
        expectLive(command = false, replayed = before, req = req)
        assertTrue(played.isEmpty())
    }

    @Test fun comandoEseguito_bufferPoiVivo_suonoETesto() {
        build()
        val req = request()
        val before = speak(15)
        orch.assertSilent(150)   // niente frame prima di live_listen
        listen(req)
        orch.expectAudio(before)
        assertEquals(HeadState.LISTENING, c.state.value)
        orch.expectAudio(speak(40))
        speechEnd()
        speak(5)                 // dopo speech_end niente frame
        orch.assertSilent()
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true,"text":"Luce accesa"}""")
        awaitState(HeadState.IDLE)
        assertSame(DoneChime.pcm, played.poll(1, TimeUnit.SECONDS))
        assertEquals("Luce accesa", c.history.value.last().jarvis)
        assertFalse(port.micOn)
        speak(3)
        orch.assertSilent()      // niente turno classico, live_cancel o frame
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

    @Test fun bufferPieno_iFrameDalVivoArrivanoComunque() {
        build()
        val req = request()
        val before = speak(1_010)   // 20,2 s: il tetto è 20
        listen(req)
        orch.expectAudio(before.copyOf(640 * 1_000))
        orch.expectAudio(speak(10))
        listen(req)                 // rinnovo: niente di ripetuto
        orch.expectAudio(speak(10))
        orch.assertSilent()
    }

    @Test fun pausaAMetaFrase_ilRinnovoRiprendeDalCursore() {
        build()
        val req = request()
        val before = speak(40)
        listen(req)
        orch.expectAudio(before)
        speechEnd()
        val pause = speak(8)
        orch.assertSilent()
        listen(req)
        orch.expectAudio(pause)
        awaitState(HeadState.LISTENING)
        val rest = speak(6)
        orch.expectAudio(rest)
        // la stessa frase: "last" la comprende tutta
        startLive(req, replay = "last")
        expectLive(command = true, replayed = before + pause + rest, req = req)
    }

    // ── timer ────────────────────────────────────────────────────────────────

    @Test fun rinnovoDelTimer_poiScadenza_annullaSenzaClassico() {
        build()
        val req = request()
        listen(req, maxMs = 1_000)
        Thread.sleep(700)
        listen(req, maxMs = 1_000)
        orch.assertSilent(700)   // il primo timer sarebbe scaduto
        assertEquals(HeadState.LISTENING, c.state.value)
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        awaitState(HeadState.ERROR)
        assertEquals("Jarvis non ha risposto. Riprova.", c.statusMessage.value)
        assertFalse(port.micOn)
        speak(3)
        orch.assertSilent()
    }

    @Test fun maxMsTroppoCorto_eTettoDeiRinnovi() {
        build(totalListenMs = 1_500)
        val req = request()
        val t0 = System.currentTimeMillis()
        listen(req, maxMs = 1)   // al meno 1 s
        orch.assertSilent(700)
        listen(req, maxMs = 30_000)
        orch.next("live_cancel")
        assertTrue("tetto dei rinnovi", System.currentTimeMillis() - t0 in 1_300..2_500)
        awaitState(HeadState.ERROR)
    }

    @Test fun rinnoviFitti_maiDueRichiesteAnnullate() {
        build()
        val req = request()
        repeat(200) { listen(req, maxMs = 1_000) }
        orch.assertSilent(700)
        orch.next("live_cancel")
        orch.assertSilent(500)
    }

    // ── phrase_done ──────────────────────────────────────────────────────────

    @Test fun phraseDone_senzaTesto_eFallito() {
        build()
        val req = request()
        listen(req)
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true,"text":null}""")
        awaitState(HeadState.IDLE)
        assertEquals("Fatto", c.history.value.last().jarvis)
        assertSame(DoneChime.pcm, played.poll(1, TimeUnit.SECONDS))

        val req2 = request()
        listen(req2)
        orch.send("""{"type":"phrase_done","req_id":"$req2","ok":false}""")
        awaitState(HeadState.ERROR)
        assertEquals("Non riuscito", c.statusMessage.value)
        assertFalse(port.micOn)
        assertTrue(played.isEmpty())
        orch.assertSilent()
    }

    @Test fun phraseTurn_senzaTts_suonoAllaFine() {
        build()
        val (req, _) = requestUpToTurn()
        orch.send("""{"type":"transcript","text":"accendi"}""")
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
        awaitState(HeadState.IDLE)
        assertSame(DoneChime.pcm, played.poll(1, TimeUnit.SECONDS))
        assertEquals(DialogTurn("accendi", "Fatto", c.history.value.last().ts), c.history.value.last())
        orch.assertSilent()
    }

    @Test fun phraseDone_mentreIlTtsSuona_nonLoTronca() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        orch.send("""{"type":"response","text":"Ho acceso la luce"}""")
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
        Thread.sleep(200)
        assertEquals(HeadState.SPEAKING, c.state.value)
        ttsDone()
        assertTrue(played.isEmpty())
        assertEquals("Ho acceso la luce", c.history.value.last().jarvis)
    }

    @Test fun phraseDone_dopoIlTts_nienteSuono_eTtsDoneNonChiudeLaParteConservata() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        ttsDone()
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true,"text":"Tutto spento"}""")
        await("esito sulla lente") { c.history.value.lastOrNull()?.jarvis == "Tutto spento" }
        assertEquals(HeadState.IDLE, c.state.value)
        assertTrue(played.isEmpty())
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
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
        await("esito nello storico") { c.history.value.size == 2 }
        assertNull(c.history.value.first().jarvis)
        assertEquals("Fatto", c.history.value.last().jarvis)
    }

    // ── riprova ──────────────────────────────────────────────────────────────

    private fun retryThenLive(replay: String?, command: Boolean, replayed: (ByteArray, ByteArray) -> ByteArray) {
        build()
        val (req, first) = requestUpToTurn()
        tts()
        ttsDone()
        val second = classicRetry()
        assertFalse("il turno classico non usa il mic della live", port.micOn)
        startLive(req, replay)
        expectLive(command, replayed(first, second), req)
    }

    @Test fun riprovaConTriggerListen_replayLast_soloLUltimaFrase() = retryThenLive("last", true) { _, b -> b }
    @Test fun riprovaConTriggerListen_replayAll() = retryThenLive("all", true) { a, b -> a + b }
    @Test fun riprovaConTriggerListen_replayNone() = retryThenLive("none", false) { _, _ -> ByteArray(0) }
    @Test fun riprovaConTriggerListen_replayAssente_niente() = retryThenLive(null, false) { _, _ -> ByteArray(0) }
    @Test fun riprovaConTriggerListen_replaySconosciuto_niente() = retryThenLive("boh", false) { _, _ -> ByteArray(0) }

    @Test fun riprovaConLiveListen_dopoPhraseTurn_soloAudioNuovo() {
        build()
        val (req, _) = requestUpToTurn()
        listen(req)              // senza retry dopo phrase_turn: ignorato
        orch.assertSilent()
        assertFalse(port.micOn)
        tts()
        listen(req, retry = true)
        awaitMic(true)           // dopo la coda del TTS
        awaitState(HeadState.LISTENING)
        val second = speak(40)
        orch.expectAudio(second)
        speechEnd()
        startLive(req, replay = "last")
        expectLive(command = true, replayed = second, req = req)
    }

    @Test fun riprovaConLiveListen_senzaPhraseTurn_eReplayAssenteTutto() {
        build()
        val req = request()
        listen(req)
        awaitState(HeadState.LISTENING)
        val first = speak(40)
        orch.expectAudio(first)
        speechEnd()
        val between = speak(4)
        listen(req, retry = true)
        awaitState(HeadState.LISTENING)
        val second = speak(10)
        orch.expectAudio(second)
        startLive(req)
        expectLive(command = true, replayed = first + between + second, req = req)
    }

    @Test fun riprova_conBufferPieno_laFraseNuovaCiSta() {
        build()
        val req = request()
        speak(1_000)
        listen(req)
        await("buffer mandato") { orch.inbound.size == 1_000 }
        orch.inbound.clear()
        speechEnd()
        listen(req, retry = true)
        awaitState(HeadState.LISTENING)
        val second = speak(60)
        orch.expectAudio(second)
        startLive(req, replay = "last")
        expectLive(command = true, replayed = second, req = req)
    }

    @Test fun riprova_ilComandoRiuscitoSuonaAncheSePrimaHaParlato() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        orch.send("""{"type":"response","text":"Non ho capito"}""")
        ttsDone()
        classicRetry()
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
        awaitState(HeadState.IDLE)
        assertSame(DoneChime.pcm, played.poll(1, TimeUnit.SECONDS))
        assertEquals("Fatto", c.history.value.last().jarvis)
    }

    // ── live_declined e guasti ───────────────────────────────────────────────

    @Test fun declined_inAscolto_comeOggi() {
        build()
        val req = request()
        listen(req)
        awaitState(HeadState.LISTENING)
        orch.send("""{"type":"live_declined","req_id":"$req","reason":"voice_gate"}""")
        awaitState(HeadState.IDLE)
        assertFalse(port.micOn)
        orch.assertSilent()
        val req2 = request()
        listen(req2)
        orch.expectAudio(speak(5))
        speechEnd()
        orch.send("""{"type":"live_declined","req_id":"$req2","reason":"busy"}""")
        orch.next("audio_start")
        assertFalse(port.micOn)
    }

    @Test fun declined_dopoPhraseTurn_aRiposoSenzaClassico() {
        build()
        val (req, _) = requestUpToTurn()
        orch.send("""{"type":"live_declined","req_id":"$req","reason":"busy"}""")
        awaitState(HeadState.IDLE)
        orch.assertSilent()
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")   // la richiesta è chiusa
        Thread.sleep(150)
        assertTrue(played.isEmpty())
    }

    @Test fun declined_dopoPhraseTurn_ilTtsFinisce() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        orch.send("""{"type":"live_declined","req_id":"$req","reason":"busy"}""")
        Thread.sleep(150)
        assertEquals(HeadState.SPEAKING, c.state.value)
        ttsDone()
        orch.assertSilent()
    }

    @Test fun declined_dopoLaRiprova_aRiposoSenzaClassico() {
        build()
        val (req, _) = requestUpToTurn()
        listen(req, retry = true)
        awaitState(HeadState.LISTENING)
        orch.send("""{"type":"live_declined","req_id":"$req","reason":"busy"}""")
        awaitState(HeadState.IDLE)
        await("mic spento") { !port.micOn }
        orch.assertSilent()
    }

    @Test fun hubCheRifiuta_dopoPhraseTurn_erroreSenzaClassico() {
        build()
        val (req, _) = requestUpToTurn()
        startLive(req)
        val hub = acceptHub()
        hub.json()
        hub.send("""{"type":"rejected","call_id":"$CALL","reason":"busy"}""")
        assertEquals(EndReason.HUB_REJECTED, orch.next("live_session_end").getString("reason"))
        awaitState(HeadState.ERROR)
        await("mic spento") { !port.micOn }
        orch.assertSilent()
    }

    // ── tap in ogni fase ─────────────────────────────────────────────────────

    @Test fun tap_inAscolto_eDopoSpeechEnd() {
        build()
        for (ended in listOf(false, true)) {
            val req = request()
            listen(req)
            orch.expectAudio(speak(5))
            if (ended) speechEnd()
            c.onTap()
            assertEquals(req, orch.next("live_cancel").getString("req_id"))
            awaitState(HeadState.IDLE)
            assertFalse(port.micOn)
            speak(3)
            // esiti tardivi della richiesta annullata
            orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
            listen(req)
            startLive(req)
            orch.assertSilent()
            assertEquals(HeadState.IDLE, c.state.value)
            assertTrue(played.isEmpty())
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
            orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
            orch.assertSilent()
            assertTrue(played.isEmpty())
        }
    }

    @Test fun tap_nellaRiprovaClassica_chiudeLAscoltoETieneLaRichiesta() {
        build()
        val (req, _) = requestUpToTurn()
        orch.send("""{"type":"trigger_listen"}""")
        orch.next("audio_start")
        orch.send("""{"type":"ready"}""")
        awaitState(HeadState.LISTENING)
        c.onTap()
        orch.next("audio_flush")
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
        awaitState(HeadState.IDLE)
        assertSame(DoneChime.pcm, played.poll(1, TimeUnit.SECONDS))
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
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")   // della vecchia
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
        orch.send("""{"type":"trigger_listen"}""")
        Thread.sleep(200)
        c.requestLive()
        orch.next("live_cancel")
        orch.next("live_start")
        orch.assertSilent(1_000)
        assertTrue(port.micOn)
    }

    @Test fun tap_duranteLHandshakeDopoPhraseTurn_eDuranteLaRiprova() {
        build()
        val (req, _) = requestUpToTurn()
        startLive(req)
        acceptHub().json()
        awaitMic(true)
        c.onTap()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        awaitState(HeadState.IDLE)
        await("mic spento") { !port.micOn }

        val (req2, _) = requestUpToTurn()
        tts()
        listen(req2, retry = true)
        awaitState(HeadState.THINKING)   // coda del TTS: il mic non è ancora acceso
        c.onTap()
        assertEquals(req2, orch.next("live_cancel").getString("req_id"))
        awaitState(HeadState.IDLE)
        orch.assertSilent(1_000)
        assertFalse(port.micOn)
        assertEquals(HeadState.IDLE, c.state.value)
    }

    @Test fun chiudi_aRiposoConLEsitoInAttesa_nienteLive() {
        build()
        val (req, _) = requestUpToTurn()
        tts()
        ttsDone()
        c.endLiveSession()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        startLive(req)
        orch.assertSilent()
        assertFalse(port.micOn)
        assertEquals(HeadState.IDLE, c.state.value)
    }

    // ── scadenza della parte conservata, req_id sbagliato, WS caduta ─────────

    @Test fun parteConservata_scade() {
        build(holdMs = 400)
        val (req, _) = requestUpToTurn()
        assertEquals(req, orch.next("live_cancel").getString("req_id"))
        startLive(req)
        orch.assertSilent()
        assertFalse(port.micOn)
    }

    @Test fun reqIdSbagliato_ignorato() {
        build()
        val req = request()
        val before = speak(5)
        fun wrong() {
            listen("altro"); listen("altro", retry = true)
            orch.send("""{"type":"phrase_turn","req_id":"altro"}""")
            orch.send("""{"type":"phrase_done","req_id":"altro","ok":true}""")
            orch.send("""{"type":"phrase_done","ok":true}""")
            orch.send("""{"type":"live_declined","req_id":"altro","reason":"busy"}""")
            startLive("altro")
            orch.assertSilent()
            assertTrue(played.isEmpty())
        }
        wrong()
        assertTrue(port.micOn)
        listen(req)
        orch.expectAudio(before)
        wrong()
        assertEquals(HeadState.LISTENING, c.state.value)
        speechEnd()
        phraseTurn(req)
        wrong()
        assertEquals(HeadState.THINKING, c.state.value)
        orch.send("""{"type":"phrase_done","req_id":"$req","ok":true}""")
        awaitState(HeadState.IDLE)
    }

    private fun wsLost(reach: () -> String) {
        build()
        val req = reach()
        server.shutdown()   // chiude i socket di colpo
        awaitState(HeadState.ERROR)
        await("mic spento") { !port.micOn }
        speak(3)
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
    @Test fun wsCaduta_dopoSpeechEnd() = wsLost { request().also { listen(it); awaitState(HeadState.LISTENING); speechEnd() } }
    @Test fun wsCaduta_dopoPhraseTurn() = wsLost { requestUpToTurn().first }

    private companion object {
        const val CALL = "ab12cd34"
    }
}
