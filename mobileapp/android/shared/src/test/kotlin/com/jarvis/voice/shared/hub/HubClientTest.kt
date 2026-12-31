package com.jarvis.voice.shared.hub

import com.jarvis.voice.shared.audio.Pcm
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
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

/** HubClient contro un hub finto su ServerSocket locale (stesso framing di voice_live_hub). */
class HubClientTest {

    private val server = ServerSocket(0)
    private val events = LinkedBlockingQueue<String>()
    private val audio = LinkedBlockingQueue<ShortArray>()

    /** Foto che il listener dà a `snapshot` (null = nessuna fotocamera). */
    @Volatile private var shot: HubClient.Snapshot? = null

    private val listener = object : HubClient.Listener {
        override fun onAccepted() { events.add("accepted") }
        override fun onAudio(pcm: ShortArray) { audio.add(pcm); events.add("audio") }
        override fun onClear() { events.add("clear") }
        override fun onEnded(reason: String) { events.add("ended:$reason") }
        override fun onTranscript(role: String, text: String) { events.add("transcript:$role:$text") }
        override fun onSnapshot(reqId: String, fresh: Boolean): HubClient.Snapshot? {
            events.add("snapshot:$reqId:$fresh")
            return shot
        }
    }

    private class Peer(val sock: Socket) {
        val input = DataInputStream(BufferedInputStream(sock.getInputStream()))
        val out: OutputStream = sock.getOutputStream()
        fun read(): HubIpc.Frame? = HubIpc.readFrame(input)
        fun json(): JSONObject = JSONObject((read() as HubIpc.Frame.Json).text)
        fun send(json: String) { out.write(HubIpc.encodeJson(json)); out.flush() }
        fun sendAudio(callId: String, pcm: ByteArray) { out.write(HubIpc.encodeAudio(callId, pcm)); out.flush() }
    }

    private fun client(acceptTimeoutMs: Int = 3_000, port: Int = server.localPort) = HubClient(
        host = "127.0.0.1", port = port, callId = CALL,
        offerJson = HubLiveStart.Start(CALL, "hermes-marco", "Marco", "", "napoli", "studio",
            listOf("orchestrator"), "127.0.0.1", port).offerJson(),
        listener = listener, connectTimeoutMs = 2_000, acceptTimeoutMs = acceptTimeoutMs,
    )

    private fun accept(): Peer {
        server.soTimeout = 3_000
        return Peer(server.accept().also { it.soTimeout = 3_000 })
    }

    private fun next(): String? = events.poll(3, TimeUnit.SECONDS)

    @After fun tearDown() { server.close() }

