package com.jarvis.voice.mobile.glasses.remote

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** RemoteApi contro un glasses-remote finto (MockWebServer). */
class RemoteApiTest {

    private val server = MockWebServer()
    private val client = OkHttpClient.Builder()
        .callTimeout(2, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    private var token = "tok123"
    private val api = RemoteApi(client) {
        if (token.isEmpty()) null else RemoteApi.Endpoint(server.url("/").toString().trimEnd('/'), token)
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test fun `registrazione del FID con il Bearer`() {
        server.enqueue(json("""{"ok":true}"""))
        assertTrue(api.registerFid("fid-123", "0.6.1-glasses", true) is RemoteApi.Result.Ok)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/phone/fcm-token", req.path)
        assertEquals("Bearer tok123", req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("fid-123", body.getString("fid"))
        assertEquals("0.6.1-glasses", body.getString("app"))
        assertEquals(true, body.getBoolean("remote_on"))
    }

    @Test fun `ack con keep vero o falso`() {
        server.enqueue(json("""{"keep":true}"""))
        server.enqueue(json("""{"keep":false}"""))
        val a = RemoteAck.ok("c1", RemoteAck.RESULT_STARTED, PushMeta(PushMeta.HIGH, 800))
        assertEquals(RemoteApi.Result.Ok(true), api.ack(a))
        assertEquals(RemoteApi.Result.Ok(false), api.ack(a))
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("c1", sent.getString("id"))
        assertEquals("started", sent.getString("result"))
        assertEquals("high", sent.getString("prio"))
        assertEquals(800L, sent.getLong("lat_ms"))
        assertEquals("/phone/ack", server.takeRequest().path)
    }

    @Test fun `token rifiutato`() {
        server.enqueue(json("""{"err":"auth"}""", 401))
        assertEquals(RemoteApi.Result.Unauthorized, api.ack(RemoteAck.fail("c2", RemoteReason.BUSY, null)))
    }

    @Test fun `errore di rete e servizio lento`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(api.ack(RemoteAck.ok("c3", RemoteAck.RESULT_STARTED, null)) is RemoteApi.Result.Failed)
        server.enqueue(json("""{"keep":true}""").setBodyDelay(3, TimeUnit.SECONDS))
        val r = api.ack(RemoteAck.ok("c4", RemoteAck.RESULT_STARTED, null))
        assertTrue(r is RemoteApi.Result.Failed)
        assertNull(r.valueOrNull())
    }

    @Test fun `HTTP 500 e risposta non JSON`() {
        server.enqueue(json("""{"err":"x"}""", 500))
        assertEquals(RemoteApi.Result.Failed("HTTP 500"), api.config(true))
        server.enqueue(json("non json"))
        assertTrue(api.ack(RemoteAck.ok("c5", RemoteAck.RESULT_STARTED, null)) is RemoteApi.Result.Failed)
    }

    @Test fun `senza token nessuna richiesta`() {
        token = ""
        assertTrue(api.config(false) is RemoteApi.Result.Failed)
        assertEquals(0, server.requestCount)
    }

    @Test fun `stato senza il campo t`() {
        server.enqueue(MockResponse().setResponseCode(204))
        val st = RemoteState(micArmed = true, glasses = "connected", audioOnGlasses = false, mode = "turn", remoteOn = true)
        assertTrue(api.state(st) is RemoteApi.Result.Ok)
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("armed", body.getString("mic"))
        assertEquals("turn", body.getString("mode"))
        assertTrue(!body.has("t"))
    }

    @Test fun `richiesta di abbinamento in sospeso o nessuna`() {
        server.enqueue(json("""{"pair_id":"p1","code":"012345","ua":"Chrome","ip":"1.2.3.4","exp":99}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(RemoteApi.Result.Ok(PairRequest("p1", "012345", "Chrome", "1.2.3.4", 99)), api.pairPending())
        assertEquals(RemoteApi.Result.Ok(null), api.pairPending())
        assertEquals("GET", server.takeRequest().method)
    }

    @Test fun `approvazione, rifiuto, dispositivi e revoca`() {
        server.enqueue(json("""{"ok":true,"list":[]}"""))
        server.enqueue(json("""{"ok":false}"""))
        server.enqueue(json("""{"list":[{"device_id":"d1","name":"RB","created":1,"last_used":2}]}"""))
        server.enqueue(json("""{"list":[]}"""))
        assertEquals(RemoteApi.Result.Ok(true), api.pairApprove("p1", "Ray-Ban Display"))
        assertEquals(RemoteApi.Result.Ok(false), api.pairDeny("p1"))
        assertEquals(RemoteApi.Result.Ok(listOf(PairedDevice("d1", "RB", 1, 2))), api.devices())
        assertEquals(RemoteApi.Result.Ok(emptyList<PairedDevice>()), api.revoke("d1"))
        val approve = server.takeRequest()
        assertEquals("/phone/pair/approve", approve.path)
        assertEquals("Ray-Ban Display", JSONObject(approve.body.readUtf8()).getString("name"))
        assertEquals("/phone/pair/deny", server.takeRequest().path)
        assertEquals("/phone/devices", server.takeRequest().path)
        val revoke = server.takeRequest()
        assertEquals("/phone/devices/revoke", revoke.path)
        assertEquals("d1", JSONObject(revoke.body.readUtf8()).getString("device_id"))
    }

    @Test fun `prova inviata o no`() {
        server.enqueue(json("""{"ok":true}"""))
        server.enqueue(json("""{"ok":false,"err":"no_phone"}"""))
        assertEquals(RemoteApi.Result.Ok(null), api.test())
        assertEquals(RemoteApi.Result.Ok("no_phone"), api.test())
    }

    @Test fun `finestra di abbinamento`() {
        server.enqueue(json("""{"ok":true}"""))
        assertTrue(api.pairWindow(true) is RemoteApi.Result.Ok)
        val req = server.takeRequest()
        assertEquals("/phone/pair/window", req.path)
        assertEquals(true, JSONObject(req.body.readUtf8()).getBoolean("open"))
    }

    // ── fase 4: contenuto per la lente ──────────────────────────────────────

    @Test fun `fetchShow 200, 404 e id non valido`() {
        server.enqueue(json("""{"id":"c2hvd2lk","content":{"v":1,"kind":"text","body":"Ciao"}}"""))
        server.enqueue(json("""{"err":"gone"}""", code = 404))
        val ok = api.fetchShow("c2hvd2lk")
        assertTrue(ok is RemoteApi.ShowFetch.Ok)
        assertEquals("Ciao", (ok as RemoteApi.ShowFetch.Ok).content.getString("body"))
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/phone/show/c2hvd2lk", req.path)
        assertEquals("Bearer tok123", req.getHeader("Authorization"))
        assertEquals(RemoteApi.ShowFetch.Gone, api.fetchShow("c2hvd2lk"))
        // l'id finisce nel percorso: niente richieste con un id strano
        assertTrue(api.fetchShow("../devices") is RemoteApi.ShowFetch.Failed)
        assertEquals(2, server.requestCount)
    }

    @Test fun `fetchShow con id diverso o rete giu fallisce`() {
        server.enqueue(json("""{"id":"altro","content":{"v":1}}"""))
        assertTrue(api.fetchShow("c2hvd2lk") is RemoteApi.ShowFetch.Failed)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertTrue(api.fetchShow("c2hvd2lk") is RemoteApi.ShowFetch.Failed)
        server.enqueue(json("{}", code = 401))
        assertEquals(RemoteApi.ShowFetch.Unauthorized, api.fetchShow("c2hvd2lk"))
    }

    @Test fun `ackShow mostrato o con motivo`() {
        server.enqueue(json("""{"ok":true}"""))
        server.enqueue(json("""{"ok":true}"""))
        assertTrue(api.ackShow(ShowAck.shown("c2hvd2lk", 1840)) is RemoteApi.Result.Ok)
        val a = server.takeRequest()
        assertEquals("/phone/show/ack", a.path)
        val body = JSONObject(a.body.readUtf8())
        assertEquals("c2hvd2lk", body.getString("id"))
        assertEquals(true, body.getBoolean("ok"))
        assertEquals("shown", body.getString("result"))
        assertEquals(1840, body.getInt("lat_ms"))
        assertTrue(api.ackShow(ShowAck.fail("c2hvd2lk", ShowAck.NOT_WORN)) is RemoteApi.Result.Ok)
        val b = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(false, b.getBoolean("ok"))
        assertEquals("not_worn", b.getString("reason"))
        assertTrue(!b.has("result"))
    }

    @Test fun `diario in POST con il Bearer, esiti distinti`() {
        server.enqueue(json("""{"ok":true,"n":1,"last_seq":1}"""))
        server.enqueue(json("""{"err":"auth"}""", code = 401))
        server.enqueue(json("""{"err":"rate","retry_s":42}""", code = 429))
        server.enqueue(json("""{"err":"bad_request","why":"forbidden_key"}""", code = 400))
        server.enqueue(json("""{"err":"not_found"}""", code = 404))
        server.enqueue(json("""{"err":"too_large"}""", code = 413))
        server.enqueue(json("{}", code = 503))
        val body = """{"v":1,"app":"0.6.7-glasses","events":[{"t":1797269429772,"seq":1,"k":"app","d":{}}]}"""
        assertEquals(RemoteApi.DiaryPost.Ok, api.diary(body))
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/phone/diary", req.path)
        assertEquals("Bearer tok123", req.getHeader("Authorization"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals(body, req.body.readUtf8())
        assertEquals(RemoteApi.DiaryPost.Unauthorized, api.diary(body))
        assertEquals(RemoteApi.DiaryPost.Later(42), api.diary(body))
        assertEquals(RemoteApi.DiaryPost.Rejected(400), api.diary(body))
        assertEquals(RemoteApi.DiaryPost.Rejected(404), api.diary(body))
        assertEquals(RemoteApi.DiaryPost.Rejected(413), api.diary(body))
        assertEquals(RemoteApi.DiaryPost.Failed("HTTP 503"), api.diary(body))
        token = ""
        assertTrue(api.diary(body) is RemoteApi.DiaryPost.Failed)
    }
}
