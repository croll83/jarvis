package com.jarvis.voice.mobile.glasses.home

import com.jarvis.voice.mobile.glasses.home.HomeSource.Esito
import com.jarvis.voice.mobile.glasses.home.HomeSource.Vista
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** HomeApi contro un orchestrator finto (MockWebServer), con i corpi di DESIGN-casa-occhiali.md. */
class HomeApiTest {

    private val server = MockWebServer()
    private var configurato = true
    private val api = HomeApi(vistaMs = 700, comandoMs = 900) {
        if (configurato) HomeApi.Endpoint(server.url("/").toString().trimEnd('/'), "tok123", "AABBCCDDEEF2") else null
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val esempio = """{
      "v": 1, "rev": "5b1e09c2aa41", "casa": "casa_a", "nome": "Casa A", "online": true, "eta_s": 0,
      "case": [{"id": "casa_a", "nome": "Casa A"}, {"id": "casa_b", "nome": "Casa B"}],
      "qui": "casa_b", "home": ["accese", "stanze", "scenari", "mai_vista"],
      "pagine": {
        "stanze": {"t": "Stanze", "p": ["z.nord", "z.assente"]},
        "z.nord": {"t": "Ala Nord", "su": "stanze", "p": ["s.rossa"], "s": "1 accesa"},
        "s.rossa": {"t": "Sala Rossa", "su": "z.nord", "s": "1 accesa", "m": "21,4° · 45%", "ic": "sofa", "r": ["c1", "x1", "x2"]},
        "scenari": {"t": "Scenari", "r": ["b1"]}
      },
      "righe": {
        "c1": {"t": "Lume", "k": "tog", "ic": "floor-lamp", "z": "Sala Rossa", "s": "accesa", "on": true, "ok": true},
        "b1": {"t": "Scenario 1", "k": "run", "s": "", "ok": true},
        "x1": {"t": "Tipo nuovo", "k": "liv", "s": "3", "ok": true}
      }
    }"""

    @Test fun `vista - corpo, richiesta e token solo nell'header`() {
        server.enqueue(json(esempio))
        val v = (api.vista("casa_a", "abc") as Vista.Ok).vista
        assertEquals("5b1e09c2aa41", v.rev)
        assertEquals(listOf("accese", "stanze", "scenari"), v.home)
        assertEquals(listOf("z.nord"), v.pagine.getValue("stanze").pagine)
        // Tipo sconosciuto e riga assente scartati
        assertEquals(listOf("c1"), v.pagine.getValue("s.rossa").righe)
        assertEquals("21,4° · 45%", v.pagine.getValue("s.rossa").testata)
        assertTrue(v.righe.getValue("c1").accesa)
        assertEquals("casa_b", v.qui)
        assertEquals("sofa", v.pagine.getValue("s.rossa").icona)
        assertEquals("", v.pagine.getValue("z.nord").icona)
        assertEquals("floor-lamp", v.righe.getValue("c1").icona)
        val r = server.takeRequest()
        assertEquals("/api/casa/vista?casa=casa_a&rev=abc", r.path)
        assertEquals("Bearer tok123", r.getHeader("Authorization"))
        assertEquals("AABBCCDDEEF2", r.getHeader("X-Device-Id"))
        assertFalse(r.requestUrl.toString().contains("tok123"))
    }

    @Test fun `vista - senza casa né rev`() {
        server.enqueue(json(esempio))
        api.vista(null, null)
        assertEquals("/api/casa/vista", server.takeRequest().path)
    }

    @Test fun `vista - 204, versione nuova, errori`() {
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(Vista.Uguale, api.vista("casa_a", "x"))
        server.enqueue(json("""{"v":2,"casa":"casa_a"}"""))
        assertEquals(Vista.Errore("versione", "Aggiorna Jarvis"), api.vista(null, null))
        server.enqueue(json("""{"errore":"export_assente","testo":"Apri una volta la dashboard"}""", 503))
        assertEquals(Vista.Errore("export_assente", "Apri una volta la dashboard"), api.vista(null, null))
        // Con l'elenco delle case: da una casa spenta si passa all'altra
        server.enqueue(json("""{"errore":"ha_offline","testo":"Casa non raggiungibile","qui":"casa_a","case":[{"id":"casa_a","nome":"Casa A"},{"id":"casa_b","nome":"Casa B"}]}""", 503))
        assertEquals(Vista.Errore("ha_offline", "Casa non raggiungibile", CaseFinte.case, "casa_a"), api.vista("casa_a", null))
        server.enqueue(json("""{"errore":"auth","testo":"Non autorizzato"}""", 401))
        assertEquals(Vista.Errore("auth", "Non autorizzato"), api.vista(null, null))
        // Orchestrator di prima: il 404 di FastAPI non ha il campo errore
        server.enqueue(json("""{"detail":"Not Found"}""", 404))
        assertEquals(Vista.Errore(HomeApi.ASSENTE, "Casa non ancora attiva su Jarvis"), api.vista(null, null))
    }

    @Test fun `vista - JSON rotto, lenta, rete caduta`() {
        server.enqueue(json("non json"))
        assertEquals(Vista.SenzaRete, api.vista(null, null))
        server.enqueue(json(esempio).setHeadersDelay(2, TimeUnit.SECONDS))
        assertEquals(Vista.SenzaRete, api.vista(null, null))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertEquals(Vista.SenzaRete, api.vista(null, null))
    }

    @Test fun `azione - corpo ed esiti`() {
        server.enqueue(json("""{"esito":"fatto"}"""))
        assertEquals(Esito.Fatto, api.azione("g1", "casa_a", "c1", "off"))
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/api/casa/azione", r.path)
        val o = JSONObject(r.body.readUtf8())
        assertEquals(listOf("g1", "casa_a", "c1", "off"), listOf("gesto", "casa", "riga", "op").map { o.getString(it) })
        server.enqueue(json("""{"esito":"conferma","id":"k1","testo":"Avviare?","ttl_s":30}"""))
        assertEquals(Esito.Conferma("k1", "Avviare?", 30), api.azione("g2", "casa_a", "b1", "avvia"))
        server.enqueue(json("""{"esito":"incerto"}"""))
        assertEquals(Esito.Incerto, api.azione("g3", "casa_a", "b1", "avvia"))
        server.enqueue(json("""{"errore":"pausa","testo":"Aspetta un attimo"}""", 409))
        assertEquals(Esito.Errore("pausa", "Aspetta un attimo"), api.azione("g4", "casa_a", "b1", "avvia"))
    }

    @Test fun `conferma - sì e no`() {
        server.enqueue(json("""{"esito":"fatto"}"""))
        server.enqueue(json("""{"errore":"scaduta","testo":"Conferma scaduta"}""", 410))
        assertEquals(Esito.Fatto, api.conferma("k1", true))
        assertEquals(Esito.Errore("scaduta", "Conferma scaduta"), api.conferma("k1", false))
        assertEquals("si", JSONObject(server.takeRequest().body.readUtf8()).getString("risposta"))
        assertEquals("no", JSONObject(server.takeRequest().body.readUtf8()).getString("risposta"))
    }

    @Test fun `comando uscito e risposta persa - incerto, mai ripetuto`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(json("""{"esito":"fatto"}"""))
        assertEquals(Esito.Incerto, api.azione("g1", "casa_a", "c1", "off"))
        assertEquals(1, server.requestCount)
        server.takeRequest()
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test fun `comando su una connessione già aperta che cade - non ripetuto`() {
        server.enqueue(json("""{"esito":"fatto"}""").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        assertEquals(Esito.Fatto, api.azione("g1", "casa_a", "c1", "off"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(json("""{"esito":"fatto"}"""))
        assertFalse(api.azione("g2", "casa_a", "c1", "on") is Esito.Fatto)
    }

    @Test fun `connessione chiusa dal server fra due richieste - comando e vista vanno lo stesso`() {
        // uvicorn chiude una connessione ferma dopo 5 s, OkHttp la ricontrolla solo dopo 10
        server.enqueue(json("""{"esito":"fatto"}""").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        assertEquals(Esito.Fatto, api.azione("g1", "casa_a", "c1", "off"))
        Thread.sleep(100)
        server.enqueue(json("""{"esito":"fatto"}"""))
        assertEquals(Esito.Fatto, api.azione("g2", "casa_a", "c1", "on"))
        server.enqueue(json(esempio).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        assertTrue(api.vista(null, null) is Vista.Ok)
        Thread.sleep(100)
        server.enqueue(json(esempio))
        assertTrue(api.vista(null, null) is Vista.Ok)
        assertEquals(4, server.requestCount)
    }

    @Test fun `comando lento o 5xx senza risposta di Jarvis - incerto`() {
        server.enqueue(json("""{"esito":"fatto"}""").setHeadersDelay(3, TimeUnit.SECONDS))
        assertEquals(Esito.Incerto, api.azione("g1", "casa_a", "c1", "off"))
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>"))
        assertEquals(Esito.Incerto, api.azione("g2", "casa_a", "c1", "off"))
    }

    @Test fun `server spento - il comando non è mai uscito`() {
        val porta = server.port
        server.shutdown()
        val a = HomeApi(vistaMs = 700, comandoMs = 900) { HomeApi.Endpoint("http://127.0.0.1:$porta", "t", "d") }
        assertEquals(Esito.SenzaRete, a.azione("g1", "casa_a", "c1", "off"))
        assertEquals(Vista.SenzaRete, a.vista(null, null))
    }

    @Test fun `non configurato - nessuna richiesta`() {
        configurato = false
        assertTrue(api.vista(null, null) is Vista.Errore)
        assertTrue(api.azione("g1", "casa_a", "c1", "off") is Esito.Errore)
        assertEquals(0, server.requestCount)
    }
}
