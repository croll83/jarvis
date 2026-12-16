package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.mobile.glasses.nav.NavSearchPolicy.Auto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

/** Regole, cache, quota, stati della ricerca e recenti (DESIGN-ux-app.md 2.1 e 5.4). */
class NavSearchPolicyTest {

    private val milano = GeoPoint(45.4641, 9.1916)
    private fun place(id: String, name: String = id) = NavPlace(id, name, milano)

    // ── regole ────────────────────────────────────────────────────────────

    @Test
    fun quandoCercareDaSoli() {
        assertEquals(Auto.NO, NavSearchPolicy.auto("ba", "bar", "", true))
        assertEquals(Auto.NO, NavSearchPolicy.auto("bar", "bar ,", "", true))
        assertEquals(Auto.AFTER_PAUSE, NavSearchPolicy.auto("duom", "duomo", "", true))
        assertEquals(Auto.NO, NavSearchPolicy.auto("duomo", "Duomo ", "duomo", true))
        assertEquals(Auto.CAPPED, NavSearchPolicy.auto("duom", "duomo", "", false))
        // Cancellando non si cerca, nemmeno dal mezzo; una parola corretta dalla tastiera sì
        assertEquals(Auto.NO, NavSearchPolicy.auto("duomo di", "duomo", "", true))
        assertEquals(Auto.NO, NavSearchPolicy.auto("duomo di milano", "duomo milano", "", true))
        assertEquals(Auto.AFTER_PAUSE, NavSearchPolicy.auto("farmaciaa", "farmacie", "", true))
    }

    @Test
    fun tastoCercaDaDueCaratteri() {
        assertFalse(NavSearchPolicy.manual("b"))
        assertFalse(NavSearchPolicy.manual(" !? "))
        assertTrue(NavSearchPolicy.manual("q8"))
        // Altri alfabeti: si cercano come sono scritti
        assertTrue(NavSearchPolicy.manual("Αθήνα"))
    }

    // ── cache ─────────────────────────────────────────────────────────────

    @Test
    fun cachePerTestoEZonaDieciMinuti() {
        var t = 0L
        val c = NavSearchCache { t }
        c.put("Via Roma, 3", milano, listOf(place("a")))
        assertNotNull(c.get(" via roma 3", milano))
        assertNull(c.get("via roma 4", milano))
        assertNull(c.get("via roma 3", GeoPoint(45.50, 9.1916)))
        assertNull(c.get("via roma 3", null))
        t = NavSearchCache.TTL_MS
        assertNull(c.get("via roma 3", milano))
    }

    @Test
    fun cacheDiVenti() {
        val c = NavSearchCache { 0L }
        repeat(NavSearchCache.MAX) { c.put("testo $it", null, emptyList()) }
        c.get("testo 0", null) // usata: non è più la più vecchia
        c.put("testo nuovo", null, emptyList())
        assertNotNull(c.get("testo 0", null))
        assertNull(c.get("testo 1", null))
    }

    // ── quota ─────────────────────────────────────────────────────────────

    private fun at(text: String) = ZonedDateTime.parse(text).toInstant().toEpochMilli()

    @Test
    fun ilGiornoCambiaAMezzanotteDelPacifico() {
        var t = at("2026-12-16T08:59:00+01:00[Europe/Rome]")
        val s = FakeNavStorage()
        val q = NavQuota(s) { t }
        repeat(NavQuota.MAX_AUTO) { q.onSearch(auto = true) }
        q.onSearch(auto = false)
        repeat(NavQuota.MAX_ROUTE) { q.onRoute() }
        assertFalse(q.autoAllowed())
        assertFalse(q.routeAllowed())
        assertEquals(NavQuota.Counts(61, 60, 30, false), q.counts())
        assertEquals(at("2026-12-16T09:00:00+01:00[Europe/Rome]"), q.resetAtMs())
        // Stessi contatori dopo un riavvio
        assertFalse(NavQuota(s) { t }.autoAllowed())
        t = at("2026-12-16T09:00:00+01:00[Europe/Rome]")
        assertTrue(q.autoAllowed())
        assertTrue(q.routeAllowed())
        assertEquals(NavQuota.Counts(0, 0, 0, false), q.counts())
    }

