package com.jarvis.voice.mobile.glasses.nav

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Blocco `nav` (DESIGN-nav-voce.md 3.1): richiesta dai due ingressi, esito, nessuna coordinata. */
class NavVoiceModelTest {

    private fun tool(name: String, args: String): NavRequest.Parsed = NavRequest.fromTool(name, JSONObject(args))
    private fun content(nav: String): NavRequest.Parsed = NavRequest.fromContent(JSONObject(nav))
    private fun ok(p: NavRequest.Parsed): NavRequest = (p as? NavRequest.Parsed.Ok)?.request ?: throw AssertionError("atteso valido: $p")
    private fun bad(p: NavRequest.Parsed) = assertTrue("atteso rifiutato: $p", p is NavRequest.Parsed.Bad)

    @Test fun richiesteDellaLive() {
        // argomenti come li manda l'hub (3.2.4)
        val s = ok(tool("nav_search", """{"query":"farmacia","nearby":true,"open_now":true}"""))
        assertEquals(NavOp.SEARCH, s.op)
        assertEquals("farmacia", s.query)
        assertTrue(s.nearby && s.openNow)
        assertNull(s.mode)
        assertEquals(NavTravelMode.CYCLING, ok(tool("nav_search", """{"query":"Duomo","mode":"cycling"}""")).mode)
        assertEquals(2, ok(tool("nav_choose", """{"n":2}""")).n)
        assertEquals(NavTravelMode.WALKING, ok(tool("nav_choose", """{"mode":"walking"}""")).mode)
        assertNull(ok(tool("nav_start", "{}")).n)
        assertEquals(NavOp.STOP, ok(tool("nav_stop", "{}")).op)
        assertEquals(NavOp.STATUS, ok(tool("nav_status", "{}")).op)
        // rifiuti: chiavi in più, op o pick negli argomenti, choose vuoto, n fuori, query vuota
        bad(tool("nav_search", """{"query":"x","cosa":"y"}"""))
        bad(tool("nav_search", """{"op":"search","query":"x"}"""))
        bad(tool("nav_choose", """{"n":1,"pick":"k3f9a2"}"""))
        bad(tool("nav_choose", "{}"))
        bad(tool("nav_choose", """{"n":0}"""))
        bad(tool("nav_choose", """{"n":5}"""))
        bad(tool("nav_search", """{"query":""}"""))
        bad(tool("nav_search", """{"query":"   "}"""))
        bad(tool("nav_stop", """{"n":1}"""))
        bad(tool("nav_status", """{"query":"x"}"""))
        bad(tool("glasses_clear", "{}"))
    }

    @Test fun richiesteDellaCatenaMostra() {
        // esempi di 3.1.1
        val s = ok(content("""{"op": "search", "query": "farmacia", "mode": "walking", "nearby": true, "open_now": true}"""))
        assertEquals(NavTravelMode.WALKING, s.mode)
        val c = ok(content("""{"op": "choose", "n": 2, "mode": "cycling", "pick": "k3f9a2"}"""))
        assertEquals("k3f9a2", c.pick)
        assertEquals(2, c.n)
        ok(content("""{"op": "start",  "n": 2, "mode": "walking", "pick": "k3f9a2"}"""))
        ok(content("""{"op": "stop"}"""))
        ok(content("""{"op": "status"}"""))
        bad(content("""{"op":"search"}"""))
        bad(content("""{"op":"search","query":"${"a".repeat(121)}"}"""))
        ok(content("""{"op":"search","query":"${"a".repeat(120)}"}"""))
        bad(content("""{"op":"search","query":"a\nb"}"""))
        bad(content("""{"op":"search","query":"x","n":1}"""))
        bad(content("""{"op":"search","query":"x","nearby":"si"}"""))
        bad(content("""{"op":"search","query":"x","mode":"bici"}"""))
        bad(content("""{"op":"choose","pick":"K3F9A2","n":1}"""))
        bad(content("""{"op":"choose","pick":"k3f9a","n":1}"""))
        bad(content("""{"op":"stop","pick":"k3f9a2"}"""))
        bad(content("""{"op":"status","query":"x"}"""))
        bad(content("""{"op":"go"}"""))
        bad(content("""{"query":"x"}"""))
    }

