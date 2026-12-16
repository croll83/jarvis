package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.glasses.GlassesInput
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.shared.hub.HubClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Navigazione avviata a voce lato app (DESIGN-nav-voce.md 3.4): ricerca, lista, risultato chiaro,
 * scelta, avvio, scadenze, op senza scelta, `needs_phone`, nessuna coordinata. Tempo finto: le
 * attese avanzano l'orologio.
 */
class NavVoiceTest {

    /** Punto di partenza con cifre riconoscibili, per cercarle nei JSON e nei log. */
    private val here = GeoPoint(45.123456, 9.654321)
    private fun north(m: Int) = GeoPoint(here.lat + m / 111_195.0, here.lng)

    private inner class Env : NavVoiceFlow.Env {
        var t = 1_000_000L
        var wall = 1_765_800_000_000L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        var enabled = true
        var ready: String? = null
        var fix: NavHere? = NavHere(here, 18f, 4)
        var favorites = emptyList<NavFavorite>()
        var result: NavSearchResult = NavSearchResult.Found(emptyList())
        val searches = mutableListOf<String>()
        var state: NavState = NavState.Idle
        var id = 0L
        /** Cosa fa il motore all'avvio: di default va subito in guida. */
        var onStart: (NavDestination, NavTravelMode) -> Unit = { d, m -> id++; state = guiding(d.label, m) }
        val starts = mutableListOf<Pair<NavDestination, NavTravelMode>>()
        var stops = 0
        var saved: NavTravelMode? = null
        var card: LensCard? = null
        var lens: (String) -> NavVoiceFlow.Lens = { NavVoiceFlow.Lens.SHOWN }
        var worn: Boolean? = true
        val notices = mutableListOf<String>()
        val needs = mutableListOf<NavDestination>()
        val events = mutableListOf<NavEvent>()
        val logs = mutableListOf<String>()

        override fun now() = t
        override fun wallNow() = wall
        override fun sleep(ms: Long) { t += ms }
        override fun schedule(delayMs: Long, block: () -> Unit) { tasks += (t + delayMs) to block }
        override fun enabled() = enabled
        override fun readiness() = ready
        override fun fix(waitMs: Long) = fix
        override fun matchFavorites(query: String) = NavDestinations.matchFavorites(favorites, query)
        override fun search(query: String, near: GeoPoint, nearby: Boolean, openNow: Boolean, timeoutMs: Long): NavSearchResult {
            searches += "$query|$nearby|$openNow|$timeoutMs"
            return result
        }
        override fun engineState() = state
        override fun navId() = id
        var computing: NavComputing? = null
        override fun computing() = computing.takeIf { state is NavState.Routing }
        /** Lettura insieme di stato e numero (null = quella di default). */
        var snapshot: (() -> Pair<NavState, Long>)? = null
        override fun engineSnapshot() = snapshot?.invoke() ?: (state to id)
        override fun startEngine(destination: NavDestination, mode: NavTravelMode) {
            starts += destination to mode
            onStart(destination, mode)
        }
        override fun stopEngine() { stops++; state = NavState.Idle }
        override fun saveMode(mode: NavTravelMode) { saved = mode }
        override fun controls() = true
        override fun showPick(card: LensCard?) { this.card = card }
        override fun lensState(tag: String) = lens(tag)
        override fun worn() = worn
        override fun notice(title: String, ms: Long) { notices += title }
        override fun needsPhone(destination: NavDestination, mode: NavTravelMode) { needs += destination }
        override fun onEvent(event: NavEvent) { events += event }
        override fun fgsLocation() = false
        override fun foreground() = false
        override fun log(line: String) { logs += line }

        /** Esegue i lavori in coda già dovuti (anche quelli che ne mettono altri). */
        fun runDue() {
            while (true) {
                val due = tasks.filter { it.first <= t }
                if (due.isEmpty()) return
                tasks.removeAll(due)
                due.forEach { it.second() }
            }
        }

        fun advance(ms: Long) {
            val end = t + ms
            while (t < end) {
                t = minOf(end, t + 250)
                runDue()
            }
        }
    }

    private fun guiding(label: String, mode: NavTravelMode) = NavState.Guiding(
        destinationLabel = label, travelMode = mode, step = null, distanceToStepM = null, timeToStepS = null,
        remainingDistanceM = 1_120, remainingTimeS = 840, etaEpochMs = null, startedAtMs = 0, updatedAtMs = 0,
    )

    private val env = Env()
    private var ids = 0
    private val nv = NavVoiceFlow(env) { "pick0${++ids}" }
    private val live = NavVoiceFlow.Show(live = true, lensWaitMs = NavVoiceFlow.LENS_WAIT_MS)

    private fun place(n: Int, name: String, m: Int?, address: String = "Via $n, Milano") =
        NavPlace("ChIJ$n", name, m?.let(::north), address)

    private val farmacie = listOf(
        place(1, "Farmacia Centrale", 350, "Via Roma 3, Milano"),
        place(2, "Farmacia Garibaldi", 820, "Corso Garibaldi 50, Milano"),
        place(3, "Farmacia senza posizione", null),
        place(4, "Farmacia Brera", 1_500),
        place(5, "Farmacia Navigli", 2_600),
    )

    private fun search(q: String = "farmacia", args: String = """{"query":"$q","nearby":true,"open_now":true}""", show: NavVoiceFlow.Show = live) =
        nv.runTool("nav_search", JSONObject(args), show)

    private fun tool(name: String, args: String = "{}") = nv.runTool(name, JSONObject(args), live)