    @Test
    fun quotaDelGiornoFinitaFinoAllAzzeramento() {
        var t = at("2026-12-16T18:00:00+01:00[Europe/Rome]")
        val q = NavQuota(FakeNavStorage()) { t }
        q.onSearchDayLimit()
        val g = q.searchGate()
        assertFalse(g.autoAllowed)
        assertEquals(NavSearchStatus.DayLimit(at("2026-12-17T09:00:00+01:00[Europe/Rome]")), g.closed)
        assertTrue(q.routeAllowed())
        q.onRouteDayLimit()
        assertFalse(q.routeAllowed())
        t = q.resetAtMs()
        assertEquals(NavSearchGate(true), q.searchGate())
    }

    @Test
    fun qualeQuotaDalCorpo() {
        assertEquals(NavQuotaKind.DAY, NavQuota.kindOf("""{"quota_unit":"1/d/{project}"}"""))
        assertEquals(NavQuotaKind.DAY, NavQuota.kindOf("limit 'SearchTextRequest Per Day'"))
        assertEquals(NavQuotaKind.MINUTE, NavQuota.kindOf("""{"quota_unit":"1/min/{project}"}"""))
        assertEquals(NavQuotaKind.MINUTE, NavQuota.kindOf(""))
    }

    // ── stati della ricerca ───────────────────────────────────────────────

    private val open = NavSearchGate(true)
    private val none: (String) -> List<NavPlace>? = { null }

    private fun type(from: NavSearchState, vararg texts: String, gate: NavSearchGate = open, cached: (String) -> List<NavPlace>? = none) =
        texts.fold(NavSearchState.Step(from)) { s, t -> s.state.onText(t, gate, cached) }

    @Test
    fun scritturaPausaRicercaRisultati() {
        val typed = type(NavSearchState(), "d", "du", "duo", "duom", "duomo")
        assertEquals(NavSearchStatus.Waiting, typed.state.status)
        val wait = typed.action as NavSearchState.Action.Wait
        // Una pausa vecchia non fa partire niente
        assertNull(typed.state.onPause(wait.seq - 1, open).action)
        val sent = typed.state.onPause(wait.seq, open)
        assertEquals(NavSearchStatus.Loading, sent.state.status)
        val s = sent.action as NavSearchState.Action.Search
        assertTrue(s.auto)
        assertEquals("duomo", s.text)
        val done = sent.state.onResult(s.seq, NavSearchResult.Found(listOf(place("a"))), 0)
        assertEquals(NavSearchStatus.Results, done.status)
        assertEquals(1, done.places.size)
        // Stesso testo con uno spazio: niente da rifare, i risultati restano
        val again = done.onText("duomo ", open, none)
        assertNull(again.action)
        assertEquals(NavSearchStatus.Results, again.state.status)
        assertNull(again.state.onSearchKey(none).action)
    }

    @Test
    fun rispostaVecchiaNonCopreIlTestoNuovo() {
        val sent = type(NavSearchState(), "duomo").let { it.state.onPause(it.state.seq, open) }
        val old = (sent.action as NavSearchState.Action.Search).seq
        val newer = sent.state.onText("duomo di", open, none).state
        assertEquals(newer, newer.onResult(old, NavSearchResult.Found(listOf(place("a"))), 0))
        // Uno spazio invece non la scarta
        val same = sent.state.onText("duomo ", open, none).state
        assertEquals(NavSearchStatus.Results, same.onResult(old, NavSearchResult.Found(listOf(place("a"))), 0).status)
    }

    @Test
    fun cancellandoNienteRichiesteMaLaCacheVale() {
        val step = type(NavSearchState(), "duomo milano", "duomo milan")
        assertNull(step.action)
        assertEquals(NavSearchStatus.Manual, step.state.status)
        val hit = type(NavSearchState(), "duomo milano", "duomo", cached = { if (it == "duomo") listOf(place("a")) else null })
        assertNull(hit.action)
        assertEquals(NavSearchStatus.Results, hit.state.status)
        val empty = hit.state.onText("", open, none).state
        assertEquals(NavSearchStatus.Empty, empty.status)
        assertTrue(empty.places.isEmpty())
    }

