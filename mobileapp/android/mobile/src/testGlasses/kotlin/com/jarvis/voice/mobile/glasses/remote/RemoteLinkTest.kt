package com.jarvis.voice.mobile.glasses.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** RemoteLink contro un glasses-remote finto (MockWebServer, WebSocket vera). */
class RemoteLinkTest {

    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val received = LinkedBlockingQueue<JSONObject>()
    private var onMessage: (JSONObject) -> Unit = { received.add(it) }
    private val link = RemoteLink(
        client = client,
        scope = scope,
        app = "0.6.0-glasses",
        listener = { onMessage(it) },
        backoff = RemoteLink.Backoff(minMs = 50, maxMs = 200),
        authRetryMs = 150,
    )

    /** Servizio finto: raccoglie i messaggi del telefono per ogni connessione. */
    private inner class FakeService : WebSocketListener() {
        val inbound = LinkedBlockingQueue<JSONObject>()
        @Volatile var ws: WebSocket? = null
        val closed = LinkedBlockingQueue<Int>()
        override fun onOpen(webSocket: WebSocket, response: Response) { ws = webSocket }
        override fun onMessage(webSocket: WebSocket, text: String) { inbound.add(JSONObject(text)) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closed.add(code)
            webSocket.close(1000, null)
        }

        fun next(timeoutMs: Long = 3_000): JSONObject =
            inbound.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw AssertionError("nessun messaggio dal telefono")

        fun send(json: String) {
            val until = System.currentTimeMillis() + 3_000
            while (ws == null && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue(ws!!.send(json))
        }
    }

    private fun accept(): FakeService = FakeService().also { server.enqueue(MockResponse().withWebSocketUpgrade(it)) }

    private fun endpoint() = RemoteLink.Endpoint(server.url("/phone").toString().replace("http", "ws"), "tok123")

    private fun state(mode: String) =
        RemoteState(micArmed = true, glasses = RemoteState.GLASSES_CONNECTED, audioOnGlasses = false, mode = mode, remoteOn = true).toJson()

    private fun awaitStatus(s: RemoteLink.Status, timeoutMs: Long = 3_000) {
        val until = System.currentTimeMillis() + timeoutMs
        while (link.status.value != s) {
            if (System.currentTimeMillis() > until) fail("stato ${link.status.value} invece di $s")
            Thread.sleep(10)
        }
    }

    @After fun tearDown() {
        link.stop()
        scope.cancel()
        server.shutdown()
    }

    @Test fun `bearer, hello e stato all'apertura`() {
        val svc = accept()
        link.setState(state("idle"))
        link.configure(endpoint())
        val req = server.takeRequest(3, TimeUnit.SECONDS)!!
        assertEquals("/phone", req.path)
        assertEquals("Bearer tok123", req.getHeader("Authorization"))
        val hello = svc.next()
        assertEquals("hello", hello.getString("t"))
        assertEquals(1, hello.getInt("v"))
        assertEquals("0.6.0-glasses", hello.getString("app"))
        val st = svc.next()
        assertEquals("state", st.getString("t"))
        assertEquals("idle", st.getString("mode"))
        awaitStatus(RemoteLink.Status.CONNECTED)
    }

    @Test fun `senza token non si collega`() {
        link.configure(RemoteLink.Endpoint(server.url("/phone").toString().replace("http", "ws"), ""))
        assertEquals(RemoteLink.Status.OFF, link.status.value)
        assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    @Test fun `stato al massimo uno al secondo, uguali non ripetuti`() {
        val svc = accept()
        link.setState(state("idle"))
        link.configure(endpoint())
        svc.next() // hello
        assertEquals("idle", svc.next().getString("mode"))
        val t0 = System.currentTimeMillis()
        link.setState(state("idle"))   // uguale: niente
        link.setState(state("turn"))
        link.setState(state("live"))   // vince l'ultimo
        val m = svc.next()
        assertEquals("live", m.getString("mode"))
        assertTrue("troppo presto", System.currentTimeMillis() - t0 >= RemoteLink.STATE_MIN_INTERVAL_MS - 150)
        assertNull(svc.inbound.poll(1_300, TimeUnit.MILLISECONDS))
    }

    @Test fun `riconnessione dopo la chiusura del servizio`() {
        val first = accept()
        link.setState(state("idle"))
        link.configure(endpoint())
        first.next()
        first.next()
        val second = accept()
        first.ws!!.close(1001, "riavvio")
        awaitStatus(RemoteLink.Status.CONNECTED, 5_000)
        assertEquals("hello", second.next().getString("t"))
        // Lo stato si rimanda a ogni connessione nuova
        assertEquals("state", second.next().getString("t"))
        assertEquals(2, server.requestCount)
    }

    @Test fun `token rifiutato e nuovo tentativo`() {
        server.enqueue(MockResponse().setResponseCode(401))
        val svc = accept()
        link.configure(endpoint())
        awaitStatus(RemoteLink.Status.CONNECTED, 5_000)
        assertEquals("hello", svc.next().getString("t"))
        assertEquals(2, server.requestCount)
    }

    @Test fun `stato AUTH_FAILED su 403`() {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(403))
        val slow = RemoteLink(client, scope, "x", { }, RemoteLink.Backoff(50, 200), authRetryMs = 60_000)
        try {
            slow.configure(endpoint())
            val until = System.currentTimeMillis() + 3_000
            while (slow.status.value != RemoteLink.Status.AUTH_FAILED && System.currentTimeMillis() < until) Thread.sleep(10)
            assertEquals(RemoteLink.Status.AUTH_FAILED, slow.status.value)
            Thread.sleep(300)
            assertEquals(1, server.requestCount)
        } finally {
            slow.stop()
        }
    }

    @Test fun `kick ritenta subito`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val slow = RemoteLink(client, scope, "x", { }, RemoteLink.Backoff(30_000, 30_000))
        try {
            slow.configure(endpoint())
            val until = System.currentTimeMillis() + 3_000
            while (slow.status.value != RemoteLink.Status.WAITING && System.currentTimeMillis() < until) Thread.sleep(10)
            assertEquals(RemoteLink.Status.WAITING, slow.status.value)
            val svc = accept()
            slow.kick()
            assertEquals("hello", svc.next().getString("t"))
        } finally {
            slow.stop()
        }
    }

