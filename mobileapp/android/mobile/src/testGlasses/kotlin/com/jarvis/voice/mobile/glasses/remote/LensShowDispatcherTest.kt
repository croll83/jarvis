package com.jarvis.voice.mobile.glasses.remote

import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.LensContent
import com.jarvis.voice.mobile.glasses.nav.GeoPoint
import com.jarvis.voice.mobile.glasses.nav.NavComputing
import com.jarvis.voice.mobile.glasses.nav.NavDestination
import com.jarvis.voice.mobile.glasses.nav.NavEvent
import com.jarvis.voice.mobile.glasses.nav.NavFavorite
import com.jarvis.voice.mobile.glasses.nav.NavHere
import com.jarvis.voice.mobile.glasses.nav.NavOutcome
import com.jarvis.voice.mobile.glasses.nav.NavPlace
import com.jarvis.voice.mobile.glasses.nav.NavRequest
import com.jarvis.voice.mobile.glasses.nav.NavSearchResult
import com.jarvis.voice.mobile.glasses.nav.NavState
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.glasses.nav.NavVoiceFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Mostra sugli occhiali" lato telefono (DESIGN-fase3-4.md 5.3): ogni motivo dell'ack, e `shown` con `lat_ms`. */
class LensShowDispatcherTest {

    private var now = 10_000L
    private var enabled = true
    private var navEnabled = true
    private var fetch: RemoteApi.ShowFetch = RemoteApi.ShowFetch.Ok(JSONObject("""{"v":1,"kind":"card","title":"Spesa","body":"Latte, pane"}"""))
    private var view = LensShowDispatcher.GlassesView(known = true, connected = true, hingeOpen = true, worn = true)
    private var lensOk = true
    private val shown = mutableListOf<Pair<LensContent, String>>()
    private val waits = mutableListOf<Long>()
    private val acks = mutableListOf<ShowAck>()
    private val fetched = mutableListOf<String>()

