package com.jarvis.voice.shared.hub

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Posizione del telefono nell'offer e nella live (interfaccia `geo` fissata con l'hub il 14/12). */
class LiveGeoTest {

    private val duomo = LiveGeo(45.464211, 9.191383, 35.0, 4)

    private fun start(geo: LiveGeo? = null, extra: String? = null): HubLiveStart.Start =
        HubLiveStart.Start("c1", "hermes-marco", "Marco", "", "albani20", "", listOf("orchestrator"),
            "127.0.0.1", 9100, offerExtra = extra, device = HubLiveStart.DEVICE_GLASSES, geo = geo)

    @Test fun offer_carriesGeoAtTopLevel_nextToDevice() {
        val offer = JSONObject(start(duomo).offerJson())
        assertEquals("glasses", offer.getString("device"))
        val g = offer.getJSONObject("geo")
        assertEquals(45.464211, g.getDouble("lat"), 1e-9)
        assertEquals(9.191383, g.getDouble("lon"), 1e-9)
        assertEquals(35, g.getInt("acc_m"))
        assertEquals(4, g.getInt("age_s"))
    }

    @Test fun offer_withoutGeo_isTodays() {
        assertFalse(JSONObject(start().offerJson()).has("geo"))
    }

    @Test fun offer_geoInOfferExtraIsRemoved_whenThePeerHasItsOwn() {
        // l'hub ignora la chiave al primo livello se offer_extra ce l'ha (service.py _device_keys)
        val offer = JSONObject(start(duomo, """{"origin":"tap","geo":{"lat":1.0,"lon":2.0}}""").offerJson(command = false))
        assertFalse(offer.getJSONObject("offer_extra").has("geo"))
        assertEquals(45.464211, offer.getJSONObject("geo").getDouble("lat"), 1e-9)
    }

    @Test fun geo_withoutAccuracy_omitsAccM() {
        val g = LiveGeo(45.0, 9.0, null, 0).toJson()
        assertFalse(g.has("acc_m"))
        assertEquals(0, g.getInt("age_s"))
    }

    @Test fun message_hasTypeCallIdAndTheFix() {
        val m = JSONObject(LiveGeo.messageJson("c9", duomo))
        assertEquals("geo", m.getString("type"))
        assertEquals("c9", m.getString("call_id"))
        assertEquals(45.464211, m.getDouble("lat"), 1e-9)
        assertEquals(9.191383, m.getDouble("lon"), 1e-9)
        assertEquals(35, m.getInt("acc_m"))
        assertEquals(4, m.getInt("age_s"))
    }

    @Test fun logFields_neverCarryTheCoordinates() {
        val log = duomo.logFields()
        assertEquals("has_geo=true acc_m=35 age_s=4", log)
        assertFalse(log.contains("45.46"))
        assertFalse(log.contains("9.19"))
    }

    @Test fun toString_neverCarriesTheCoordinates_evenInsideTheStart() {
        for (text in listOf("$duomo", "${start(duomo)}")) {
            assertTrue(text, text.contains("has_geo=true"))
            assertFalse(text, text.contains("45.46"))
            assertFalse(text, text.contains("9.19"))
        }
    }

    @Test fun of_validatesAsTheHubDoes() {
        assertNotNull(LiveGeo.of(45.0, 9.0, 20.0, 1_400))
        assertEquals(1L, LiveGeo.of(45.0, 9.0, 20.0, 1_400)!!.ageS)
        assertEquals(0L, LiveGeo.of(45.0, 9.0, 20.0, -50)!!.ageS)
        assertNull(LiveGeo.of(91.0, 9.0, 20.0, 0))
        assertNull(LiveGeo.of(45.0, 181.0, 20.0, 0))
        assertNull(LiveGeo.of(Double.NaN, 9.0, 20.0, 0))
        assertNull(LiveGeo.of(45.0, 9.0, 60_000.0, 0))
        assertNull(LiveGeo.of(45.0, 9.0, 20.0, 3_601_000))
        // precisione non valida = non nota, il fix resta
        assertNull(LiveGeo.of(45.0, 9.0, -1.0, 0)!!.accM)
    }

    @Test fun distance_isRoughlyRight() {
        // Duomo - Castello Sforzesco, circa 1,2 km
        val castello = LiveGeo(45.470496, 9.179293, 10.0, 0)
        val d = LiveGeo.distanceM(duomo, castello)
        assertTrue("distanza $d", d in 1_000.0..1_300.0)
        assertEquals(0.0, LiveGeo.distanceM(duomo, duomo), 1e-6)
    }

    @Test fun updates_firstFixMoveOverThresholdOrEveryFiveMinutes() {
        val u = GeoUpdates()
        assertTrue(u.shouldSend(duomo, 0))
        u.noteSent(duomo, 0)
        // fermo: niente fino a 5 minuti
        assertFalse(u.shouldSend(duomo.copy(ageS = 0), 60_000))
        assertTrue(u.shouldSend(duomo.copy(ageS = 0), LiveGeo.MAX_INTERVAL_MS))
        // 100 m: no; circa 1,2 km: sì
        val near = LiveGeo(45.465111, 9.191383, 20.0, 0)
        assertFalse(u.shouldSend(near, 60_000))
        val castello = LiveGeo(45.470496, 9.179293, 20.0, 0)
        assertTrue(u.shouldSend(castello, 60_000))
        // un fix da celle (precisione 2 km) non conta come spostamento di 1,2 km
        assertFalse(u.shouldSend(castello.copy(accM = 2_000.0), 60_000))
        u.noteSent(castello, 60_000)
        assertEquals(castello, u.lastSent)
        assertFalse(u.shouldSend(castello, 120_000))
    }
}