    @Test fun fullSession_offerAcceptAudioClearHangup() {
        val c = client()
        c.start()
        val hub = accept()

        val offer = hub.json()
        assertEquals("offer", offer.getString("type"))
        assertEquals(CALL, offer.getString("call_id"))
        assertEquals("hermes-marco", offer.getString("profile"))
        assertEquals("Marco", offer.getString("name"))
        assertEquals("napoli", offer.getString("location_id"))
        assertEquals("studio", offer.getString("room"))
        assertEquals("orchestrator", offer.getJSONArray("deliver").getString(0))
        assertTrue(!offer.has("voice"))   // vuoto → non mandato

        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals("accepted", next())
        assertEquals(HubClient.State.ACTIVE, c.state)

        // uplink: mic 16 kHz → frame AUDIO col nostro call_id
        val mic = ByteArray(640) { (it % 251).toByte() }
        c.sendAudio(mic)
        val up = hub.read() as HubIpc.Frame.Audio
        assertEquals(CALL, up.callId)
        assertArrayEquals(mic, up.pcm)

        // downlink: audio di un'altra chiamata ignorato, il nostro consegnato in ShortArray
        hub.sendAudio("other", ByteArray(8))
        val speech = ShortArray(480) { (it * 37 - 9000).toShort() }
        hub.sendAudio(CALL, Pcm.toBytes(speech))
        assertEquals("audio", next())
        assertArrayEquals(speech, audio.poll(1, TimeUnit.SECONDS))
        assertNull(audio.poll(100, TimeUnit.MILLISECONDS))

        hub.send("""{"type":"clear","call_id":"$CALL"}""")
        assertEquals("clear", next())

        hub.send("""{"type":"hangup","call_id":"$CALL"}""")
        assertEquals("ended:${HubClient.REASON_HANGUP}", next())
        assertEquals(HubClient.State.CLOSED, c.state)
        // il client chiude il socket: l'hub vede la fine dello stream
        assertNull(runCatching { hub.read() }.getOrNull())

        c.end()   // già chiuso: no-op, nessun altro callback
        c.sendAudio(mic)
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test fun rejectedWithoutCallId_isAbort() {
        val c = client()
        c.start()
        val hub = accept()
        hub.json()
        hub.send("""{"type":"rejected","reason":"offer needs call_id, profile and name"}""")
        assertEquals("ended:${HubClient.REASON_REJECTED}", next())
        assertEquals(HubClient.State.CLOSED, c.state)
    }

    @Test fun silentCloseBeforeAccept_isRejected() {
        val c = client()
        c.start()
        val hub = accept()
        hub.json()
        hub.sock.close()   // es. call_id duplicato: l'hub chiude senza rispondere
        assertEquals("ended:${HubClient.REASON_REJECTED}", next())
    }

    @Test fun connectionRefused_isUnreachable() {
        val dead = ServerSocket(0).also { it.close() }.localPort
        client(port = dead).start()
        assertEquals("ended:${HubClient.REASON_UNREACHABLE}", next())
    }

    @Test fun noAnswerToOffer_isUnreachable() {
        val c = client(acceptTimeoutMs = 300)
        c.start()
        val hub = accept()
        hub.json()
        assertEquals("ended:${HubClient.REASON_UNREACHABLE}", next())
        assertEquals(HubClient.State.CLOSED, c.state)
    }

    @Test fun endByDevice_sendsEndedAndCloses_noCallback() {
        val c = client()
        c.start()
        val hub = accept()
        hub.json()
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals("accepted", next())

        c.end()
        val ended = hub.json()
        assertEquals("ended", ended.getString("type"))
        assertEquals(CALL, ended.getString("call_id"))
        assertNull(runCatching { hub.read() }.getOrNull())
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
        assertEquals(HubClient.State.CLOSED, c.state)
    }

    @Test fun endWithDeadHub_closesSocketAnyway() {
        // Hub che non legge più (rete morta): il writer resta bloccato in write, ma end()
        // chiude comunque il socket dopo la grazia invece di aspettare il timeout TCP.
        fun txThreads() = Thread.getAllStackTraces().keys.filter { it.name == "jarvis-hub-tx" && it.isAlive }.toSet()
        val before = txThreads()
        server.receiveBufferSize = 4_096
        val c = HubClient(
            host = "127.0.0.1", port = server.localPort, callId = CALL,
            offerJson = """{"type":"offer","call_id":"$CALL","profile":"p","name":"n"}""",
            listener = listener, connectTimeoutMs = 2_000, acceptTimeoutMs = 3_000, endGraceMs = 200,
        )
        c.start()
        val hub = accept()
        hub.json()
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals("accepted", next())
        val tx = (txThreads() - before).single()

        // l'hub non legge: si riempiono i buffer del kernel finché il writer si blocca
        val frame = ByteArray(640)
        val until = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < until) {
            repeat(50) { c.sendAudio(frame) }
            Thread.sleep(1)
        }
        Thread.sleep(300)
        assertEquals("writer bloccato in write", Thread.State.RUNNABLE, tx.state)

        c.end()
        tx.join(3_000)
        assertTrue("writer ancora bloccato dopo end()", !tx.isAlive)
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
        hub.sock.close()
    }

