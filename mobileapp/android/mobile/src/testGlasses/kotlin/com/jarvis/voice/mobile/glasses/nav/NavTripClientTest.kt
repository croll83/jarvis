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

    private val ok = """{"places":[{"location":{"latitude":45.4642,"longitude":9.1914}}],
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
        fun parse(s: String) = NavTripClient.parse(s, duomo)
        assertNull(parse("{}"))
        assertNull(parse(""))
        assertNull(parse("""{"routingSummaries":[{}]}"""))
        assertNull(parse("""{"routingSummaries":[{"legs":[{"distanceMeters":10}]}]}"""))
        assertNull(parse("""{"routingSummaries":[{"legs":[{"duration":"10s"}]}]}"""))
        // Senza sapere dove arriva il percorso non si dice esatto
        assertEquals(NavTrip(10, 60, exact = true, loose = true), parse("""{"routingSummaries":[{"legs":[{"duration":"60s","distanceMeters":10}]}]}"""))
    }

    @Test
    fun percorsoFinoAUnPuntoLontanoECirca() {
        fun about(lat: Double) = NavTripClient.parse(ok.replace("45.4642", "$lat"), duomo)!!.about
        assertFalse(about(45.4642))
        assertFalse(about(45.4655)) // 150 m
        assertTrue(about(45.4669)) // 300 m
    }

    @Test
    fun kmEMinutiDellaStimaConLoStessoFattore() {
        assertEquals(NavTrip(1_300, 17 * 60, exact = false), NavTripClient.estimate(1_000, NavTravelMode.WALKING))
        assertEquals(1_400, NavTripClient.estimate(1_000, NavTravelMode.DRIVING).distanceM)
        assertTrue(NavTripClient.estimate(1_000, NavTravelMode.CYCLING).about)
    }

    @Test
    fun percorsoVecchioODaUnAltroPosto() {
        val car = NavTravelMode.DRIVING
        val exact = NavTrip(7_822, 2_436, exact = true)
        val t = NavTrips().with(car, exact, lotto, 0)
        assertEquals(exact, t.get(car, lotto, 1_000))
        assertEquals(exact, t.get(car, GeoPoint(lotto.lat + 0.001, lotto.lng), 1_000)) // 110 m
        assertNull(t.get(car, GeoPoint(40.85, 14.26), 1_000)) // Napoli
        assertNull(t.get(car, null, 1_000))
        assertNull(t.get(car, lotto, NavTripClient.TTL_MS))
        assertNull(t.get(NavTravelMode.WALKING, lotto, 0))
        // Una stima non copre il percorso vero
        assertEquals(exact, t.with(car, NavTrip(1, 60, exact = false), lotto, 2_000).get(car, lotto, 3_000))
        assertNull(t.valid(GeoPoint(40.85, 14.26), 0).get(car, lotto, 0))
    }

    @Test
    fun intoppiDannoLaStima() {
        val straight = NavModeRule.distanceM(lotto, duomo)
        val estimate = NavTrip(NavModeRule.roadM(straight, NavTravelMode.DRIVING), NavModeRule.etaMin(straight, NavTravelMode.DRIVING)!! * 60, exact = false)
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
