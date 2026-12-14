package com.jarvis.voice.mobile.glasses.nav

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Parte REST della sorgente dei tile ([MapTilesClient]) contro un Map Tiles finto, più la cache
 * dei tile compressi ([TileByteCache]). La parte Android (Bitmap, LruCache) non è provabile in JVM.
 */
class HttpMapTileSourceTest {

    private lateinit var server: MockWebServer
    private var now = 1_800_000_000_000L
    private var key = "chiave-finta"
    private val store = MemoryStore()
    private var sessionCode = 200
    private var tileCode = 200
    private var sessions = 0
    private val tileBytes = byteArrayOf(1, 2, 3, 4, 5)

    private class MemoryStore : TileSessionStore {
        var saved: StoredTileSession? = null
        override fun load() = saved
        override fun save(session: StoredTileSession?) {
            saved = session
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                return when {
                    path == "/v1/createSession" -> {
                        if (sessionCode != 200) return MockResponse().setResponseCode(sessionCode)
                        sessions++
                        val expiry = now / 1000 + 14 * 86_400
                        MockResponse().setBody(
                            """{"session":"tok$sessions","expiry":"$expiry","tileWidth":512,"tileHeight":512,"imageFormat":"png"}""",
                        )
                    }
                    path.startsWith("/v1/2dtiles/") -> when {
                        tileCode != 200 -> MockResponse().setResponseCode(tileCode)
                        request.getHeader("If-None-Match") == "\"e1\"" -> MockResponse().setResponseCode(304)
                            .addHeader("Cache-Control", "private, max-age=600")
                        else -> MockResponse()
                            .addHeader("Cache-Control", "private, max-age=86400, must-revalidate")
                            .addHeader("ETag", "\"e1\"")
                            .setBody(okio.Buffer().write(tileBytes))
                    }
                    path == "/tile/v1/viewport" ->
                        MockResponse().setBody("""{"copyright":"Dati mappa ©2026 Google","maxZoomRects":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun client() = MapTilesClient(
        http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
        apiKey = { key },
        headers = { mapOf(NavKeys.HEADER_PACKAGE to "com.jarvis.voice", NavKeys.HEADER_CERT to "ABCDEF") },
        store = store,
        baseUrl = server.url("/"),
        clock = { now },
    )

    private fun takeAll(): List<RecordedRequest> {
        val out = ArrayList<RecordedRequest>()
        while (true) out += server.takeRequest(10, TimeUnit.MILLISECONDS) ?: break
        return out
    }

    @Test
    fun sessioneConStileIntestazioniEChiave() {
        val c = client()
        val s = c.session()
        assertNotNull(s)
        assertEquals(TileSourceStatus.READY, c.status)
        assertEquals(512, s!!.tileSize)
        val req = takeAll().single()
        assertEquals("POST", req.method)
        assertEquals("chiave-finta", req.requestUrl!!.queryParameter("key"))
        assertEquals("com.jarvis.voice", req.getHeader("X-Android-Package"))
        assertEquals("ABCDEF", req.getHeader("X-Android-Cert"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals("roadmap", body.getString("mapType"))
        assertEquals("it-IT", body.getString("language"))
        assertEquals("IT", body.getString("region"))
        assertEquals("scaleFactor2x", body.getString("scale"))
        assertTrue(body.getBoolean("highDpi"))
        val styles = body.getJSONArray("styles")
        assertTrue(styles.length() >= 5)
        // Il primo spegne tutto (etichette comprese), gli altri riaccendono fondo e strade
        assertEquals("off", styles.getJSONObject(0).getJSONArray("stylers").getJSONObject(0).getString("visibility"))
        // Salvata con scadenza e impronta della richiesta
        assertEquals(MapTilesClient.REQUEST_HASH, store.saved!!.requestHash)
        assertFalse(store.saved.toString().contains("tok1"))
    }

    @Test
    fun sessioneRiusataFinoAllaScadenzaPoiRinnovata() {
        val c = client()
        val first = c.session()!!
        assertEquals(first.token, c.session()!!.token)
        // Un client nuovo (processo ripartito) la riprende dalle preferenze
        assertEquals(first.token, client().session()!!.token)
        assertEquals(1, sessions)
        // Un'ora prima della scadenza si rinnova
        now = first.expiryEpochMs - MapTilesClient.EXPIRY_MARGIN_MS + 1
        assertEquals("tok2", c.session()!!.token)
        assertEquals(2, sessions)
        assertEquals(2L, c.sessionsCreated)
    }

    @Test
    fun sessioneDiUnAltraRichiestaNonVale() {
        store.saved = StoredTileSession("vecchio", now + 86_400_000L, "altro-stile", 512)
        assertEquals("tok1", client().session()!!.token)
    }

    @Test
    fun invalidareChiedeUnaSessioneNuova() {
        val c = client()
        val s = c.session()!!
        c.invalidate(s.token)
        assertNull(store.saved)
        assertEquals("tok2", c.session()!!.token)
    }

    @Test
    fun chiaveMancante_nessunaRichiesta() {
        key = ""
        val c = client()
        assertNull(c.session())
        assertEquals(TileSourceStatus.MISSING_KEY, c.status)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun chiaveRifiutata_pausaDiCinqueMinuti() {
        sessionCode = 403
        val c = client()
        assertNull(c.session())
        assertEquals(TileSourceStatus.FORBIDDEN, c.status)
        // In pausa: nessuna nuova richiesta
        assertNull(c.session())
        assertEquals(1, server.requestCount)
        now += MapTilesClient.FORBIDDEN_PAUSE_MS
        sessionCode = 200
        assertNotNull(c.session())
        assertEquals(TileSourceStatus.READY, c.status)
    }

    @Test
    fun erroreDiRete_riprovaConPausaCrescente() {
        sessionCode = 503
        val c = client()
        assertNull(c.session())
        assertEquals(TileSourceStatus.SESSION_FAILED, c.status)
        now += MapTilesClient.SESSION_RETRY_MS
        assertNull(c.session())
        // Seconda pausa doppia: dopo 15 s non riprova ancora
        now += MapTilesClient.SESSION_RETRY_MS
        assertNull(c.session())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun tileConEtagEPoi304() {
        val c = client()
        val s = c.session()!!
        val k = TileKey(16, 34440, 23454)
        val ok = c.tile(k, s.token) as TileFetch.Ok
        assertArrayEquals(tileBytes, ok.bytes)
        assertEquals("\"e1\"", ok.etag)
        assertEquals(86_400L, ok.maxAgeS)
        val nm = c.tile(k, s.token, ok.etag)
        assertTrue(nm is TileFetch.NotModified)
        assertEquals(600L, (nm as TileFetch.NotModified).maxAgeS)
        val reqs = takeAll()
        val tileReq = reqs[1]
        assertEquals("/v1/2dtiles/16/34440/23454", tileReq.requestUrl!!.encodedPath)
        assertEquals("tok1", tileReq.requestUrl!!.queryParameter("session"))
        assertEquals("chiave-finta", tileReq.requestUrl!!.queryParameter("key"))
        assertEquals("ABCDEF", tileReq.getHeader("X-Android-Cert"))
    }

    @Test
    fun tileQuotaFinita_stopPerDieciMinuti() {
        val c = client()
        val s = c.session()!!
        tileCode = 429
        val r = c.tile(TileKey(15, 1, 1), s.token)
        assertEquals(TileFetch.Failed(429, TileSourceStatus.QUOTA), r)
        assertEquals(TileSourceStatus.QUOTA, c.status)
        val before = server.requestCount
        // In pausa: niente rete
        assertEquals(TileFetch.Failed(429, TileSourceStatus.QUOTA), c.tile(TileKey(15, 1, 2), s.token))
        assertEquals(before, server.requestCount)
        now += MapTilesClient.QUOTA_PAUSE_MS
        tileCode = 200
        assertTrue(c.tile(TileKey(15, 1, 2), s.token) is TileFetch.Ok)
    }

    @Test
    fun tileRifiutato() {
        val c = client()
        val s = c.session()!!
        tileCode = 403
        assertEquals(TileFetch.Failed(403, TileSourceStatus.FORBIDDEN), c.tile(TileKey(15, 1, 1), s.token))
        tileCode = 404
        assertEquals(TileFetch.Failed(404, null), c.tile(TileKey(15, 1, 1), s.token))
    }

    @Test
    fun attribuzioneDalViewport() {
        val c = client()
        val s = c.session()!!
        assertEquals("Dati mappa ©2026 Google", c.viewport(s.token, 15, 45.47, 45.46, 9.20, 9.18))
        val req = takeAll().last()
        assertEquals("15", req.requestUrl!!.queryParameter("zoom"))
        // Punto decimale anche con la lingua italiana
        assertEquals("45.470000", req.requestUrl!!.queryParameter("north"))
    }

    @Test
    fun maxAge() {
        assertEquals(86_400L, MapTilesClient.maxAgeS("private, max-age=86400, must-revalidate"))
        assertNull(MapTilesClient.maxAgeS("no-cache"))
        assertNull(MapTilesClient.maxAgeS(null))
    }

    @Test
    fun cacheDeiTileCompressi_lruPerVociEByte() {
        val cache = TileByteCache(maxEntries = 3, maxBytes = 100)
        fun e(n: Int) = TileByteCache.Entry(ByteArray(n), null, 1_000)
        cache.put(TileKey(1, 0, 0), e(10))
        cache.put(TileKey(1, 0, 1), e(10))
        cache.put(TileKey(1, 1, 0), e(10))
        // Uso del primo: diventa il più recente
        assertNotNull(cache.get(TileKey(1, 0, 0)))
        cache.put(TileKey(1, 1, 1), e(10))
        assertNull(cache.get(TileKey(1, 0, 1)))
        assertNotNull(cache.get(TileKey(1, 0, 0)))
        assertEquals(3, cache.size())
        // Per byte: uno grande scaccia i vecchi
        cache.put(TileKey(2, 0, 0), e(90))
        assertTrue(cache.totalBytes() <= 100)
        assertNotNull(cache.get(TileKey(2, 0, 0)))
        // Scadenza e rinnovo dopo un 304
        assertTrue(cache.get(TileKey(2, 0, 0))!!.expired(1_000))
        cache.refresh(TileKey(2, 0, 0), 5_000)
        assertFalse(cache.get(TileKey(2, 0, 0))!!.expired(1_000))
        cache.clear()
        assertEquals(0, cache.size())
        assertEquals(0L, cache.totalBytes())
    }
}
