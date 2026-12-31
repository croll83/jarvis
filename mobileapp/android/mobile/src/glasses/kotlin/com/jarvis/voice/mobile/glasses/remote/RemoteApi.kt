package com.jarvis.voice.mobile.glasses.remote

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Canale HTTP del telefono verso glasses-remote (TELECOMANDO.md, sezione 11.4): porta privata
 * esposta solo alla tailnet, `Authorization: Bearer <PHONE_TOKEN>`, corpi JSON piccoli. Prende il
 * posto della WebSocket persistente: il servizio raggiunge il telefono solo con FCM, il telefono
 * risponde e si registra con queste chiamate.
 *
 * Chiamate bloccanti (OkHttp sincrono, timeout di 3 s): mai dal thread principale. Nessuna
 * dipendenza Android: si prova con MockWebServer.
 */
class RemoteApi(
    private val client: OkHttpClient,
    private val endpoint: () -> Endpoint?,
) {
    /** [baseUrl] senza barra finale, per esempio `http://100.88.84.81:5012`. */
    data class Endpoint(val baseUrl: String, val token: String)

    sealed interface Result<out T> {
        data class Ok<T>(val value: T) : Result<T>
        /** 401/403: token del telefono sbagliato. */
        data object Unauthorized : Result<Nothing>
        /** Rete, HTTP diverso da 2xx, risposta non leggibile, oppure token o indirizzo mancanti. */
        data class Failed(val why: String) : Result<Nothing>

        fun valueOrNull(): T? = (this as? Ok<T>)?.value
    }

    /** POST /phone/fcm-token: FID di questa installazione (onRegistered), versione, interruttore. */
    fun registerFid(fid: String, app: String, remoteOn: Boolean): Result<Unit> =
        post("/phone/fcm-token", JSONObject().put("fid", fid).put("app", app).put("remote_on", remoteOn)) { }

    /** POST /phone/ack. Ok(true) = il comando vale ancora (`keep`); Ok(false) = chiudilo subito. */
    fun ack(ack: RemoteAck): Result<Boolean> = post("/phone/ack", ack.toJson()) { it?.optBoolean("keep", false) == true }

    /** POST /phone/state, solo con il foreground service acceso. */
    fun state(state: RemoteState): Result<Unit> = post("/phone/state", state.toJson()) { }

    /** POST /phone/config: interruttore "Telecomando attivo" (spento = il servizio risponde `disabled`). */
    fun config(remoteOn: Boolean): Result<Unit> = post("/phone/config", JSONObject().put("remote_on", remoteOn)) { }

    /** POST /phone/pair/window: apre (5 minuti) o chiude la finestra di abbinamento. */
    fun pairWindow(open: Boolean): Result<Unit> = post("/phone/pair/window", JSONObject().put("open", open)) { }

    /** GET /phone/pair/pending: la richiesta in sospeso, null se non ce n'è (204). */
    fun pairPending(): Result<PairRequest?> = get("/phone/pair/pending") { it?.let(PairRequest::parse) }

    /** Da chiamare solo dopo BiometricPrompt riuscito. Ok(false) = richiesta assente o scaduta. */
    fun pairApprove(pairId: String, name: String): Result<Boolean> =
        post("/phone/pair/approve", JSONObject().put("pair_id", pairId).put("name", name)) { it?.optBoolean("ok", false) == true }

    fun pairDeny(pairId: String): Result<Boolean> =
        post("/phone/pair/deny", JSONObject().put("pair_id", pairId)) { it?.optBoolean("ok", false) == true }

    fun devices(): Result<List<PairedDevice>> = get("/phone/devices") { PairedDevice.parseList(it ?: JSONObject()) }

    /** POST /phone/devices/revoke: risponde con la lista aggiornata. */
    fun revoke(deviceId: String): Result<List<PairedDevice>> =
        post("/phone/devices/revoke", JSONObject().put("device_id", deviceId)) { PairedDevice.parseList(it ?: JSONObject()) }

    /** POST /phone/test: il servizio manda un messaggio `test`. Ok(null) = inviato, Ok(errore) = non inviato. */
    fun test(): Result<String?> = post("/phone/test", JSONObject()) { body ->
        if (body?.optBoolean("ok", false) == true) null else body?.optString("err", "")?.ifEmpty { null } ?: "errore"
    }

    /** Esito di [fetchShow]. */
    sealed interface ShowFetch {
        data class Ok(val content: JSONObject) : ShowFetch
        /** 404: contenuto già consegnato o scaduto sul servizio (60 s). */
        data object Gone : ShowFetch
        data object Unauthorized : ShowFetch
        data class Failed(val why: String) : ShowFetch
    }

    /**
     * GET /phone/show/<id> (D, "mostra sugli occhiali"): 200 `{"id","content"}` oppure 404
     * `{"err":"gone"}`. [id] solo base64url (finisce nel percorso).
     */
    fun fetchShow(id: String): ShowFetch {
        if (!RemotePushGate.SHOW_ID.matches(id)) return ShowFetch.Failed("id non valido")
        val ep = endpoint() ?: return ShowFetch.Failed("token o indirizzo mancanti")
        val url = ep.baseUrl.trimEnd('/').toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("phone/show")?.addPathSegment(id)?.build()
            ?: return ShowFetch.Failed("indirizzo non valido")
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${ep.token}").get().build()
        return try {
            client.newCall(req).execute().use { resp ->
                when {
                    resp.code == 401 || resp.code == 403 -> ShowFetch.Unauthorized
                    resp.code == 404 -> ShowFetch.Gone
                    !resp.isSuccessful -> ShowFetch.Failed("HTTP ${resp.code}")
                    else -> {
                        val body = JSONObject(resp.body?.string().orEmpty())
                        if (body.optString("id") != id) return ShowFetch.Failed("id diverso")
                        val content = body.optJSONObject("content") ?: return ShowFetch.Failed("contenuto assente")
                        ShowFetch.Ok(content)
                    }
                }
            }
        } catch (e: IOException) {
            ShowFetch.Failed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } catch (e: org.json.JSONException) {
            ShowFetch.Failed("risposta non valida")
        }
    }

    /** POST /phone/show/ack: esito del contenuto sulla lente (il servizio risponde sempre `{"ok":true}`). */
    fun ackShow(ack: ShowAck): Result<Unit> = post("/phone/show/ack", ack.toJson()) { }

    /** Esito di [diary]. */
    sealed interface DiaryPost {
        data object Ok : DiaryPost
        data object Unauthorized : DiaryPost
        /** 429: troppi pacchetti o eventi, il pacchetto si tiene e si rimanda dopo [retryS] secondi. */
        data class Later(val retryS: Int) : DiaryPost
        /**
         * 4xx diverso da 401/403/429: il servizio non lo vuole (400 = pacchetto non valido, da
         * buttare; 404 = servizio senza diario; 413 = troppo grande).
         */
        data class Rejected(val code: Int) : DiaryPost
        /** Rete, 5xx, token o indirizzo mancanti: si riprova più tardi. */
        data class Failed(val why: String) : DiaryPost
    }

    /**
     * POST /phone/diary (DIAGNOSI-066.md, sezione 7; glasses-remote `diary.py`): un pacchetto del
     * diario remoto, già in JSON ([DiaryBuffer.batch]). 200 `{"ok":true,"n","last_seq"}`; 429
     * `{"err":"rate","retry_s"}`; 400 `{"err":"bad_request","why"}`.
     */
    fun diary(json: String): DiaryPost {
        val ep = endpoint() ?: return DiaryPost.Failed("token o indirizzo mancanti")
        val req = try {
            Request.Builder().url(ep.baseUrl.trimEnd('/') + "/phone/diary")
                .header("Authorization", "Bearer ${ep.token}")
                .post(json.toRequestBody(JSON))
                .build()
        } catch (e: IllegalArgumentException) {
            return DiaryPost.Failed("indirizzo non valido")
        }
        return try {
            client.newCall(req).execute().use { resp ->
                when {
                    resp.code == 401 || resp.code == 403 -> DiaryPost.Unauthorized
                    resp.isSuccessful -> DiaryPost.Ok
                    resp.code == 429 -> DiaryPost.Later(
                        runCatching { JSONObject(resp.body?.string().orEmpty()).optInt("retry_s", 60) }.getOrDefault(60)
                            .coerceIn(1, 3_600),
                    )
                    resp.code in 400..499 -> DiaryPost.Rejected(resp.code)
                    else -> DiaryPost.Failed("HTTP ${resp.code}")
                }
            }
        } catch (e: IOException) {
            DiaryPost.Failed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        }
    }

    // ── interno ─────────────────────────────────────────────────────────────

    private fun <T> post(path: String, body: JSONObject, parse: (JSONObject?) -> T): Result<T> =
        call(path, parse) { it.post(body.toString().toRequestBody(JSON)) }

    private fun <T> get(path: String, parse: (JSONObject?) -> T): Result<T> = call(path, parse) { it.get() }

    private fun <T> call(path: String, parse: (JSONObject?) -> T, method: (Request.Builder) -> Request.Builder): Result<T> {
        val ep = endpoint() ?: return Result.Failed("token o indirizzo mancanti")
        val req = try {
            method(Request.Builder().url(ep.baseUrl.trimEnd('/') + path))
                .header("Authorization", "Bearer ${ep.token}")
                .build()
        } catch (e: IllegalArgumentException) {
            return Result.Failed("indirizzo non valido")
        }
        return try {
            client.newCall(req).execute().use { resp ->
                when {
                    resp.code == 401 || resp.code == 403 -> Result.Unauthorized
                    !resp.isSuccessful -> Result.Failed("HTTP ${resp.code}")
                    else -> {
                        val text = resp.body?.string().orEmpty()
                        val json = if (resp.code == 204 || text.isBlank()) null else JSONObject(text)
                        Result.Ok(parse(json))
                    }
                }
            }
        } catch (e: IOException) {
            Result.Failed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        } catch (e: org.json.JSONException) {
            Result.Failed("risposta non valida")
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /** Tutto entro 3 s: un ack in ritardo vale comunque `keep:false`, meglio sapere presto. */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