    private val d = LensShowDispatcher(object : LensShowDispatcher.Env {
        override fun enabled() = enabled
        override fun navEnabled() = navEnabled
        override fun nav(req: NavRequest, show: NavVoiceFlow.Show): NavOutcome {
            navRuns += req.op.wire
            return voice.run(req, show.lensWaitMs, show)
        }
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
        navEnabled = false
        assertEquals(ShowAck.DISABLED, run().reason)
        assertTrue(fetched.isEmpty())
        // solo "Contenuti" spenta: il contenuto si scarica (potrebbe essere una navigazione), poi disabled
        navEnabled = true
        assertEquals(ShowAck.DISABLED, run().reason)
        assertEquals(1, fetched.size)
        assertTrue(shown.isEmpty())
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

    // ── navigazione a voce: kind "nav" (DESIGN-nav-voce.md 3.3.2) ──

    private val navRuns = mutableListOf<String>()
    private val searches = mutableListOf<String>()
    private var places: List<NavPlace> = listOf(
        NavPlace("ChIJx", "Farmacia Centrale", GeoPoint(45.4672, 9.19), "Via Roma 3, Milano"),
        NavPlace("ChIJy", "Farmacia Garibaldi", GeoPoint(45.4716, 9.19), "Corso Garibaldi 50, Milano"),
    )
    private var lensState = NavVoiceFlow.Lens.SHOWN
    private var engine: NavState = NavState.Idle
    private var engineId = 0L
    /** Stato del motore dopo un avvio (null = subito in guida). */
    private var engineStays: ((String, NavTravelMode) -> NavState)? = null
    private var pickCard: LensCard? = null

    /** NavVoiceFlow vero con un ambiente finto: l'orologio è quello del dispatcher. */
    private val voice = NavVoiceFlow(object : NavVoiceFlow.Env {
        override fun now() = now
        override fun wallNow() = 1_765_800_000_000L
        override fun sleep(ms: Long) { now += ms }
        override fun schedule(delayMs: Long, block: () -> Unit) {}
        override fun enabled() = navEnabled
        override fun readiness(): String? = null
        override fun fix(waitMs: Long) = NavHere(GeoPoint(45.4642, 9.19), 15f, 3)
        override fun matchFavorites(query: String): List<NavFavorite> = emptyList()
        override fun search(query: String, near: GeoPoint, nearby: Boolean, openNow: Boolean, timeoutMs: Long): NavSearchResult {
            searches += query
            return NavSearchResult.Found(places)
        }
        override fun engineState() = engine
        override fun navId() = engineId
        override fun computing(): NavComputing? = null
        override fun startEngine(destination: NavDestination, mode: NavTravelMode) {
            engineId++
            engineStays?.let { engine = it(destination.label, mode); return }
            engine = NavState.Guiding(destination.label, mode, step = null, distanceToStepM = null, timeToStepS = null,
                remainingDistanceM = 900, remainingTimeS = 600, etaEpochMs = null, startedAtMs = 0, updatedAtMs = 0)
        }
        override fun stopEngine() { engine = NavState.Idle }
        override fun saveMode(mode: NavTravelMode) {}
        override fun controls() = true
        override fun showPick(card: LensCard?) { pickCard = card }
        override fun lensState(tag: String) = lensState
        override fun worn() = view.worn
        override fun notice(title: String, ms: Long) {}
        override fun needsPhone(destination: NavDestination, mode: NavTravelMode) {}
        override fun onEvent(event: NavEvent) {}
        override fun fgsLocation() = false
        override fun foreground() = false
        override fun log(line: String) {}
    }, newId = { "k3f9a2" })

    private fun navContent(nav: String) {
        fetch = RemoteApi.ShowFetch.Ok(JSONObject("""{"v":1,"kind":"nav","nav":$nav,"ttl_s":45}"""))
    }

    @Test fun nav_listaSullaLente_ackConIlBlocco() {
        navContent("""{"op": "search", "query": "farmacia", "nearby": true, "open_now": true}""")
        val a = run()
        assertTrue(a.ok)
        val j = a.toJson()
        assertEquals("shown", j.getString("result"))
        val nav = j.getJSONObject("nav")
        assertEquals("search", nav.getString("op"))
        assertEquals("ok", nav.getString("status"))
        assertEquals("list", nav.getString("stage"))
        assertEquals("shown", nav.getString("lens"))
        assertTrue(nav.getBoolean("worn"))
        assertEquals("k3f9a2", nav.getString("pick"))
        assertEquals(2, nav.getJSONArray("results").length())
        assertEquals("navpick:k3f9a2", pickCard!!.tag)
        // il contenuto non passa da pushContent: la card è della scelta
        assertTrue(shown.isEmpty())
        // nel log dell'ack niente nomi né query
        assertFalse(a.logText().contains("Farmacia") || a.logText().contains("farmacia"))
    }

    @Test fun nav_ricercaFattaAncheConNotWorn() {
        navContent("""{"op":"search","query":"farmacia"}""")
        view = view.copy(worn = false)
        val a = run()
        assertFalse(a.ok)
        assertEquals(ShowAck.NOT_WORN, a.reason)
        assertEquals(listOf("farmacia"), searches)
        val nav = a.toJson().getJSONObject("nav")
        // stesso schema dell'esempio di 3.3.2
        assertEquals("ok", nav.getString("status"))
        assertEquals("none", nav.getString("stage"))
        assertEquals("none", nav.getString("lens"))
        assertFalse(nav.getBoolean("worn"))
        assertEquals("k3f9a2", nav.getString("pick"))
        assertEquals("ChIJx", nav.getJSONArray("results").getJSONObject(0).getString("place_id"))
        assertNull(pickCard)
        // scollegati e piegati: stessi motivi di sempre, sempre dopo la ricerca
        view = view.copy(worn = true, connected = false)
        assertEquals(ShowAck.GLASSES_DISCONNECTED, run().reason)
        view = view.copy(connected = true, hingeOpen = false)
        assertEquals(ShowAck.FOLDED, run().reason)
        assertEquals(3, searches.size)
        // "Contenuti di Jarvis sulla lente" spenta: ricerca sì, lente no
        view = view.copy(hingeOpen = true)
        enabled = false
        val off = run()
        assertEquals(ShowAck.DISABLED, off.reason)
        assertEquals(4, searches.size)
        assertTrue(off.toJson().has("nav"))
    }

    @Test fun nav_disabledSenzaRicerca() {
        navContent("""{"op":"search","query":"farmacia"}""")
        navEnabled = false
        val a = run()
        assertEquals(ShowAck.DISABLED, a.reason)
        assertTrue(searches.isEmpty())
        assertTrue(navRuns.isEmpty())
        assertFalse(a.toJson().has("nav"))
    }

    @Test fun nav_failed() {
        navContent("""{"op":"choose","n":1,"pick":"k3f9a2"}""")
        val a = run()
        assertEquals(ShowAck.NAV_FAILED, a.reason)
        val j = a.toJson()
        assertEquals("nav_failed", j.getString("reason"))
        assertJson(j.getJSONObject("nav"), (JSONObject("""{"op":"choose","status":"no_pick","stage":"none","lens":"none"}""")))
    }

    @Test fun nav_done_perLeOpSenzaLente() {
        navContent("""{"op":"status"}""")
        view = view.copy(worn = false)
        val a = run()
        assertTrue(a.ok)
        assertEquals("done", a.toJson().getString("result"))
        assertEquals("idle", a.toJson().getJSONObject("nav").getJSONObject("state").getString("state"))
        // start della scelta aperta senza occhiali addosso: parte lo stesso
        navContent("""{"op":"search","query":"farmacia"}""")
        assertEquals(ShowAck.NOT_WORN, run().reason)
        navContent("""{"op":"start","n":2,"pick":"k3f9a2"}""")
        val s = run()
        assertTrue(s.ok)
        assertEquals("done", s.toJson().getString("result"))
        assertEquals("started", s.toJson().getJSONObject("nav").getString("stage"))
        navContent("""{"op":"stop"}""")
        assertEquals("stopped", run().toJson().getJSONObject("nav").getString("stage"))
        navContent("""{"op":"stop"}""")
        assertEquals(ShowAck.NAV_FAILED, run().reason)
    }

    @Test fun nav_giaInCalcolo_doneConFaseRouting() {
        // Il motore resta in calcolo: "avvia" di nuovo non è un errore né un secondo avvio. Per i server
        // (che scartano uno status sconosciuto) il blocco è `ok` con fase `routing`
        engineStays = { label, mode -> NavState.Routing(label, mode) }
        navContent("""{"op":"search","query":"farmacia"}""")
        run()
        navContent("""{"op":"start","n":1}""")
        assertEquals("routing", run().toJson().getJSONObject("nav").getString("stage"))
        navContent("""{"op":"start"}""")
        val a = run()
        assertTrue(a.ok)
        assertEquals("done", a.toJson().getString("result"))
        assertEquals("ok", a.toJson().getJSONObject("nav").getString("status"))
        assertEquals("routing", a.toJson().getJSONObject("nav").getString("stage"))
        assertEquals(1L, engineId)
    }

    @Test fun nav_deferredDietroLaManovra() {
        navContent("""{"op":"search","query":"farmacia"}""")
        lensState = NavVoiceFlow.Lens.DEFERRED
        val a = run()
        assertTrue(a.ok)
        assertEquals("deferred", a.toJson().getString("result"))
        assertEquals("pending", a.toJson().getJSONObject("nav").getString("lens"))
        // resta aperta: compare dopo la svolta
        assertTrue(pickCard != null)
    }

    @Test fun nav_scadenza_listaChiusaELensFailed() {
        navContent("""{"op":"search","query":"farmacia"}""")
        lensState = NavVoiceFlow.Lens.PENDING
        val received = now
        val a = d.run("s1", receivedAt = received)
        assertEquals(ShowAck.LENS_FAILED, a.reason)
        // entro i 10 s dalla ricezione FCM
        assertTrue(now - received <= LensShowDispatcher.SHOW_DEADLINE_MS)
        val nav = a.toJson().getJSONObject("nav")
        assertEquals("none", nav.getString("stage"))
        assertEquals("none", nav.getString("lens"))
        assertFalse(nav.has("pick"))
        assertEquals(2, nav.getJSONArray("results").length())
        // niente lista tardiva
        assertNull(pickCard)
    }

    @Test fun nav_contenutoNonValido() {
        navContent("""{"op":"choose","n":5}""")
        assertEquals(ShowAck.BAD_CONTENT, run().reason)
        assertTrue(navRuns.isEmpty())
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

    /** Stesso JSON a meno dell'ordine delle chiavi (il JSONObject di android.jar non ha similar). */
    private fun assertJson(actual: JSONObject, expected: JSONObject) {
        fun canon(v: Any?): Any? = when (v) {
            is JSONObject -> v.keys().asSequence().toList().sorted().associateWith { canon(v.opt(it)) }
            is org.json.JSONArray -> (0 until v.length()).map { canon(v.opt(it)) }
            JSONObject.NULL, null -> null
            is Number -> v.toDouble()
            else -> v
        }
        org.junit.Assert.assertEquals(canon(expected), canon(actual))
    }
}
