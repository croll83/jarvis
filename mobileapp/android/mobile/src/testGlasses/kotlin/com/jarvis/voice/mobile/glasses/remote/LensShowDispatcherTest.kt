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
    private val acks = mutableListOf<ShowAck>()
    private val fetched = mutableListOf<String>()

    private val d = LensShowDispatcher(object : LensShowDispatcher.Env {
        override fun enabled() = enabled
        override fun fetch(id: String): RemoteApi.ShowFetch { fetched += id; return fetch }
        override fun glasses() = view
        override fun show(content: LensContent, id: String): Boolean {
            shown += content to id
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
}
