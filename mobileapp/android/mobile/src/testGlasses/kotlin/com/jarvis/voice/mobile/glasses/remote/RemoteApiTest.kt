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
}