    @Test
    fun paroleCorteMostranoLaRigaCerca() {
        assertEquals(NavSearchStatus.Waiting, type(NavSearchState(), "b").state.status)
        val bar = type(NavSearchState(), "b", "ba", "bar")
        assertNull(bar.action)
        assertEquals(NavSearchStatus.Manual, bar.state.status)
        assertNotNull(bar.state.onSearchKey(none).action)
        // I risultati di un altro testo non restano sotto quello nuovo
        val farmacie = NavSearchState("farmacia", NavSearchStatus.Results, listOf(place("a")), "farmacia", 3)
        val q8 = farmacie.onText("q8", open, none)
        assertEquals(NavSearchStatus.Manual, q8.state.status)
        assertTrue(q8.state.places.isEmpty())
        // Con una ricerca in arrivo restano, attenuati
        assertEquals(1, farmacie.onText("farmacie", open, none).state.places.size)
    }

    @Test
    fun soloPunteggiaturaNonCerca() {
        val waiting = type(NavSearchState(), "roma")
        val junk = waiting.state.onText("?!", open, none)
        assertNull(junk.action)
        assertNull(junk.state.onPause((waiting.action as NavSearchState.Action.Wait).seq, open).action)
        assertNull(NavSearchState("?!", NavSearchStatus.Waiting, seq = 5).onPause(5, open).action)
        assertNull(junk.state.onSearchKey(none).action)
    }

    @Test
    fun postoSceltoPrimaDellaRicerca() {
        val waiting = type(NavSearchState(), "casa")
        val left = waiting.state.cancelled()
        assertEquals(NavSearchStatus.Manual, left.status)
        assertNull(left.onPause(waiting.state.seq, open).action)
        assertNotNull(left.onSearchKey(none).action)
        val done = NavSearchState("casa", NavSearchStatus.Results, listOf(place("a")), "casa", 1)
        assertEquals(done, done.cancelled())
    }

    @Test
    fun quandoGoogleNonRispondeSiVedeTuttoIlResto() {
        for (s in listOf(NavSearchStatus.Offline, NavSearchStatus.DayLimit(1), NavSearchStatus.MinuteLimit, NavSearchStatus.Unavailable)) assertTrue(s.blocked)
        for (s in listOf(NavSearchStatus.Manual, NavSearchStatus.NoResults, NavSearchStatus.Results, NavSearchStatus.AutoCapped)) assertFalse(s.blocked)
    }

    @Test
    fun tastoCercaSubitoEUnaVoltaSola() {
        val s = type(NavSearchState(), "q8").state
        val sent = s.onSearchKey(none)
        assertFalse((sent.action as NavSearchState.Action.Search).auto)
        assertNull(sent.state.onSearchKey(none).action)
        assertNull(type(NavSearchState(), "q").state.onSearchKey(none).action)
        // La pausa che era in corso non ne fa partire una seconda
        val waiting = type(NavSearchState(), "duomo")
        val manual = waiting.state.onSearchKey(none).state
        assertNull(manual.onPause(waiting.state.seq, open).action)
    }

    @Test
    fun tettoDelleAutomatiche() {
        val capped = type(NavSearchState(), "duomo", gate = NavSearchGate(false))
        assertEquals(NavSearchStatus.AutoCapped, capped.state.status)
        assertNotNull(capped.state.onSearchKey(none).action)
        val day = type(NavSearchState(), "duomo", gate = NavSearchGate(false, 99L))
        assertEquals(NavSearchStatus.DayLimit(99L), day.state.status)
    }