    @Test fun listaConQuattroVoci() {
        env.result = NavSearchResult.Found(farmacie)
        val out = search()
        assertTrue(out.ok)
        assertEquals("lista sulla lente", out.output)
        val r = out.result!!
        assertEquals("list", r.getString("stage"))
        assertEquals("shown", r.getString("lens"))
        assertEquals("pick01", r.getString("pick"))
        assertEquals("near", r.getString("mode_why"))
        assertTrue(r.getBoolean("worn"))
        val res = r.getJSONArray("results")
        // cinque da Places, quella senza posizione scartata per prima
        assertEquals(4, res.length())
        assertEquals(listOf("Farmacia Centrale", "Farmacia Garibaldi", "Farmacia Brera", "Farmacia Navigli"),
            (0 until 4).map { res.getJSONObject(it).getString("name") })
        assertEquals(listOf(1, 2, 3, 4), (0 until 4).map { res.getJSONObject(it).getInt("n") })
        val first = res.getJSONObject(0)
        assertEquals(350.0, first.getInt("distance_m").toDouble(), 2.0)
        assertEquals("walking", first.getString("mode"))
        assertEquals(6, first.getInt("eta_min"))
        assertEquals("ChIJ1", first.getString("place_id"))
        assertEquals("Via Roma 3, Milano", first.getString("address"))
        assertFalse(first.has("favorite"))
        assertEquals("driving", res.getJSONObject(1).getString("mode"))
        // opzioni fino a Places, con il tempo della voce
        assertEquals("farmacia|true|true|5000", env.searches.single())
        // card della lista sulla lente
        val card = env.card!!
        assertEquals("navpick:pick01", card.tag)
        assertEquals(LensCard.Kind.LIST, card.kind)
        assertTrue(card.selectable)
        assertEquals(4, card.items.size)
        assertEquals("1 Farmacia Centrale · 350 m", card.items[0])
        assertTrue(env.logs.any { it.startsWith("ricerca: op=search risultati=4 fase=list lente=shown mezzo=walking(near)") })
    }

