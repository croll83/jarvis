package com.jarvis.voice.mobile.glasses.remote

import com.jarvis.voice.glasses.LensContent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Mostra sugli occhiali" lato telefono (DESIGN-fase3-4.md 5.3): ogni motivo dell'ack, e `shown` con `lat_ms`. */
class LensShowDispatcherTest {

    private var now = 10_000L
    private var enabled = true
    private var fetch: RemoteApi.ShowFetch = RemoteApi.ShowFetch.Ok(JSONObject("""{"v":1,"kind":"card","title":"Spesa","body":"Latte, pane"}"""))
    private var view = LensShowDispatcher.GlassesView(known = true, connected = true, hingeOpen = true, worn = true)
    private var lensOk = true
    private val shown = mutableListOf<Pair<LensContent, String>>()
    private val waits = mutableListOf<Long>()
    private val acks = mutableListOf<ShowAck>()
    private val fetched = mutableListOf<String>()

    private val d = LensShowDispatcher(object : LensShowDispatcher.Env {
        override fun enabled() = enabled
        override fun fetch(id: String): RemoteApi.ShowFetch { fetched += id; return fetch }
        override fun glasses() = view
        override fun show(content: LensContent, id: String, waitMs: Long): Boolean {
            shown += content to id
            waits += waitMs
            now += 1_840
            return lensOk
        }
        override fun ack(ack: ShowAck) { acks += ack }
    }, clock = { now })

    private fun run(): ShowAck {
        val a = d.run("s1", receivedAt = now)
        assertEquals(a, acks.last())
        return a
    }

    @Test fun shown_withLatency() {
        val a = run()
        assertTrue(a.ok)
        assertEquals(1_840L, a.latMs)
        assertEquals("Spesa", shown.single().first.title)
        assertEquals("s1", shown.single().second)
        assertEquals("shown", a.toJson().getString("result"))
    }

    @Test fun disabled_withoutFetching() {
        enabled = false
        assertEquals(ShowAck.DISABLED, run().reason)
        assertTrue(fetched.isEmpty())
    }

    @Test fun fetchFailures() {
        fetch = RemoteApi.ShowFetch.Failed("SocketTimeoutException")
        assertEquals(ShowAck.FETCH_FAILED, run().reason)
        fetch = RemoteApi.ShowFetch.Unauthorized
        assertEquals(ShowAck.FETCH_FAILED, run().reason)
        fetch = RemoteApi.ShowFetch.Gone
        assertEquals(ShowAck.EXPIRED, run().reason)
        assertTrue(shown.isEmpty())
    }

    @Test fun badContent() {
        fetch = RemoteApi.ShowFetch.Ok(JSONObject("""{"v":1,"kind":"card","title":"t","body":"x","url":"http://evil"}"""))
        assertEquals(ShowAck.BAD_CONTENT, run().reason)
        assertTrue(shown.isEmpty())
    }

    @Test fun glassesChecks() {
        view = view.copy(connected = false)
        assertEquals(ShowAck.GLASSES_DISCONNECTED, run().reason)
        view = view.copy(connected = true, hingeOpen = false)
        assertEquals(ShowAck.FOLDED, run().reason)
        view = view.copy(hingeOpen = true, worn = false)
        assertEquals(ShowAck.NOT_WORN, run().reason)
        assertTrue(shown.isEmpty())
        // stato sconosciuto: si prova lo stesso
        view = LensShowDispatcher.GlassesView(known = false, connected = false, hingeOpen = null, worn = null)
        assertTrue(run().ok)
    }

    @Test fun lensFailed() {
        lensOk = false
        val a = run()
        assertEquals(ShowAck.LENS_FAILED, a.reason)
        assertEquals(false, a.toJson().getBoolean("ok"))
        assertEquals("lens_failed", a.toJson().getString("reason"))
    }

    @Test fun ackCarriesFcmPriorityAndLatency() {
        // glasses-remote logga prio e avvisa se è normal: senza, le prove F8 e F9 non si misurano
        val a = d.run("s2", receivedAt = now, meta = PushMeta(PushMeta.NORMAL, 350))
        val j = a.toJson()
        assertEquals("normal", j.getString("prio"))
        assertEquals(350L, j.getLong("fcm_lat_ms"))
        enabled = false
        val f = d.run("s3", receivedAt = now, meta = PushMeta(PushMeta.HIGH, null)).toJson()
        assertEquals("high", f.getString("prio"))
        assertTrue(!f.has("fcm_lat_ms"))
        assertTrue(!ShowAck.shown("x", 1).toJson().has("prio"))
    }

    @Test fun lensWaitCountsFromTheFcmReceipt() {
        // Da freddo il tempo passato prima della lente (processo, scaricamento) si toglie dall'attesa
        val received = now
        now += 3_000
        assertEquals(LensShowDispatcher.SHOW_DEADLINE_MS - 3_000, d.lensWaitMs(received))
        now += 20_000
        assertEquals(LensShowDispatcher.MIN_WAIT_MS, d.lensWaitMs(received))
        run()  // ricevuto adesso: tutta l'attesa
        assertEquals(LensShowDispatcher.SHOW_DEADLINE_MS, waits.last())
    }
}