    @Test fun toStringSenzaQuery() {
        val r = ok(content("""{"op":"search","query":"Via Torino 5"}"""))
        assertFalse(r.toString().contains("Torino"))
    }

    @Test fun esitoComeIl3_1_2() {
        val out = NavOutcome(
            op = NavOp.SEARCH, status = NavStatus.OK, stage = NavStage.LIST, lens = NavLensField.SHOWN,
            worn = true, wornKnown = true, pick = "k3f9a2", modeWhy = NavModeRule.Why.NEAR,
            results = listOf(
                NavResultItem(1, "Farmacia Centrale", "Via Roma 3, Milano", 350, NavTravelMode.WALKING, 6, "ChIJx"),
                NavResultItem(2, "Farmacia Garibaldi", "Corso Garibaldi 50, Milano", 820, NavTravelMode.DRIVING, 4, "ChIJy"),
            ),
        )
        val expected = JSONObject("""{
          "op": "search", "status": "ok", "stage": "list", "lens": "shown", "worn": true, "pick": "k3f9a2", "mode_why": "near",
          "results": [
            {"n": 1, "name": "Farmacia Centrale", "address": "Via Roma 3, Milano", "distance_m": 350, "mode": "walking", "eta_min": 6, "place_id": "ChIJx"},
            {"n": 2, "name": "Farmacia Garibaldi", "address": "Corso Garibaldi 50, Milano", "distance_m": 820, "mode": "driving", "eta_min": 4, "place_id": "ChIJy"}
          ]}""")
        assertJson(out.toJson(), (expected))
        assertEquals("lista sulla lente", out.output())
        val t = out.toToolOutcome()
        assertTrue(t.ok)
        assertJson(t.result!!, (expected))
        // nel toString niente nomi
        assertFalse(out.toString().contains("Farmacia"))
        assertFalse(out.results[0].toString().contains("Farmacia"))
        assertFalse(t.toString().contains("Farmacia"))
    }

    @Test fun esitoDErrore() {
        val out = NavOutcome.fail(NavOp.SEARCH, NavStatus.NO_LOCATION)
        assertJson(out.toJson(), (JSONObject("""{"op":"search","status":"no_location","stage":"none","lens":"none"}""")))
        val t = out.toToolOutcome()
        assertEquals("no_location", t.error)
        assertEquals("no_location", t.result!!.getString("status"))
        // message solo con search_failed e start_failed, tagliato a 120
        val f = NavOutcome.fail(NavOp.SEARCH, NavStatus.SEARCH_FAILED, "x".repeat(200)).toJson()
        assertEquals(120, f.getString("message").length)
        assertFalse(NavOutcome.fail(NavOp.SEARCH, NavStatus.NO_RESULTS, "m").toJson().has("message"))
        // stop e status senza pick
        assertFalse(NavOutcome(NavOp.STOP, NavStatus.OK, NavStage.STOPPED, pick = "abcdef").toJson().has("pick"))
    }

    @Test fun vociPulite() {
        val j = NavResultItem(1, "Bar\nSport\u0007", "  Via  Roma ", null, NavTravelMode.DRIVING, null, "bad id!").toJson()
        assertEquals("Bar Sport", j.getString("name"))
        assertEquals("Via Roma", j.getString("address"))
        assertTrue(j.isNull("distance_m"))
        assertTrue(j.isNull("eta_min"))
        assertFalse(j.has("place_id"))
        assertEquals(80, NavResultItem(1, "n".repeat(100), "", 1, NavTravelMode.WALKING, 1, null).toJson().getString("name").length)
    }

    @Test fun statoSenzaVia() {
        val s = NavStateInfo(NavStateInfo.GUIDING, "Duomo di Milano", NavTravelMode.WALKING, 1120, 840, "18:42").toJson()
        assertJson(s, (JSONObject("""{"state": "guiding", "destination": "Duomo di Milano", "mode": "walking",
            "remaining_m": 1120, "remaining_s": 840, "eta": "18:42"}""")))
        assertFalse(NavStateInfo(NavStateInfo.IDLE).toJson().has("destination"))
    }

    @Test fun puntoENessunaCoordinata() {
        assertFalse(NavHere(GeoPoint(45.123456, 9.654321), 18f, 4).toString().contains("45.12"))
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
