package com.jarvis.voice.mobile.glasses.nav

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Preferiti e ricerca Places (New) via REST ([NavDestinations]). */
class NavDestinationsTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val favs = listOf(
        NavFavorite("Casa", GeoPoint(45.1, 9.1), aliases = listOf("a casa mia")),
        NavFavorite("Ufficio", GeoPoint(45.2, 9.2), aliases = listOf("lavoro")),
        NavFavorite("Casa al mare", GeoPoint(41.0, 14.0)),
    )

    @Test
    fun nienteDatiPersonaliNeiToString() {
        val fav = NavFavorite("Casa Rossi", GeoPoint(45.46, 9.19), listOf("nido"), "id1", NavFavoriteType.HOME, "Via Verdi 1", "ChIJ")
        val place = NavPlace("ChIJ", "Casa Rossi", GeoPoint(45.46, 9.19), "Via Verdi 1")
        val target = NavTarget.of(fav)
        val recent = NavRecent("Casa Rossi", "Via Verdi 1", "ChIJ", GeoPoint(45.46, 9.19), 1L)
        val search = NavSearchState(text = "Casa Rossi Via Verdi", places = listOf(place), lastSearched = "casa rossi")
        val action = NavSearchState.Action.Search("Casa Rossi", auto = true, seq = 1)
        val store = NavFavoritesStore.State(listOf(fav))
        for (t in listOf(fav, place, target, recent, search, action, store, NavSearchResult.Found(listOf(place)),
            NavSearchStatus.Point(GeoPoint(45.46, 9.19)), NavLocalSearch.Found(listOf(fav), listOf(recent)))) {
            val s = t.toString()
            for (secret in listOf("45", "9.19", "Rossi", "rossi", "Verdi", "ChIJ", "nido")) assertFalse("$secret in $s", s.contains(secret))
        }
    }

    @Test
    fun casaELavoroPerTipo() {
        fun f(name: String, type: NavFavoriteType, vararg aliases: String) = NavFavorite(name, GeoPoint(45.0, 9.0), aliases.toList(), type = type)
        val list = listOf(
            f("Palestra", NavFavoriteType.SPORT),
            f("Casa Albani", NavFavoriteType.HOME),
            f("Casa al mare", NavFavoriteType.HOME),
            f("Via Torino", NavFavoriteType.WORK),
        )
        fun names(query: String, l: List<NavFavorite> = list) = NavDestinations.matchFavorites(l, query).map { it.name }
        // Due case: tutte e due, nell'ordine dell'elenco
        for (q in listOf("casa", "a casa", "portami a casa", "casa mia", "a casa nostra", "torniamo a casa")) {
            assertEquals(q, listOf("Casa Albani", "Casa al mare"), names(q))
            assertEquals(q, listOf("Casa Albani"), names(q, list.filter { it.name != "Casa al mare" }))
        }
        for (q in listOf("lavoro", "al lavoro", "in ufficio", "il mio ufficio", "posto di lavoro")) {
            assertEquals(q, listOf("Via Torino"), names(q))
        }
        // Il nome vince sul tipo, e la casa di qualcun altro non è casa nostra
        assertEquals(listOf("Casa al mare"), names("casa al mare"))
        assertEquals(listOf("Ufficio"), names("ufficio", list + f("Ufficio", NavFavoriteType.OTHER)))
        assertEquals(listOf("Ufficio"), names("il mio ufficio", list + f("Ufficio", NavFavoriteType.OTHER)))
        val withCasa = list + f("Casa", NavFavoriteType.HOME)
        for (q in listOf("casa", "a casa", "a casa mia")) assertEquals(q, listOf("Casa"), names(q, withCasa))
        // ... e il nome vince sul sinonimo di un altro
        val alias = listOf(f("Villa", NavFavoriteType.HOME, "casa"))
        for (q in listOf("casa", "a casa")) {
            assertEquals(q, listOf("Villa"), names(q, alias + list))
            assertEquals(q, listOf("Casa"), names(q, alias + withCasa))
        }
        assertEquals(emptyList<String>(), names("casa di Luca"))
        assertEquals(emptyList<String>(), names("casa", list.filter { it.type == NavFavoriteType.SPORT }))
    }

    @Test
    fun ricercheContateEQuota() = runBlocking {
        val storage = FakeNavStorage()
        val quota = NavQuota(storage) { 1_800_000_000_000L }
        val d = NavDestinations({ emptyList() }, quota, { "KEY" }, { emptyMap() }, client, server.url("/").toString())
        server.enqueue(MockResponse().setBody("{}"))
        assertTrue(d.search("bar", null, NavSearchOptions(pageSize = 10), auto = true) is NavSearchResult.Found)
        assertEquals(10, JSONObject(server.takeRequest().body.readUtf8()).getInt("pageSize"))
        // La voce conta nello stesso posto
        server.enqueue(MockResponse().setBody("{}"))
        d.searchBlocking("bar", GeoPoint(45.4, 9.1), NavSearchOptions())
        assertEquals(NavQuota.Counts(search = 2, auto = 1, route = 0, blocked = false), quota.counts())

        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Quota exceeded: SearchTextRequest per minute"}}"""))
        assertEquals(NavQuotaKind.MINUTE, (d.search("bar", null) as NavSearchResult.Failed).quota)
        assertTrue(quota.autoAllowed())
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"details":[{"metadata":{"quota_unit":"1/d/{project}"}}]}}"""))
        assertEquals(NavQuotaKind.DAY, (d.search("bar", null) as NavSearchResult.Failed).quota)
        assertFalse(quota.autoAllowed())
        assertTrue(quota.counts().blocked)
    }

    @Test
    fun ricercaMaiPartitaNonConta() = runBlocking {
        val quota = NavQuota(FakeNavStorage()) { 1_800_000_000_000L }
        val url = server.url("/").toString()
        server.shutdown()
        val offline = NavDestinations({ emptyList() }, quota, { "KEY" }, { emptyMap() }, client, url).search("bar", null, auto = true)
        assertFalse((offline as NavSearchResult.Failed).reached)
        val noKey = NavDestinations({ emptyList() }, quota, { "" }, { emptyMap() }, client, url).search("bar", null, auto = true)
        assertFalse((noKey as NavSearchResult.Failed).reached)
        assertEquals(0, quota.counts().search)
    }

    @Test
    fun confrontoDelNome() {
        fun name(query: String, list: List<NavFavorite> = favs) = NavDestinations.matchFavorites(list, query).also { assertTrue(it.size < 2) }.firstOrNull()?.name
        assertEquals("Casa", name("casa"))
        assertEquals("Casa", name("Portami a casa"))
        assertEquals("Ufficio", name("verso l'ufficio"))
        assertEquals("Ufficio", name("al lavoro"))
        assertEquals("Casa al mare", name("casa al mare"))
        assertEquals("Casa", name("a casa mia"))
        assertNull(name("Duomo di Milano"))
        assertNull(name("   "))
        // Maiuscole, accenti, articoli
        val others = listOf(NavFavorite("Casa Albani", GeoPoint(45.3, 9.3)), NavFavorite("L'Università", GeoPoint(45.4, 9.4)),
            NavFavorite("Da Mamma", GeoPoint(45.5, 9.5)), NavFavorite("Casa A", GeoPoint(45.6, 9.6)))
        assertEquals("Casa Albani", name("CASA ALBANI", others))
        assertEquals("Casa Albani", name("la casa degli Albani", others))
        assertEquals("L'Università", name("universita", others))
        assertEquals("L'Università", name("all'Università", others))
        assertEquals("Da Mamma", name("da mamma", others))
        assertNull(name("casa", others))
        // Il nome intero: dentro un altro posto, o a metà, non vale
        assertNull(name("casa della pizza"))
        assertNull(name("parcheggio casa albani", others))
        assertNull(name("Albani", others))
        assertEquals("perche e cosi", NavDestinations.normalize("Perché è così!"))
    }

    @Test
    fun corpoDellaRicerca() {
        val b = NavDestinations.searchBody(" Duomo ", GeoPoint(45.4, 9.1))
        assertEquals("Duomo", b.getString("textQuery"))
        assertEquals("it", b.getString("languageCode"))
        assertEquals("IT", b.getString("regionCode"))
        assertEquals(30_000.0, b.getJSONObject("locationBias").getJSONObject("circle").getDouble("radius"), 0.0)
        assertFalse(NavDestinations.searchBody("x", null).has("locationBias"))
        // pageSize al posto di maxResultCount (deprecato), niente rankPreference né openNow di default
        assertEquals(5, b.getInt("pageSize"))
        assertFalse(b.has("maxResultCount"))
        assertFalse(b.has("rankPreference"))
        assertFalse(b.has("openNow"))
    }

    @Test
    fun corpoDellaRicercaVicinoEAperto() {
        // DESIGN-nav-voce.md 3.4.10: "vicino" = per distanza con bias di 5 km, "aperto" = filtro openNow
        val near = NavDestinations.searchBody("farmacia", GeoPoint(45.4, 9.1), NavSearchOptions(nearby = true))
        assertEquals("DISTANCE", near.getString("rankPreference"))
        assertEquals(5_000.0, near.getJSONObject("locationBias").getJSONObject("circle").getDouble("radius"), 0.0)
        assertFalse(near.has("openNow"))
        val open = NavDestinations.searchBody("farmacia", GeoPoint(45.4, 9.1), NavSearchOptions(openNow = true))
        assertTrue(open.getBoolean("openNow"))
        assertFalse(open.has("rankPreference"))
        assertEquals(30_000.0, open.getJSONObject("locationBias").getJSONObject("circle").getDouble("radius"), 0.0)
        val both = NavDestinations.searchBody("bar", GeoPoint(45.4, 9.1), NavSearchOptions(nearby = true, openNow = true))
        assertTrue(both.getBoolean("openNow"))
        assertEquals("DISTANCE", both.getString("rankPreference"))
        assertEquals(4, NavDestinations.MAX_SHOWN)
        assertEquals("places.id,places.location,places.displayName,places.shortFormattedAddress", NavDestinations.FIELD_MASK)
    }

    @Test
    fun indirizzoEPosizioneAssenti() {
        val places = NavDestinations.parsePlaces("""{"places":[
            {"id":"A","displayName":{"text":"Con tutto"},"location":{"latitude":45.1,"longitude":9.1},"shortFormattedAddress":" Via Roma 3, Milano "},
            {"id":"B","displayName":{"text":"Senza indirizzo"},"location":{"latitude":45.2,"longitude":9.2}},
            {"id":"C","displayName":{"text":"Senza posizione"},"shortFormattedAddress":"Corso Como 1"}
        ]}""")
        assertEquals("Via Roma 3, Milano", places[0].address)
        assertEquals("", places[1].address)
        assertTrue(places[1].point != null)
        assertNull(places[2].point)
        assertEquals("Corso Como 1", places[2].address)
    }

    @Test
    fun ricercaConIntestazioniAndroid() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"places":[
                {"id":"ChIJ1","displayName":{"text":"Duomo di Milano","languageCode":"it"},"location":{"latitude":45.46,"longitude":9.19}},
                {"id":"ChIJ2","displayName":{"text":"Museo del Duomo"}},
                {"displayName":{"text":"senza id"}}
            ]}""".trimIndent()))
        val r = NavDestinations.search(
            client, server.url("/v1/places:searchText").toString(), "KEY",
            mapOf("X-Android-Package" to "com.jarvis.voice", "X-Android-Cert" to "ABCDEF"),
            "Duomo", GeoPoint(45.4, 9.1),
        )
        val found = r as NavSearchResult.Found
        assertEquals(listOf("Duomo di Milano", "Museo del Duomo"), found.places.map { it.name })
        assertEquals("ChIJ1", found.places[0].placeId)
        assertNull(found.places[1].point)
        assertEquals(NavDestination.Place("ChIJ1", "Duomo di Milano"), found.places[0].destination())
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("KEY", req.getHeader("X-Goog-Api-Key"))
        assertEquals(NavDestinations.FIELD_MASK, req.getHeader("X-Goog-FieldMask"))
        assertEquals("com.jarvis.voice", req.getHeader("X-Android-Package"))
        assertEquals("ABCDEF", req.getHeader("X-Android-Cert"))
        assertEquals("Duomo", JSONObject(req.body.readUtf8()).getString("textQuery"))
    }

    @Test
    fun ricercaRifiutataEChiaveMancante() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        val r = NavDestinations.search(client, server.url("/").toString(), "KEY", emptyMap(), "x", null) as NavSearchResult.Failed
        assertEquals(403, r.httpCode)
        assertTrue(r.message.contains("rifiutata"))
        val missing = NavDestinations.search(client, server.url("/").toString(), "", emptyMap(), "x", null) as NavSearchResult.Failed
        assertEquals(NavKeys.MISSING_KEY_MESSAGE, missing.message)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun rispostaVuota() {
        assertTrue(NavDestinations.parsePlaces("{}").isEmpty())
        assertTrue(NavDestinations.parsePlaces("").isEmpty())
    }

    @Test
    fun coordinateScritteAMano() {
        val p = GeoPoint(45.46415, 9.1916)
        for (t in listOf("45.46415, 9.1916", " 45.46415,9.1916 ", "45.46415 9.1916", "(45.46415, 9.1916)",
            "45,46415; 9,1916", "45.46415;9.1916")) {
            val got = NavDestinations.parseCoordinates(t)
            assertTrue(t, got != null && Math.abs(got.lat - p.lat) < 1e-9 && Math.abs(got.lng - p.lng) < 1e-9)
        }
        assertEquals(-33.5, NavDestinations.parseCoordinates("-33.5, -70.25")!!.lat, 1e-9)
    }

    @Test
    fun coordinateNonValide() {
        for (t in listOf("", "Duomo", "45.4", "45,46415, 9,1916", "91, 9", "45, 181", "45.1, 9.1, 3", "NaN, 9")) {
            assertNull(t, NavDestinations.parseCoordinates(t))
        }
    }
}
