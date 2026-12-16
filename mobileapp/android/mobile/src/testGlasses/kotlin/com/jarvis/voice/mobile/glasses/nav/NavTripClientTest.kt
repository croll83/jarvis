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

/** Distanza e tempo da Places Nearby Search (luoghi pubblici di Milano, mai Google vero). */
class NavTripClientTest {

    private lateinit var server: MockWebServer
    private val lotto = GeoPoint(45.4796, 9.1439)
    private val duomo = GeoPoint(45.46415, 9.1916)
    private var t = 0L
    private val quota = NavQuota(FakeNavStorage()) { 1_800_000_000_000L }
    private fun client(key: String = "KEY") =
        NavTripClient(quota, { key }, { mapOf("X-Android-Package" to "com.jarvis.voice") }, { t }, OkHttpClient(), server.url("/v1/places:searchNearby").toString())

    private val ok = """{"places":[{"location":{"latitude":45.46,"longitude":9.19}}],
        "routingSummaries":[{"legs":[{"duration":"2436.102s","distanceMeters":7822}]}]}"""

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() = server.shutdown()

    private fun trip(c: NavTripClient, mode: NavTravelMode = NavTravelMode.DRIVING, from: GeoPoint = lotto, key: String = "ChIJ1") =
        runBlocking { c.trip(from, duomo, key, mode) }

    @Test
    fun richiestaERisposta() {
        server.enqueue(MockResponse().setBody(ok))
        assertEquals(NavTrip(7_822, 2_436, exact = true), trip(client()))
        val req = server.takeRequest()
        assertEquals("places.location,routingSummaries.legs", req.getHeader("X-Goog-FieldMask"))
        assertEquals("KEY", req.getHeader("X-Goog-Api-Key"))
        assertEquals("com.jarvis.voice", req.getHeader("X-Android-Package"))
        val b = JSONObject(req.body.readUtf8())
        assertEquals(1, b.getInt("maxResultCount"))
        assertEquals("DISTANCE", b.getString("rankPreference"))
        val circle = b.getJSONObject("locationRestriction").getJSONObject("circle")
        assertEquals(duomo.lat, circle.getJSONObject("center").getDouble("latitude"), 0.0)
        val straight = NavModeRule.distanceM(lotto, duomo)
        assertEquals(straight * 0.05, circle.getDouble("radius"), 1e-6)
        val r = b.getJSONObject("routingParameters")
        assertEquals(lotto.lng, r.getJSONObject("origin").getDouble("longitude"), 0.0)
        assertEquals("DRIVE", r.getString("travelMode"))
        assertEquals("TRAFFIC_AWARE", r.getString("routingPreference"))
        assertEquals(1, quota.counts().route)
    }

    @Test
    fun trafficoSoloInAuto() {
        for ((m, wire) in listOf(NavTravelMode.WALKING to "WALK", NavTravelMode.CYCLING to "BICYCLE")) {
            val r = NavTripClient.body(lotto, duomo, 4_000, m).getJSONObject("routingParameters")
            assertEquals(wire, r.getString("travelMode"))
            assertFalse(r.has("routingPreference"))
        }
    }

    @Test
    fun raggio() {
        assertEquals(150.0, NavTripClient.radiusM(600), 0.0)
        assertEquals(500.0, NavTripClient.radiusM(10_000), 1e-9)
        assertEquals(1_000.0, NavTripClient.radiusM(700_000), 0.0)
    }

    @Test
    fun risposteSenzaPercorso() {
        assertNull(NavTripClient.parse("{}"))
        assertNull(NavTripClient.parse(""))
        assertNull(NavTripClient.parse("""{"routingSummaries":[{}]}"""))
        assertNull(NavTripClient.parse("""{"routingSummaries":[{"legs":[{"distanceMeters":10}]}]}"""))
        assertNull(NavTripClient.parse("""{"routingSummaries":[{"legs":[{"duration":"10s"}]}]}"""))
        assertEquals(NavTrip(10, 60, true), NavTripClient.parse("""{"routingSummaries":[{"legs":[{"duration":"60s","distanceMeters":10}]}]}"""))
    }

    @Test
    fun intoppiDannoLaStima() {
        val straight = NavModeRule.distanceM(lotto, duomo)
        val estimate = NavTrip(straight, NavModeRule.etaMin(straight, NavTravelMode.DRIVING)!! * 60, exact = false)
        val c = client()
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        assertEquals(estimate, trip(c))
        // `{}` è una risposta valida: si ricorda e non si richiede
        server.enqueue(MockResponse().setBody("{}"))
        assertEquals(estimate, trip(c))
        assertEquals(estimate, trip(c))
        assertEquals(2, server.requestCount)
        assertEquals(estimate, trip(client(key = "")))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun vicinoBastaLaStima() {
        val near = GeoPoint(duomo.lat + 0.004, duomo.lng)
        val r = trip(client(), NavTravelMode.WALKING, from = near)
        assertFalse(r.exact)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun cacheDiDieciMinuti() {
        repeat(4) { server.enqueue(MockResponse().setBody(ok)) }
        val c = client()
        trip(c)
        // Poco più in là, stesso mezzo: vale ancora
        trip(c, from = GeoPoint(lotto.lat + 0.0001, lotto.lng))
        assertEquals(1, server.requestCount)
        trip(c, NavTravelMode.WALKING)
        trip(c, key = "ChIJ2")
        assertEquals(3, server.requestCount)
        t = NavTripClient.TTL_MS
        trip(c)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun tettoDelGiornoEQuotaDiGoogle() {
        server.enqueue(MockResponse().setResponseCode(429).setBody("per day"))
        assertFalse(trip(client()).exact)
        assertFalse(quota.routeAllowed())
        assertFalse(trip(client()).exact)
        assertEquals(1, server.requestCount)
        assertTrue(quota.autoAllowed())
    }
}
