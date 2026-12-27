package com.jarvis.voice.mobile.glasses.home

import com.jarvis.voice.mobile.glasses.home.HomeSource.Esito
import com.jarvis.voice.mobile.glasses.home.HomeSource.Vista
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Le tre chiamate del menu Casa verso l'orchestrator (DESIGN-casa-occhiali.md, sezione 5). Il token
 * va solo nell'header, mai nella query. Chiamate bloccanti, mai dal thread dei gesti. Nessuna
 * dipendenza Android: si prova con MockWebServer.
 */
class HomeApi(
    client: OkHttpClient = OkHttpClient(),
    private val vistaMs: Long = VISTA_MS,
    private val comandoMs: Long = COMANDO_MS,
    private val endpoint: () -> Endpoint?,
) : HomeSource {

    /** [baseUrl] come da `httpBaseUrl`, [deviceId] quello degli occhiali. */
    data class Endpoint(val baseUrl: String, val token: String, val deviceId: String) {
        override fun toString() = "Endpoint"
    }

    /** La richiesta è uscita dal telefono? Se no il comando di sicuro non è partito. */
    private class Partita { @Volatile var si = false }

    private val http = client.newBuilder()
        .followRedirects(false)
        .eventListenerFactory { call ->
            object : EventListener() {
                override fun requestHeadersStart(call: Call) { call.request().tag(Partita::class.java)?.si = true }
            }
        }
        .build()
    private val perVista = http.newBuilder().callTimeout(vistaMs, TimeUnit.MILLISECONDS).build()
    // Di serie OkHttp ripete da solo una richiesta su una connessione caduta: un varco si aprirebbe
    // due volte. E ogni comando ha una connessione sua: il server chiude quelle ferme da 5 s, OkHttp
    // se ne accorge solo dopo 10, e in mezzo il comando andrebbe perso con un "non so se è partito"
    private val perComandi = http.newBuilder()
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .callTimeout(comandoMs, TimeUnit.MILLISECONDS)
        .readTimeout(comandoMs, TimeUnit.MILLISECONDS)
        .build()

    override fun vista(casa: String?, rev: String?): Vista {
        val ep = endpoint() ?: return Vista.Errore(NON_CONFIGURATO, TESTO_NON_CONFIGURATO)
        val url = url(ep, "vista")?.newBuilder()?.apply {
            casa?.let { addQueryParameter("casa", it) }
            rev?.let { addQueryParameter("rev", it) }
        }?.build() ?: return Vista.Errore(NON_CONFIGURATO, TESTO_NON_CONFIGURATO)
        return try {
            perVista.newCall(richiesta(ep).url(url).get().build()).execute().use { r ->
                when {
                    r.code == 204 -> Vista.Uguale
                    r.code == 200 -> HomeVista.parse(JSONObject(r.body?.string().orEmpty()))?.let { Vista.Ok(it) }
                        ?: Vista.Errore("versione", "Aggiorna Jarvis")
                    else -> {
                        val corpo = r.body?.string()
                        val (codice, testo) = errore(r.code, corpo)
                        val o = oggetto(corpo)
                        Vista.Errore(codice, testo, HomeVista.case(o), o.optString("qui"))
                    }
                }
            }
        } catch (e: IOException) {
            Vista.SenzaRete
        } catch (e: JSONException) {
            Vista.SenzaRete
        }
    }

    override fun azione(gesto: String, casa: String, riga: String, op: String): Esito =
        comando("azione", JSONObject().put("gesto", gesto).put("casa", casa).put("riga", riga).put("op", op))

    override fun conferma(id: String, si: Boolean): Esito =
        comando("conferma", JSONObject().put("id", id).put("risposta", if (si) "si" else "no"))

    private fun comando(percorso: String, corpo: JSONObject): Esito {
        val ep = endpoint() ?: return Esito.Errore(NON_CONFIGURATO, TESTO_NON_CONFIGURATO)
        val url = url(ep, percorso) ?: return Esito.Errore(NON_CONFIGURATO, TESTO_NON_CONFIGURATO)
        val partita = Partita()
        val req = richiesta(ep).url(url).tag(Partita::class.java, partita).post(corpo.toString().toRequestBody(JSON)).build()
        return try {
            perComandi.newCall(req).execute().use { r ->
                if (r.code != 200) return errore(r.code, r.body?.string()).let { (c, t) ->
                    // 5xx senza la risposta di Jarvis (un proxy, un guasto a metà): può essere partito
                    if (c == GENERICO && r.code >= 500) Esito.Incerto else Esito.Errore(c, t)
                }
                val o = JSONObject(r.body?.string().orEmpty())
                when (o.optString("esito")) {
                    "fatto" -> Esito.Fatto
                    "conferma" -> Esito.Conferma(o.optString("id"), o.optString("testo"), o.optInt("ttl_s", CONFERMA_TTL_S))
                        .takeIf { it.id.isNotEmpty() } ?: Esito.Incerto
                    else -> Esito.Incerto
                }
            }
        } catch (e: IOException) {
            if (partita.si) Esito.Incerto else Esito.SenzaRete
        } catch (e: JSONException) {
            Esito.Incerto
        }
    }

    private fun url(ep: Endpoint, percorso: String) =
        ep.baseUrl.trimEnd('/').toHttpUrlOrNull()?.newBuilder()?.addPathSegments("api/casa/$percorso")?.build()

    private fun richiesta(ep: Endpoint) = Request.Builder()
        .header("Authorization", "Bearer ${ep.token}")
        .header("X-Device-Id", ep.deviceId)

    /** Codice e testo di un errore: il testo lo scrive il server, qui i ripieghi se non c'è. */
    private fun errore(http: Int, corpo: String?): Pair<String, String> {
        val o = oggetto(corpo)
        val codice = o.optString("errore")
        val testo = o.optString("testo")
        return when {
            codice.isNotEmpty() && testo.isNotEmpty() -> codice to testo
            http == 404 -> ASSENTE to "Casa non ancora attiva su Jarvis"
            http == 401 || http == 403 -> "auth" to "Non autorizzato"
            else -> GENERICO to "Jarvis non risponde ($http)"
        }
    }

    private fun oggetto(corpo: String?): JSONObject =
        try { JSONObject(corpo.orEmpty()) } catch (e: JSONException) { JSONObject() }

    companion object {
        const val VISTA_MS = 4_000L
        const val COMANDO_MS = 10_000L
        const val CONFERMA_TTL_S = 30
        const val NON_CONFIGURATO = "non_configurato"
        /** Orchestrator di prima: il percorso non esiste. */
        const val ASSENTE = "assente"
        private const val GENERICO = "http"
        private const val TESTO_NON_CONFIGURATO = "Non configurato"
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