    @Test fun dropMidSession_isError() {
        val c = client()
        c.start()
        val hub = accept()
        hub.json()
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals("accepted", next())
        hub.sock.close()
        assertEquals("ended:${HubClient.REASON_ERROR}", next())
    }

    @Test fun clearForOtherCall_ignored_andAcceptWrongCallIgnored() {
        val c = client()
        c.start()
        val hub = accept()
        hub.json()
        hub.send("""{"type":"accept","call_id":"zzz"}""")
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
        assertEquals(HubClient.State.OFFERED, c.state)
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals("accepted", next())
        hub.send("""{"type":"clear","call_id":"zzz"}""")
        hub.send("""{"type":"hangup","call_id":"zzz"}""")
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
        c.end()
    }

    // ── occhiali: transcript, snapshot/frame, device nell'offer ─────────────

    private fun active(): Pair<HubClient, Peer> {
        val c = client()
        c.start()
        val hub = accept()
        hub.json()
        hub.send("""{"type":"accept","call_id":"$CALL"}""")
        assertEquals("accepted", next())
        return c to hub
    }

    /** Prossimo frame JSON dall'app, saltando l'audio. */
    private fun Peer.nextJson(): JSONObject {
        while (true) {
            val f = read() ?: throw AssertionError("stream chiuso")
            if (f is HubIpc.Frame.Json) return JSONObject(f.text)
        }
    }