    @Test fun risultatoChiaro_unico_nomeUguale_preferito() {
        // un solo risultato: subito la conferma
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        var r = search("Duomo", """{"query":"Duomo"}""").result!!
        assertEquals("confirm", r.getString("stage"))
        assertEquals(1, r.getInt("chosen"))
        assertEquals("driving", r.getString("mode"))
        assertEquals("far", r.getString("mode_why"))
        assertEquals("navgo:pick01", env.card!!.tag)
        assertEquals("Navigazione verso Duomo di Milano", env.card!!.title)

        // nome uguale (normalizzato) al primo
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo", 300), place(2, "Duomo Café", 400)))
        r = search("duomo", """{"query":"duomo"}""").result!!
        assertEquals("confirm", r.getString("stage"))
        assertEquals("walking", r.getString("mode"))

        // "Duomo" con "Duomo di Milano" e "Duomo Café": niente somiglianze, la lista
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 300), place(2, "Duomo Café", 400)))
        assertEquals("list", search("Duomo", """{"query":"Duomo"}""").result!!.getString("stage"))

        // preferito: niente Places, niente place_id né coordinate
        env.favorites = listOf(NavFavorite("Casa", north(450)))
        val before = env.searches.size
        r = search("casa", """{"query":"casa"}""").result!!
        assertEquals(before, env.searches.size)
        assertEquals("confirm", r.getString("stage"))
        val v = r.getJSONArray("results").getJSONObject(0)
        assertEquals("Casa", v.getString("name"))
        assertEquals("", v.getString("address"))
        assertFalse(v.has("place_id"))
        // l'hub sa che è il posto giusto; un risultato di Google non ha il campo
        assertEquals(true, v.get("favorite"))
        assertEquals("walking", v.getString("mode"))
        // avvio verso le coordinate del preferito
        assertTrue(tool("nav_start").ok)
        assertTrue(env.starts.last().first is NavDestination.Coordinates)
    }

    @Test fun mezzoDettoVincePerTuttaLaScelta() {
        env.result = NavSearchResult.Found(farmacie)
        val r = search(args = """{"query":"farmacia","mode":"cycling"}""").result!!
        assertEquals("spoken", r.getString("mode_why"))
        val res = r.getJSONArray("results")
        for (i in 0 until res.length()) assertEquals("cycling", res.getJSONObject(i).getString("mode"))
    }

    @Test fun choose_conNumero_eSoloMezzo() {
        env.result = NavSearchResult.Found(farmacie)
        search()
        var out = tool("nav_choose", """{"n":2}""")
        assertEquals("conferma sulla lente", out.output)
        var r = out.result!!
        assertEquals("confirm", r.getString("stage"))
        assertEquals(2, r.getInt("chosen"))
        assertEquals("driving", r.getString("mode"))
        assertEquals(1, r.getJSONArray("results").length())
        assertEquals("Farmacia Garibaldi", r.getJSONArray("results").getJSONObject(0).getString("name"))
        assertEquals("navgo:pick01", env.card!!.tag)
        assertTrue(env.card!!.body.startsWith("In auto · circa"))
        // solo il mezzo: cambia la conferma aperta
        out = tool("nav_choose", """{"mode":"cycling"}""")
        r = out.result!!
        assertEquals("cycling", r.getString("mode"))
        assertEquals("changed", r.getString("mode_why"))
        assertEquals("cycling", r.getJSONArray("results").getJSONObject(0).getString("mode"))
        assertTrue(env.card!!.body.startsWith("In bici"))
        // il mezzo cambiato a voce si salva all'avvio
        assertTrue(tool("nav_start").ok)
        assertEquals(NavTravelMode.CYCLING, env.saved)
        assertEquals(NavTravelMode.CYCLING, env.starts.single().second)
        assertEquals(NavDestination.Place("ChIJ2", "Farmacia Garibaldi"), env.starts.single().first)
    }

    @Test fun start_senzaNumero_eConNumero() {
        env.result = NavSearchResult.Found(farmacie)
        search()
        // lista aperta, start senza n: non si sa quale
        assertEquals("bad_index", tool("nav_start").error)
        // con n: parte subito senza conferma, col mezzo della regola (niente salvataggio)
        val out = tool("nav_start", """{"n":1}""")
        assertTrue(out.ok)
        assertEquals("navigazione avviata", out.output)
        val r = out.result!!
        assertEquals("started", r.getString("stage"))
        assertEquals(1, r.getInt("chosen"))
        assertEquals("walking", r.getString("mode"))
        assertNull(env.saved)
        assertNull(env.card)
        assertEquals(listOf(NavVoiceFlow.NOTICE_STARTED), env.notices)
        // la scelta è chiusa e la guida è appena partita: un altro "vai" non è un errore
        val again = tool("nav_start")
        assertNull(again.error)
        assertEquals("started", again.result!!.getString("stage"))
        assertEquals(1, env.starts.size)
        // con un altro numero, o dopo un minuto, la scelta non c'è più
        assertEquals("no_pick", tool("nav_start", """{"n":2}""").error)
        env.advance(NavVoiceFlow.RECENT_START_MS)
        assertEquals("no_pick", tool("nav_start").error)
        assertTrue(env.logs.any { it.startsWith("avvio: n=1 mezzo=walking replacing=false via=voice fgs_location=false foreground=false") })
    }

    @Test fun start_routingAllaScadenza_poiEventoAllHub() {
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        search("Duomo", """{"query":"Duomo"}""")
        env.onStart = { d, m -> env.id++; env.state = NavState.Routing(d.label, m) }
        val r = tool("nav_start").result!!
        assertEquals("routing", r.getString("stage"))
        // poi la guida parte: nav_event started (la risposta era già partita)
        env.state = guiding("Duomo di Milano", NavTravelMode.DRIVING)
        env.advance(1_000)
        assertEquals(HubClient.NAV_EVENT_STARTED, env.events.single().event)
    }

    @Test fun noPick_dopoLaScadenza_eBadIndex() {
        env.result = NavSearchResult.Found(farmacie.take(2))
        search()
        assertEquals("bad_index", tool("nav_choose", """{"n":3}""").error)
        assertEquals("bad_index", tool("nav_start", """{"n":3}""").error)
        // scadenza della lista: card via, evento expired, poi no_pick
        env.advance(NavVoiceFlow.PICK_LIST_TTL_MS + 500)
        assertNull(env.card)
        assertEquals(HubClient.NAV_EVENT_EXPIRED, env.events.last().event)
        assertTrue(env.logs.contains("scaduta: fase=list"))
        assertEquals("no_pick", tool("nav_choose", """{"n":1}""").error)
        assertEquals("no_pick", tool("nav_start", """{"n":1}""").error)
    }

    @Test fun ttlRinnovatoDalloSwipe_eTrattenutoDietroLaManovra() {
        env.result = NavSearchResult.Found(farmacie)
        search()
        env.advance(40_000)
        assertTrue(nv.onFocus(GlassesInput.Direction.DOWN))
        assertEquals(1, env.card!!.focus)
        env.advance(40_000)
        assertNotNull(env.card)
        nv.holdTtl(10_000)
        env.advance(10_000)
        assertNotNull(env.card)
        env.advance(6_000)
        assertNull(env.card)
    }

    @Test fun pickVecchiaDopoUnaRicercaNuova() {
        env.result = NavSearchResult.Found(farmacie)
        search()
        search()
        assertEquals("no_pick", nv.run(NavRequest(NavOp.CHOOSE, n = 1, pick = "pick01"), 8_000, live).status)
        assertEquals("ok", nv.run(NavRequest(NavOp.CHOOSE, n = 1, pick = "pick02"), 8_000, live).status)
    }

    @Test fun replace_conLaGuidaInCorso_eStopChiudeSoloLaDomanda() {
        env.state = guiding("Duomo di Milano", NavTravelMode.WALKING)
        env.id = 7
        env.result = NavSearchResult.Found(listOf(place(1, "Stazione Centrale", 3_000)))
        val r = search("Stazione Centrale", """{"query":"Stazione Centrale"}""").result!!
        assertEquals("replace", r.getString("stage"))
        assertEquals("cambio di destinazione sulla lente", search("Stazione Centrale", """{"query":"Stazione Centrale"}""").output)
        val cur = nv.run(NavRequest(NavOp.SEARCH, "Stazione Centrale"), 8_000, live).toJson().getJSONObject("current")
        assertEquals("Duomo di Milano", cur.getString("destination"))
        assertEquals("walking", cur.getString("mode"))
        assertEquals("Cambio destinazione?", env.card!!.title)
        assertTrue(env.card!!.body.contains("Ora: verso Duomo di Milano"))
        // "no" a voce: nav_stop chiude solo la domanda, la guida continua
        val stop = tool("nav_stop")
        assertTrue(stop.ok)
        assertEquals("none", stop.result!!.getString("stage"))
        assertEquals(0, env.stops)
        assertNull(env.card)
        assertTrue(env.state is NavState.Guiding)
        // la guida continua: lo stop lo dice con `current`
        assertEquals("Duomo di Milano", stop.result!!.getJSONObject("current").getString("destination"))
        // stop di nuovo, senza scelta: ferma la navigazione
        val stop2 = tool("nav_stop").result!!
        assertEquals("stopped", stop2.getString("stage"))
        assertEquals(1, env.stops)
    }

    @Test fun listaDuranteLaGuida_stopChiudeSoloLaLista() {
        // review del 15/12, punto 1: "no, lascia stare" su una lista aperta durante la guida
        env.state = guiding("Duomo di Milano", NavTravelMode.WALKING)
        env.id = 3
        env.result = NavSearchResult.Found(farmacie)
        val r = search().result!!
        assertEquals("list", r.getString("stage"))
        assertEquals("Duomo di Milano", r.getJSONObject("current").getString("destination"))
        val stop = tool("nav_stop").result!!
        assertEquals("none", stop.getString("stage"))
        assertEquals("Duomo di Milano", stop.getJSONObject("current").getString("destination"))
        assertEquals(0, env.stops)
        assertNull(env.card)
        assertTrue(env.state is NavState.Guiding)
        // anche la conferma scelta con la band durante la guida: chiude solo la scelta
        search()
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        assertEquals("Cambio destinazione?", env.card!!.title)
        assertEquals("none", tool("nav_stop").result!!.getString("stage"))
        assertEquals(0, env.stops)
        // poi "ferma la navigazione": senza scelta aperta ferma il motore
        assertEquals("stopped", tool("nav_stop").result!!.getString("stage"))
        assertEquals(1, env.stops)
    }

    @Test fun permessoMancante_eStartFailed_nonNeedsPhone() {
        // review del 15/12, punto 3: il permesso non si risolve sbloccando il telefono
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        search("Duomo", """{"query":"Duomo"}""")
        env.onStart = { _, _ -> env.id++; env.state = NavState.Error(NavError.LOCATION_PERMISSION, "Permesso di posizione precisa mancante") }
        val out = tool("nav_start")
        assertEquals("start_failed", out.error)
        assertEquals("Permesso di posizione precisa mancante", out.result!!.getString("message"))
        assertTrue(env.needs.isEmpty())
        assertTrue(env.notices.contains(NavVoiceFlow.NOTICE_FAILED))
    }

    @Test fun avvio_decideSulloSnapshotDiStatoENumero() {
        // review del 15/12, punto 5: numero nuovo con lo stato vecchio (guida di prima) non è "partita"
        env.state = guiding("Duomo di Milano", NavTravelMode.WALKING)
        env.id = 5
        env.result = NavSearchResult.Found(listOf(place(1, "Stazione Centrale", 3_000)))
        search("Stazione Centrale", """{"query":"Stazione Centrale"}""")
        // il motore ha cambiato numero ma lo stato letto insieme è ancora quello di prima, poi fallisce
        env.onStart = { _, _ -> env.id++ }
        var reads = 0
        env.snapshot = { if (++reads < 5) (env.state to 5L) else (NavState.Error(NavError.SDK, "Errore del navigatore (9)") to env.id) }
        val out = tool("nav_start")
        assertEquals("start_failed", out.error)
    }

    @Test fun sceltaSuListaNascosta_poiOcchialiIndossati_motivoLensFailed() {
        // review del 15/12, punto 4: catena "mostra sugli occhiali", lista senza lente e poi scegli 2
        env.result = NavSearchResult.Found(farmacie)
        var gate: String? = "not_worn"
        val chain = NavVoiceFlow.Show(live = false, lensWaitMs = 2_000, gate = { gate }, closeIfLate = true)
        val r = nv.run(NavRequest(NavOp.SEARCH, "farmacia"), 8_000, chain)
        assertEquals("not_worn", r.lensReason)
        gate = null
        val c = nv.run(NavRequest(NavOp.CHOOSE, n = 2), 8_000, chain)
        assertEquals(NavVoiceFlow.REASON_LENS_FAILED, c.lensReason)
    }

    @Test fun stopEStatusSenzaScelta() {
        assertEquals("not_navigating", tool("nav_stop").error)
        var st = tool("nav_status")
        assertTrue(st.ok)
        assertEquals("stato della navigazione", st.output)
        assertEquals("idle", st.result!!.getJSONObject("state").getString("state"))
        env.state = guiding("Duomo di Milano", NavTravelMode.WALKING).copy(etaEpochMs = null)
        st = tool("nav_status")
        val s = st.result!!.getJSONObject("state")
        assertEquals("guiding", s.getString("state"))
        assertEquals(1_120, s.getInt("remaining_m"))
        assertEquals(840, s.getInt("remaining_s"))
        assertTrue(s.getString("eta").matches(Regex("\\d\\d:\\d\\d")))
        assertFalse(st.result!!.has("pick"))
        // una lista aperta senza guida: stop la chiude e basta
        env.state = NavState.Idle
        env.result = NavSearchResult.Found(farmacie)
        search()
        assertEquals("none", tool("nav_stop").result!!.getString("stage"))
        assertNull(env.card)
        assertEquals(0, env.stops)
    }

    @Test fun needsPhone_dopoErrorNoLocation() {
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        search("Duomo", """{"query":"Duomo"}""")
        env.onStart = { _, _ -> env.id++; env.state = NavState.Error(NavError.NO_LOCATION, "Nessuna posizione") }
        val out = tool("nav_start")
        assertEquals("needs_phone", out.error)
        assertEquals("needs_phone", out.result!!.getString("status"))
        assertEquals(1, env.needs.size)
        assertTrue(env.notices.contains(NavVoiceFlow.NOTICE_NEEDS_PHONE))
        // nella risposta, non come evento
        assertTrue(env.events.none { it.event == HubClient.NAV_EVENT_START_FAILED })
    }

    @Test fun needsPhone_dallaBand_arrivaComeEvento() {
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        search("Duomo", """{"query":"Duomo"}""")
        env.onStart = { d, m -> env.id++; env.state = NavState.Routing(d.label, m) }
        env.advance(1_000)
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        env.advance(2_000)
        env.state = NavState.Error(NavError.NO_LOCATION, "Nessuna posizione")
        env.advance(1_000)
        val e = env.events.last()
        assertEquals(HubClient.NAV_EVENT_START_FAILED, e.event)
        assertEquals("needs_phone", e.status)
        assertEquals(1, env.needs.size)
        // dopo 8 s non controlla più
        env.advance(10_000)
        assertEquals(1, env.needs.size)
    }

    @Test fun gestiDallaLente_sceltaMezzoAvvioAnnulla() {
        env.result = NavSearchResult.Found(farmacie)
        search()
        nv.onFocus(GlassesInput.Direction.DOWN)
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        assertEquals("navgo:pick01", env.card!!.tag)
        var e = env.events.last()
        assertEquals(HubClient.NAV_EVENT_CHOSEN, e.event)
        assertEquals(2, e.n)
        assertEquals("neural_band", e.via)
        // swipe sulla conferma: auto -> piedi
        assertTrue(nv.onFocus(GlassesInput.Direction.RIGHT))
        e = env.events.last()
        assertEquals(HubClient.NAV_EVENT_MODE, e.event)
        assertEquals(NavTravelMode.WALKING, e.mode)
        assertTrue(env.card!!.body.startsWith("A piedi"))
        assertTrue(env.logs.contains("mezzo: driving -> walking (swipe)"))
        // pinch: parte, evento started dal controllo
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        env.advance(600)
        assertEquals(HubClient.NAV_EVENT_STARTED, env.events.last().event)
        assertEquals(NavTravelMode.WALKING, env.starts.single().second)
        assertEquals(NavTravelMode.WALKING, env.saved)

        // arrivo: nav_event arrived per la navigazione partita dalla scelta della live
        env.state = NavState.Arrived("Farmacia Garibaldi", env.t)
        nv.onEngineState(env.state, env.id)
        assertEquals(HubClient.NAV_EVENT_ARRIVED, env.events.last().event)
        assertEquals(2, env.events.last().n)
        nv.onEngineState(env.state, env.id)
        assertEquals(1, env.events.count { it.event == HubClient.NAV_EVENT_ARRIVED })
        env.state = guiding("Farmacia Garibaldi", NavTravelMode.WALKING)

        // annulla col medio sulla lista
        search()
        assertTrue(nv.onCancel(HubClient.VIA_NEURAL_BAND, "medio"))
        assertEquals(HubClient.NAV_EVENT_CANCELLED, env.events.last().event)
        assertNull(env.card)
        assertFalse(nv.onCancel(HubClient.VIA_NEURAL_BAND, "medio"))
        assertTrue(env.logs.contains("annullata: fase=list via=medio"))
    }

    @Test fun senzaLente_laRicercaVaLoStesso_sceltaAVoce() {
        env.result = NavSearchResult.Found(farmacie)
        val show = live.copy(gate = { "not_worn" })
        val r = search(show = show).result!!
        assertEquals("none", r.getString("lens"))
        assertEquals("list", r.getString("stage"))
        assertEquals(4, r.getJSONArray("results").length())
        assertNull(env.card)
        assertFalse(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        assertTrue(tool("nav_start", """{"n":2}""").ok)
    }

    @Test fun lenteInArrivo_ePendingDopoLAttesa() {
        env.result = NavSearchResult.Found(farmacie)
        env.lens = { NavVoiceFlow.Lens.PENDING }
        val t0 = env.t
        val r = search().result!!
        assertEquals("pending", r.getString("lens"))
        assertTrue(env.t - t0 <= NavVoiceFlow.NAV_TOOL_BUDGET_MS)
        assertNotNull(env.card)
        env.lens = { NavVoiceFlow.Lens.DEFERRED }
        assertEquals("pending", tool("nav_choose", """{"n":1}""").result!!.getString("lens"))
    }

    @Test fun erroriPrimaDellaRicerca() {
        env.fix = null
        assertEquals("no_location", search().error)
        assertTrue(env.searches.isEmpty())
        env.fix = NavHere(here, 10f, 1)
        env.result = NavSearchResult.Failed("Quota della ricerca Google esaurita", 429)
        val f = search()
        assertEquals("search_failed", f.error)
        assertEquals("Quota della ricerca Google esaurita", f.result!!.getString("message"))
        env.result = NavSearchResult.Found(emptyList())
        assertEquals("no_results", search().error)
        env.ready = NavStatus.TERMS
        assertEquals("terms", search().error)
        env.enabled = false
        assertEquals("disabled", search().error)
        assertEquals("disabled", search().result!!.getString("status"))
        env.enabled = true
        env.ready = null
        assertEquals("bad_args", tool("nav_choose", "{}").error)
        assertEquals("bad_args", tool("nav_choose", "{}").result!!.getString("status"))
    }

    @Test fun nessunaCoordinataNeiJsonNeiToStringNeiLog() {
        env.favorites = listOf(NavFavorite("Casa", north(450)))
        env.result = NavSearchResult.Found(farmacie)
        val outs = listOf(
            search(), tool("nav_choose", """{"n":2}"""), tool("nav_choose", """{"mode":"walking"}"""),
            search("casa", """{"query":"casa"}"""), tool("nav_start"), tool("nav_status"), tool("nav_stop"),
        )
        val text = outs.joinToString("\n") { "${it.result} $it" } + env.logs.joinToString("\n") +
            env.events.joinToString("\n") + env.starts.joinToString("\n")
        for (digits in listOf("45.12", "9.65", "45,12", "9,65")) assertFalse("coordinate in: $text", text.contains(digits))
        // nei log niente query, nomi, indirizzi, place id
        val logs = env.logs.joinToString("\n")
        for (s in listOf("farmacia", "Farmacia", "Via Roma", "ChIJ", "casa", "Casa")) assertFalse("$s nel log: $logs", logs.contains(s))
    }

    // ── preferiti prima di Google (0.9.0) ────────────────────────────────────

    private val casaAlbani = NavFavorite("Casa Albani", north(5_000), type = NavFavoriteType.HOME, placeId = "ChIJcasa")
    private val casaMare = NavFavorite("Casa al mare", north(90_000), type = NavFavoriteType.HOME)
    private val sede = NavFavorite("Via Torino", north(3_000), type = NavFavoriteType.WORK)

    private fun ask(q: String, mode: String? = null): JSONObject {
        val out = tool("nav_search", JSONObject().put("query", q).apply { mode?.let { put("mode", it) } }.toString())
        assertTrue("$q: ${out.error}", out.ok)
        return out.result!!
    }

    @Test fun unPreferitoSolo_confermaSubitoESenzaGoogle() {
        env.favorites = listOf(casaAlbani, sede)
        for ((q, name) in listOf(
            "casa" to "Casa Albani", "a casa" to "Casa Albani", "Casa mia" to "Casa Albani", "casa degli ALBÀNI" to "Casa Albani",
            "lavoro" to "Via Torino", "in ufficio" to "Via Torino", "via Torino" to "Via Torino",
        )) {
            val r = ask(q)
            assertEquals(q, "confirm", r.getString("stage"))
            val v = r.getJSONArray("results").getJSONObject(0)
            assertEquals(q, name, v.getString("name"))
            assertTrue(v.getBoolean("favorite"))
            // né l'indirizzo né l'id di Google escono dal telefono
            assertEquals("", v.getString("address"))
            assertFalse(v.has("place_id"))
        }
        assertTrue(env.searches.isEmpty())
        assertTrue(env.logs.any { it.startsWith("ricerca: op=search risultati=1 fase=confirm") && it.contains("preferiti=1") })
        // si parte verso il posto salvato, con l'ingresso scelto da Google
        ask("casa")
        assertEquals("started", tool("nav_start").result!!.getString("stage"))
        assertEquals(NavDestination.Place("ChIJcasa", "Casa Albani"), env.starts.single().first)
    }

    @Test fun piuPreferiti_listaESenzaGoogle() {
        env.favorites = listOf(sede, casaAlbani, casaMare)
        val r = ask("a casa")
        assertEquals("list", r.getString("stage"))
        val res = r.getJSONArray("results")
        assertEquals(listOf("Casa Albani", "Casa al mare"), (0 until res.length()).map { res.getJSONObject(it).getString("name") })
        for (i in 0 until res.length()) assertTrue(res.getJSONObject(i).getBoolean("favorite"))
        assertTrue(env.searches.isEmpty())
        assertEquals(LensCard.Kind.LIST, env.card!!.kind)
        tool("nav_start", """{"n":2}""")
        assertEquals("Casa al mare", env.starts.single().first.label)
    }

    @Test fun preferito_ilMezzoDettoVale() {
        env.favorites = listOf(casaAlbani)
        for (mode in listOf("cycling", "walking", "driving")) {
            val r = ask("a casa", mode)
            assertEquals("confirm", r.getString("stage"))
            assertEquals(mode, r.getString("mode"))
            assertEquals("spoken", r.getString("mode_why"))
        }
        // senza mezzo la regola dei 500 m
        assertEquals("far", ask("casa").getString("mode_why"))
        assertTrue(env.searches.isEmpty())
    }

    @Test fun nessunPreferito_restaGoogle() {
        env.favorites = listOf(NavFavorite("Casa", north(5_000), type = NavFavoriteType.HOME))
        env.result = NavSearchResult.Found(listOf(place(1, "Casa della Pizza Navigli", 900), place(2, "Pizzeria Casa", 1_200)))
        // il nome contenuto in un altro non basta, e la domanda a Google resta quella detta
        val r = ask("casa della pizza")
        assertEquals("list", r.getString("stage"))
        assertFalse(r.getJSONArray("results").getJSONObject(0).has("favorite"))
        assertTrue(env.searches.single().startsWith("casa della pizza|"))
        // senza un preferito Lavoro anche "lavoro" va a Google
        ask("lavoro")
        assertEquals(2, env.searches.size)
        ask("casa di riposo")
        assertTrue(env.searches.last().startsWith("casa di riposo|"))
        // "casa" senza un preferito Casa: Google, non un altro preferito che contiene la parola
        env.favorites = listOf(NavFavorite("Casa di Luca", north(2_000), type = NavFavoriteType.FAMILY))
        ask("casa")
        assertTrue(env.searches.last().startsWith("casa|"))
    }

    // ── partenze dal telefono (0.9.0) ────────────────────────────────────────

    private fun confirmOnLens() {
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        assertEquals("confirm", search("Duomo", """{"query":"Duomo"}""").result!!.getString("stage"))
    }

    @Test fun avvioDalTelefono_chiudeLaSceltaAperta() {
        confirmOnLens()
        nv.onPhoneStart()
        env.id++
        env.state = guiding("Stazione", NavTravelMode.DRIVING)
        assertNull(env.card)
        assertFalse(nv.confirmOpen())
        assertEquals(HubClient.NAV_EVENT_CANCELLED, env.events.single().event)
        // Il pinch arrivato dopo non cambia destinazione
        assertFalse(nv.onSelect("neural_band"))
        assertTrue(env.starts.isEmpty())
        // Senza scelte aperte non fa niente
        nv.onPhoneStart()
        assertEquals(1, env.events.size)
    }

    @Test fun confermaConUnaNavigazionePartitaIntanto_chiedeIlCambio() {
        confirmOnLens()
        env.state = guiding("Stazione", NavTravelMode.DRIVING)
        assertTrue(nv.onSelect("neural_band"))
        assertTrue(env.starts.isEmpty())
        assertEquals("Cambio destinazione?", env.card!!.title)
        assertTrue(env.card!!.body.contains("Stazione"))
        // Il secondo sì cambia davvero
        assertTrue(nv.onSelect("neural_band"))
        assertEquals("Duomo di Milano", env.starts.single().first.label)
    }

    @Test fun vaiAVoce_conUnaNavigazionePartitaIntanto_chiedeIlCambio() {
        confirmOnLens()
        env.state = guiding("Stazione", NavTravelMode.DRIVING)
        val out = tool("nav_start")
        assertTrue(out.ok)
        assertEquals("replace", out.result!!.getString("stage"))
        assertEquals("Stazione", out.result!!.getJSONObject("current").getString("destination"))
        assertTrue(env.starts.isEmpty())
        assertEquals("started", tool("nav_start").result!!.getString("stage"))
        assertEquals(1, env.starts.size)
    }

    // ── un avvio solo per posto (prova su strada del 16/12: 17 s di calcolo con un fix da 100 m) ──

    /** Ricerca con un risultato solo e pinch sulla conferma; il motore resta in calcolo. */
    private fun pinchConCalcoloLento() {
        env.onStart = { d, m -> env.id++; env.state = NavState.Routing(d.label, m) }
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        search("Duomo", """{"query":"Duomo"}""")
        env.advance(1_000)
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
    }

    private fun assertInCalcolo(out: HubClient.ToolOutcome, op: String) {
        // senza `error`: anche un hub che non conosce il codice non dice a Gemini che è fallita
        assertNull(out.error)
        assertEquals(NavOutcome.OUT_COMPUTING, out.output)
        val r = out.result!!
        assertEquals(op, r.getString("op"))
        assertEquals("computing", r.getString("status"))
        assertEquals("routing", r.getString("stage"))
        assertEquals("none", r.getString("lens"))
        assertEquals("driving", r.getString("mode"))
        assertEquals(1, r.getInt("chosen"))
        assertEquals("Duomo di Milano", r.getJSONArray("results").getJSONObject(0).getString("name"))
        assertEquals("routing", r.getJSONObject("state").getString("state"))
        assertEquals("Duomo di Milano", r.getJSONObject("state").getString("destination"))
    }

    @Test fun doppioAvvioDellaStrada_unaNavigazioneSola() {
        pinchConCalcoloLento()
        env.advance(8_000)
        // Gemini dice "vai" dopo il pinch: prima era no_pick
        assertInCalcolo(tool("nav_start"), "start")
        // e rifà la ricerca: stesse parole, niente Google
        val google = env.searches.size
        assertInCalcolo(search("duomo", """{"query":"duomo"}"""), "search")
        assertEquals(google, env.searches.size)
        assertNull(env.card)
        // altre parole, stesso posto trovato
        assertInCalcolo(search("Piazza Duomo", """{"query":"Piazza del Duomo"}"""), "search")
        assertNull(env.card)
        assertEquals(1, env.starts.size)
        assertEquals(1L, env.id)
        // dopo 17 s la guida parte: la stessa navigazione, e una ricerca a cavallo non la sostituisce
        env.advance(8_000)
        env.state = guiding("Duomo di Milano", NavTravelMode.DRIVING)
        val r = search("Piazza Duomo", """{"query":"Piazza del Duomo"}""")
        assertNull(r.error)
        assertEquals("started", r.result!!.getString("stage"))
        assertEquals("started", tool("nav_start").result!!.getString("stage"))
        assertEquals(1, env.starts.size)
        assertTrue(env.logs.any { it.contains("percorso ancora in calcolo") })
    }

    @Test fun inCalcolo_altroPostoOAltroMezzo_restaUnaSceltaNuova() {
        pinchConCalcoloLento()
        env.advance(2_000)
        // altro mezzo chiesto: "Cambio destinazione?"
        assertEquals("replace", search("Duomo", """{"query":"Duomo","mode":"cycling"}""").result!!.getString("stage"))
        assertEquals("none", tool("nav_stop").result!!.getString("stage"))
        // una scelta aperta e chiusa nel frattempo: "vai" non vale più per l'avvio di prima
        assertEquals("no_pick", tool("nav_start").error)
        // altro posto: si può cambiare
        env.result = NavSearchResult.Found(listOf(place(9, "Stazione Centrale", 3_000)))
        assertEquals("replace", search("Stazione", """{"query":"Stazione"}""").result!!.getString("stage"))
        assertEquals("routing", tool("nav_start").result!!.getString("stage"))
        assertEquals(2, env.starts.size)
    }

    @Test fun inCalcolo_stessaVoceDallaLista_aVoceEColPinch() {
        env.onStart = { d, m -> env.id++; env.state = NavState.Routing(d.label, m) }
        env.result = NavSearchResult.Found(farmacie)
        search()
        assertEquals("routing", tool("nav_start", """{"n":2}""").result!!.getString("stage"))
        assertEquals(1, env.starts.size)
        // stessa ricerca con più risultati: la lista c'è (potrebbe volerne un'altra)
        assertEquals("list", search().result!!.getString("stage"))
        // ma la stessa farmacia non riparte
        assertEquals("computing", tool("nav_start", """{"n":2}""").result!!.getString("status"))
        assertNull(env.card)
        search()
        nv.onFocus(GlassesInput.Direction.DOWN)
        nv.onSelect(HubClient.VIA_NEURAL_BAND)
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        assertEquals(NavVoiceFlow.NOTICE_COMPUTING, env.notices.last())
        assertNull(env.card)
        assertEquals(1, env.starts.size)
        // un'altra farmacia sì
        search()
        assertEquals("ok", tool("nav_start", """{"n":4}""").result!!.getString("status"))
        assertEquals(2, env.starts.size)
    }

    /** I due controlli insieme: prima "stesso posto già in calcolo", poi "Cambio destinazione?". */
    @Test fun stessoPostoInCalcolo_vienePrimaDelCambioDestinazione() {
        for (voice in listOf(false, true)) {
            env.state = NavState.Idle
            env.onStart = { _, _ -> }   // il motore non l'ha ancora preso: la lista nuova non sa della navigazione
            env.result = NavSearchResult.Found(farmacie)
            fun go(n: Int): String? = if (voice) tool("nav_start", """{"n":$n}""").result!!.getString("stage") else {
                tool("nav_choose", """{"n":$n}""")
                assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
                env.card?.title
            }
            val before = env.starts.size
            search()
            tool("nav_choose", """{"n":2}""")
            nv.onSelect(HubClient.VIA_NEURAL_BAND)
            search()
            env.id++
            env.state = NavState.Routing("Farmacia Garibaldi", NavTravelMode.DRIVING)
            assertEquals(if (voice) "routing" else null, go(2))
            assertEquals(before + 1, env.starts.size)
            // un altro posto, con la lista nata prima della navigazione: si chiede
            env.state = NavState.Idle
            search()
            env.state = NavState.Routing("Farmacia Garibaldi", NavTravelMode.DRIVING)
            assertEquals(if (voice) "replace" else "Cambio destinazione?", go(4))
            assertEquals(before + 1, env.starts.size)
            assertEquals("none", tool("nav_stop").result!!.getString("stage"))
        }
    }

    /** Avvia dalla scheda del posto: il motore calcola, la voce non sa di nessuna scelta. */
    private fun avviaDalTelefono(d: NavDestination, mode: NavTravelMode = NavTravelMode.DRIVING) {
        nv.onPhoneStart()
        env.id++
        env.state = NavState.Routing(d.label, mode)
        env.computing = NavComputing(d, mode)
    }

    @Test fun avvioDalTelefonoInCalcolo_laVoceNonLoRifa() {
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        avviaDalTelefono(NavDestination.Place("ChIJ1", "Duomo di Milano"))
        val out = search("Duomo", """{"query":"Duomo"}""")
        assertInCalcolo(out, "search")
        assertFalse(out.result!!.has("pick"))
        assertNull(env.card)
        // dalla lista: pinch sulla voce, pinch sulla conferma
        env.result = NavSearchResult.Found(listOf(place(2, "Duomo di Monza", 15_000), place(1, "Duomo di Milano", 1_200)))
        search("chiesa", """{"query":"chiesa"}""")
        tool("nav_choose", """{"n":2}""")
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        assertEquals(NavVoiceFlow.NOTICE_COMPUTING, env.notices.last())
        assertNull(env.card)
        // un altro posto, o un altro mezzo, si chiede come sempre
        assertEquals("replace", search("Duomo", """{"query":"duomo","mode":"cycling"}""").result!!.let { tool("nav_choose", """{"n":2}""").result!!.getString("stage") })
        search("chiesa", """{"query":"chiesa"}""")
        assertEquals("replace", tool("nav_choose", """{"n":1}""").result!!.getString("stage"))
        assertTrue(env.starts.isEmpty())
        assertFalse(env.logs.any { it.contains("Duomo") })
    }

    @Test fun preferitoAvviatoDalTelefono_casaAVoceNonLoRifa() {
        for (placeId in listOf(null, "ChIJcasa")) {
            val casa = NavFavorite("Casa", north(5_000), type = NavFavoriteType.HOME, placeId = placeId)
            env.favorites = listOf(casa)
            avviaDalTelefono(casa.destination())
            assertEquals("computing", search("casa", """{"query":"casa"}""").result!!.getString("status"))
        }
        // guida partita: torna la domanda
        env.state = guiding("Casa", NavTravelMode.DRIVING)
        assertEquals("replace", search("casa", """{"query":"casa"}""").result!!.getString("stage"))
        assertTrue(env.starts.isEmpty())
    }

    @Test fun cambioDestinazioneDalPinch_scadeDaSolo() {
        confirmOnLens()
        env.advance(1_000)
        env.state = guiding("Stazione", NavTravelMode.DRIVING)
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        assertNotNull(env.card)
        env.advance(NavVoiceFlow.PICK_REPLACE_TTL_MS + 500)
        assertNull(env.card)
        assertEquals(HubClient.NAV_EVENT_EXPIRED, env.events.last().event)
    }

    @Test fun preferitoInCalcolo_stessoPostoPerCoordinate() {
        env.onStart = { d, m -> env.id++; env.state = NavState.Routing(d.label, m) }
        env.favorites = listOf(NavFavorite("Casa", north(5_000)))
        search("casa", """{"query":"casa"}""")
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        // "casa" di nuovo, e poi il suo indirizzo dettato (risultato di Google nello stesso punto)
        assertEquals("computing", search("casa", """{"query":"a casa"}""").result!!.getString("status"))
        env.result = NavSearchResult.Found(listOf(place(7, "Via Esempio 5", 5_010)))
        assertEquals("computing", search("via", """{"query":"via Esempio 5"}""").result!!.getString("status"))
        assertEquals(1, env.starts.size)
    }

    @Test fun avvioAppenaChiesto_ilMotoreNonLHaAncoraPreso() {
        env.onStart = { _, _ -> }   // thread principale occupato
        env.result = NavSearchResult.Found(listOf(place(1, "Duomo di Milano", 1_200)))
        search("Duomo", """{"query":"Duomo"}""")
        assertTrue(nv.onSelect(HubClient.VIA_NEURAL_BAND))
        assertEquals("computing", tool("nav_start").result!!.getString("status"))
        // mai preso: dopo un po' non vale più
        env.advance(6_000)
        assertEquals("no_pick", tool("nav_start").error)
    }

    @Test fun dopoUnAvvioFallitoOFermato() {
        pinchConCalcoloLento()
        env.state = NavState.Error(NavError.NETWORK, "Percorso non calcolato: rete lenta o assente")
        // il motivo una volta, mai no_pick subito dopo il pinch; poi serve una scelta nuova
        val out = tool("nav_start")
        assertEquals("start_failed", out.error)
        assertEquals("Percorso non calcolato: rete lenta o assente", out.result!!.getString("message"))
        assertEquals("no_pick", tool("nav_start").error)
        // fermata a voce durante il calcolo: lo stesso posto si può richiedere
        env.state = NavState.Idle
        pinchConCalcoloLento()
        assertEquals("stopped", tool("nav_stop").result!!.getString("stage"))
        assertEquals("no_pick", tool("nav_start").error)
        assertEquals("confirm", search("Duomo", """{"query":"Duomo"}""").result!!.getString("stage"))
    }

    @Test fun navigazioneNuovaDalTelefono_lAvvioDiPrimaNonConta() {
        pinchConCalcoloLento()
        env.id++
        env.state = NavState.Routing("Altro posto", NavTravelMode.DRIVING)
        assertEquals("no_pick", tool("nav_start").error)
        assertEquals("replace", search("Duomo", """{"query":"Duomo"}""").result!!.getString("stage"))
    }

    @Test fun avvioRipetutoInCalcolo_lHubSaComunqueComeFinisce() {
        env.onStart = { d, m -> env.id++; env.state = NavState.Routing(d.label, m) }
        env.result = NavSearchResult.Found(farmacie)
        search()
        tool("nav_start", """{"n":2}""")
        // Gemini rifà la ricerca e l'avvio della stessa voce: risposta "in calcolo"
        search()
        assertEquals("computing", tool("nav_start", """{"n":2}""").result!!.getString("status"))
        // il percorso fallisce dopo 20 s, oltre gli 8 della finestra: l'avviso arriva, e una volta sola
        env.advance(20_000)
        assertEquals(1, env.logs.count { it.contains("ancora in calcolo dopo 8 s") })
        env.state = NavState.Error(NavError.NETWORK, "Percorso non calcolato: rete lenta o assente")
        env.advance(2_000)
        val ev = env.events.filter { it.event == HubClient.NAV_EVENT_START_FAILED }
        assertEquals(1, ev.size)
        assertEquals("pick01", ev.single().pick)
    }

    @Test fun calcoloLento_guidaPartitaDopo17s_eventiAllHub() {
        pinchConCalcoloLento()
        env.advance(17_000)
        env.state = guiding("Duomo di Milano", NavTravelMode.DRIVING)
        env.advance(1_000)
        assertEquals(1, env.events.count { it.event == HubClient.NAV_EVENT_STARTED })
        nv.onEngineState(NavState.Arrived("Duomo di Milano", 0), env.id)
        assertEquals(1, env.events.count { it.event == HubClient.NAV_EVENT_ARRIVED })
    }

    @Test fun avvioSostituito_ilControlloDiPrimaSiFerma() {
        pinchConCalcoloLento()
        env.advance(2_000)
        env.id++
        env.state = guiding("Altro posto", NavTravelMode.DRIVING)
        env.advance(120_000)
        assertEquals(0, env.events.count { it.event == HubClient.NAV_EVENT_STARTED })
    }
}