    @Test fun `comando dal servizio e ack`() {
        val target = object : RemoteDispatcher.Target {
            val started = LinkedBlockingQueue<RemoteCmd>()
            override fun remoteOn() = true
            override fun micArmed() = true
            override fun glasses() = RemoteState.GLASSES_CONNECTED
            override fun busy() = false
            override fun start(cmd: RemoteCmd): Boolean { started.add(cmd); return true }
            override fun stop() {}
        }
        val d = RemoteDispatcher(target, RemoteCommandGate(System::currentTimeMillis), { it() }, {}, { link.send(it) })
        onMessage = { if (it.optString("t") == "cmd") d.onCmd(it) else received.add(it) }
        val svc = accept()
        link.configure(endpoint())
        assertEquals("hello", svc.next().getString("t"))
        awaitStatus(RemoteLink.Status.CONNECTED)
        val exp = System.currentTimeMillis() + 10_000
        svc.send("""{"t":"cmd","id":"n1","cmd":"live","exp":$exp}""")
        val ack = svc.next()
        assertEquals("ack", ack.getString("t"))
        assertEquals("n1", ack.getString("id"))
        assertEquals(true, ack.getBoolean("ok"))
        assertEquals("started", ack.getString("result"))
        assertEquals(RemoteCmd.LIVE, target.started.poll(1, TimeUnit.SECONDS))
        // Altri messaggi al listener, testo non JSON ignorato
        svc.send("""{"t":"devices","list":[]}""")
        assertTrue(svc.ws!!.send("non json"))
        assertEquals("devices", received.poll(3, TimeUnit.SECONDS)!!.getString("t"))
    }

    @Test fun `stop chiude e non ritenta`() {
        val svc = accept()
        link.configure(endpoint())
        svc.next()
        awaitStatus(RemoteLink.Status.CONNECTED)
        link.stop()
        assertEquals(RemoteLink.Status.OFF, link.status.value)
        assertEquals(1000, svc.closed.poll(3, TimeUnit.SECONDS))
        assertTrue(!link.send(JSONObject().put("t", "x")))
        Thread.sleep(300)
        assertEquals(1, server.requestCount)
    }

    @Test fun `attesa crescente`() {
        val b = RemoteLink.Backoff(1_000, 30_000)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), (0..6).map(b::delayFor))
        assertEquals(30_000L, b.delayFor(1_000))
    }

    @Test fun `caduta di una connessione stabile, subito e con il wakelock`() {
        val wakes = java.util.Collections.synchronizedList(mutableListOf<Long>())
        // attesa lunga: se non ritentasse subito il test scadrebbe
        val l = RemoteLink(client, scope, "x", { }, RemoteLink.Backoff(30_000, 30_000), wake = { wakes += it }, stableMs = 100)
        try {
            val first = accept()
            l.configure(endpoint())
            first.next()
            Thread.sleep(250)
            val second = accept()
            first.ws!!.close(1001, "riavvio")
            assertEquals("hello", second.next().getString("t"))
            assertEquals(listOf(RemoteLink.CONNECT_GRACE_MS), wakes.toList())
        } finally {
            l.stop()
        }
    }

    @Test fun `caduta subito dopo l apertura, attesa crescente con il wakelock`() {
        val wakes = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val l = RemoteLink(client, scope, "x", { }, RemoteLink.Backoff(50, 200), wake = { wakes += it }, stableMs = 60_000)
        try {
            val first = accept()
            l.configure(endpoint())
            first.next()
            val second = accept()
            first.ws!!.close(1001, "via")
            assertEquals("hello", second.next().getString("t"))
            assertEquals(listOf(50L + RemoteLink.CONNECT_GRACE_MS), wakes.toList())
        } finally {
            l.stop()
        }
    }

    @Test fun `token rifiutato senza wakelock`() {
        server.enqueue(MockResponse().setResponseCode(401))
        val wakes = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val l = RemoteLink(client, scope, "x", { }, RemoteLink.Backoff(50, 200), authRetryMs = 60_000, wake = { wakes += it })
        try {
            l.configure(endpoint())
            val until = System.currentTimeMillis() + 3_000
            while (l.status.value != RemoteLink.Status.AUTH_FAILED && System.currentTimeMillis() < until) Thread.sleep(10)
            assertEquals(RemoteLink.Status.AUTH_FAILED, l.status.value)
            assertTrue(wakes.isEmpty())
        } finally {
            l.stop()
        }
    }
}