    @Test
    fun statiDiErrore() {
        val sent = type(NavSearchState(), "duomo").state.onSearchKey(none)
        fun after(r: NavSearchResult) = sent.state.onResult(sent.state.seq, r, 77L)
        assertEquals(NavSearchStatus.NoResults, after(NavSearchResult.Found(emptyList())).status)
        assertEquals(NavSearchStatus.Offline, after(NavSearchResult.Failed("rete", reached = false)).status)
        assertEquals(NavSearchStatus.Offline, after(NavSearchResult.Failed("x", 503)).status)
        assertEquals(NavSearchStatus.DayLimit(77L), after(NavSearchResult.Failed("x", 429, NavQuotaKind.DAY)).status)
        assertEquals(NavSearchStatus.MinuteLimit, after(NavSearchResult.Failed("x", 429, NavQuotaKind.MINUTE)).status)
        assertEquals(NavSearchStatus.Unavailable, after(NavSearchResult.Failed("x", 403)).status)
        assertEquals(NavSearchStatus.Unavailable, after(NavSearchResult.Failed(NavKeys.MISSING_KEY_MESSAGE, reached = false)).status)
        // Riprova dopo un errore riparte
        assertNotNull(after(NavSearchResult.Failed("rete")).onSearchKey(none).action)
    }

    @Test
    fun coordinateIncollateSenzaRete() {
        val s = NavSearchState().onText("45.46415, 9.19160", open, none)
        assertNull(s.action)
        assertTrue(s.state.status is NavSearchStatus.Point)
        assertNull(s.state.onSearchKey(none).action)
    }

    // ── preferiti e recenti sul telefono ──────────────────────────────────

    private val favs = listOf(
        NavFavorite("Casa al mare", GeoPoint(41.0, 14.0), listOf("villa"), "1", placeId = "P1"),
        NavFavorite("Lavoro", GeoPoint(45.0, 9.0), id = "2", address = "Via Torino 8, Milano"),
    )
    private val recents = listOf(
        NavRecent("Casa al mare", "", "P1", null, 2),
        NavRecent("Marechiaro", "Napoli", "P2", null, 1),
    )

    @Test
    fun filtroLocale() {
        fun names(q: String) = NavLocalSearch.find(q, favs, recents).let { f -> f.favorites.map { it.name } to f.recents.map { it.name } }
        assertEquals(listOf("Casa al mare", "Lavoro") to listOf("Marechiaro"), names(""))
        assertEquals(listOf("Casa al mare") to listOf("Marechiaro"), names("mar"))
        assertEquals(listOf("Casa al mare") to emptyList<String>(), names("mare casa"))
        assertEquals(listOf("Casa al mare") to emptyList<String>(), names("vill"))
        assertEquals(listOf("Lavoro") to emptyList<String>(), names("via tor"))
        assertEquals(emptyList<String>() to emptyList<String>(), names("duomo"))
        val rest = NavLocalSearch.rest(listOf(place("P1"), place("P2"), place("P3")), NavLocalSearch.find("mar", favs, recents))
        assertEquals(listOf("P3"), rest.map { it.placeId })
    }

    @Test
    fun recentiDieciIlPiuNuovoPrimo() {
        var t = 0L
        val s = FakeNavStorage()
        val r = NavRecents(s) { ++t }
        repeat(12) { r.add("Posto $it", "Via $it", "P$it", milano) }
        assertEquals(NavRecents.MAX, r.items.value.size)
        assertEquals("Posto 11", r.items.value.first().name)
        // Riaperto: torna in cima, non si ripete
        r.add("Posto 5", "Via 5", "P5", milano)
        assertEquals(listOf("P5", "P11"), r.items.value.take(2).map { it.placeId })
        assertEquals(10, r.items.value.size)
        r.add("Senza niente", "", null, null)
        assertEquals("P5", r.items.value.first().placeId)
        assertEquals(r.items.value, NavRecents(s).items.value)
        val before = r.items.value
        r.clear()
        assertTrue(NavRecents(s).items.value.isEmpty())
        // Annulla: tornano, sotto a quello aperto intanto e senza doppioni
        r.add("Posto 3", "Via 3", "P3", milano)
        r.restore(before)
        assertEquals("P3", r.items.value.first().placeId)
        assertEquals(before.map { it.placeId }.toSet(), r.items.value.map { it.placeId }.toSet())
        r.clear()
        assertNull(s.map[NavRecents.KEY])
        assertTrue(NavRecents.parse("rotto").isEmpty())
    }
}