    @Test fun transcript_toListener_onlyForOurCall() {
        val (c, hub) = active()
        hub.send("""{"type":"transcript","call_id":"zzz","role":"assistant","text":"no"}""")
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"caller","text":"Accendi la luce."}""")
        assertEquals("transcript:caller:Accendi la luce.", next())
        hub.send("""{"type":"transcript","call_id":"$CALL","role":"assistant","text":"Accendo la luce."}""")
        assertEquals("transcript:assistant:Accendo la luce.", next())
        c.end()
    }

    @Test fun snapshotWithoutCamera_answersNoVideo() {
        val (c, hub) = active()
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n1","fresh":true}""")
        assertEquals("snapshot:n1:true", next())
        val frame = hub.nextJson()
        assertEquals("frame", frame.getString("type"))
        assertEquals(CALL, frame.getString("call_id"))
        assertEquals("n1", frame.getString("req_id"))
        assertEquals(HubClient.FRAME_NO_VIDEO, frame.getString("error"))
        assertTrue(!frame.has("jpeg_b64"))
        c.end()
    }

    @Test fun snapshotTimedOut_answersTimeout_soTheHubRetries() {
        // Fotocamera usabile ma nessun fotogramma entro budget_ms: `timeout`, non `no_video`
        // (l'hub riprova solo dopo timeout o decode, review 13/12)
        shot = HubClient.Snapshot.timedOut()
        val (c, hub) = active()
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n9","fresh":true,"budget_ms":9000}""")
        next()
        val frame = hub.nextJson()
        assertEquals(HubClient.FRAME_TIMEOUT, frame.getString("error"))
        assertEquals("timeout", HubClient.FRAME_TIMEOUT)
        assertTrue(!frame.has("jpeg_b64"))
        c.end()
    }

    @Test fun snapshotWithCamera_answersJpegBase64() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        shot = HubClient.Snapshot(jpeg, width = 360, height = 640, ageMs = 120)
        val (c, hub) = active()
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n2","fresh":false}""")
        assertEquals("snapshot:n2:false", next())
        val frame = hub.nextJson()
        assertEquals("n2", frame.getString("req_id"))
        assertArrayEquals(jpeg, java.util.Base64.getDecoder().decode(frame.getString("jpeg_b64")))
        assertEquals(360, frame.getInt("w"))
        assertEquals(640, frame.getInt("h"))
        assertEquals(120, frame.getInt("age_ms"))
        assertTrue(!frame.has("error"))
        c.end()
    }

    @Test fun snapshotBeforeAccept_ignored() {
        val c = client()
        c.start()
        val hub = accept()
        hub.json()
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n1"}""")
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
        c.end()
    }

    @Test fun acceptVideo_readFromAccept() {
        for ((accept, want) in listOf(
            """{"type":"accept","call_id":"$CALL","video":true}""" to true,
            """{"type":"accept","call_id":"$CALL","video":false}""" to false,
            """{"type":"accept","call_id":"$CALL"}""" to null,
        )) {
            val c = client()
            c.start()
            val hub = accept()
            hub.json()
            hub.send(accept)
            assertEquals("accepted", next())
            assertEquals(want, c.acceptVideo)
            c.end()
            events.clear()
        }
    }

    /**
     * Contratto di c2dcd0c (channels/orchestrator.py _read_frame, service.py _device_keys): il
     * frame ha call_id e req_id dello snapshot, jpeg_b64 base64 standard che decodifica a un JPEG
     * (FF D8), w/h/age_ms interi >= 0; gli errori sono tra FRAME_ERROR_CODES; device e video stanno
     * al primo livello dell'offer e NON in offer_extra (altrimenti l'hub li ignora).
     */
    @Test fun frameAndOffer_matchHubDeviceFramesContract() {
        val jpeg = ByteArray(5_000) { (it % 251).toByte() }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte() }
        shot = HubClient.Snapshot(jpeg, width = 504, height = 896)
        val (c, hub) = active()
        hub.send("""{"type":"snapshot","call_id":"$CALL","req_id":"n7","fresh":true}""")
        assertEquals("snapshot:n7:true", next())
        val frame = hub.nextJson()
        assertEquals(setOf("type", "call_id", "req_id", "jpeg_b64", "w", "h"), frame.keys().asSequence().toSet())
        assertEquals(CALL, frame.getString("call_id"))
        val data = java.util.Base64.getDecoder().decode(frame.getString("jpeg_b64"))   // validate=True lato hub
        assertEquals(0xFF.toByte(), data[0]); assertEquals(0xD8.toByte(), data[1])
        assertTrue(frame.get("w") is Int && frame.get("h") is Int)
        c.end()

        val hubErrors = setOf("no_video", "paused", "timeout", "decode")
        assertTrue(HubClient.FRAME_NO_VIDEO in hubErrors)
        assertTrue(HubClient.FRAME_DECODE in hubErrors)
        assertTrue(HubClient.FRAME_TIMEOUT in hubErrors)

        val fromOrch = HubLiveStart.Start(CALL, "p", "n", "", "", "", emptyList(), "127.0.0.1", 1,
            origin = "tap", offerExtra = """{"origin":"tap","identified":true,"video":false,"device":"atom"}""",
            device = HubLiveStart.DEVICE_GLASSES, video = true)
        val offer = JSONObject(fromOrch.offerJson(command = true))
        assertTrue(offer.getBoolean("video"))
        assertEquals("glasses", offer.getString("device"))
        val extra = offer.getJSONObject("offer_extra")
        assertFalse(extra.has("video"))
        assertFalse(extra.has("device"))
        assertTrue(extra.getBoolean("command"))
    }

    @Test fun offer_carriesDeviceOnlyWhenSet() {
        val base = HubLiveStart.Start(CALL, "p", "n", "", "", "", emptyList(), "127.0.0.1", 1)
        assertTrue(!JSONObject(base.offerJson()).has("device"))
        val glasses = JSONObject(base.copy(device = HubLiveStart.DEVICE_GLASSES).offerJson())
        assertEquals("glasses", glasses.getString("device"))
    }

    @Test fun offer_carriesVideoOnlyWithCamera() {
        val base = HubLiveStart.Start(CALL, "p", "n", "", "", "", emptyList(), "127.0.0.1", 1)
        assertTrue(!JSONObject(base.offerJson()).has("video"))
        assertTrue(JSONObject(base.copy(video = true).offerJson()).getBoolean("video"))
    }

    private companion object {
        const val CALL = "a1b2c3d4"
    }
}
