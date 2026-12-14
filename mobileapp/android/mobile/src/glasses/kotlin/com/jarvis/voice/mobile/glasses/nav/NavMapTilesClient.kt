package com.jarvis.voice.mobile.glasses.nav

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

/*
 * Client REST di Google Map Tiles API 2D (DESIGN-navigazione.md, 1.3 e 4.2), senza Android: lo
 * provano i test JVM con MockWebServer e lo usa HttpMapTileSource. Verificato con curl il 14/12
 * sera con le intestazioni Android e lo stile qui sotto: createSession 200, tile PNG 512x512 di
 * 19-28 KB, `Cache-Control: private, max-age=86400, must-revalidate`, ETag, viewport con
 * "Dati mappa ©2026 Google".
 *
 * Sessione: `POST v1/createSession?key=` con roadmap, it-IT, IT, `scaleFactor2x` + `highDpi` (tile
 * da 512 px con strade a doppio spessore: sulla lente si leggono meglio, e per la stessa area
 * servono quattro volte meno tile, quindi meno quota) e lo stile monocromatico. Il token dura
 * circa due settimane: si salva con la scadenza e con l'impronta della richiesta (se cambia lo
 * stile, il token vecchio non vale), si rinnova a scadenza o a un 4xx sui tile.
 *
 * La chiave va solo nella query; URL, chiave, token e coordinate mai nei log né nelle eccezioni
 * rilanciate.
 */

/** Sessione Map Tiles salvata. toString senza token. */
data class StoredTileSession(
    val token: String,
    /** Scadenza in epoch ms (da `expiry`, secondi). */
    val expiryEpochMs: Long,
    /** Impronta della richiesta di `createSession` che l'ha creata. */
    val requestHash: String,
    val tileSize: Int,
) {
    override fun toString(): String = "StoredTileSession(expiry=$expiryEpochMs, tileSize=$tileSize)"
}

/** Dove si salva la sessione (preferenze su Android, memoria nei test). */
interface TileSessionStore {
    fun load(): StoredTileSession?
    fun save(session: StoredTileSession?)
}

/** Esito di una richiesta di tile. */
sealed interface TileFetch {
    class Ok(val bytes: ByteArray, val etag: String?, val maxAgeS: Long?) : TileFetch
    class NotModified(val maxAgeS: Long?) : TileFetch
    /** [code] HTTP, -1 per errore di rete; [status] se dice qualcosa sulla sorgente intera. */
    data class Failed(val code: Int, val status: TileSourceStatus? = null) : TileFetch
}

class MapTilesClient(
    private val http: OkHttpClient,
    private val apiKey: () -> String,
    private val headers: () -> Map<String, String>,
    private val store: TileSessionStore,
    private val baseUrl: HttpUrl = DEFAULT_BASE_URL.toHttpUrl(),
    private val clock: () -> Long = System::currentTimeMillis,
) {

    @Volatile
    var status: TileSourceStatus = TileSourceStatus.IDLE
        private set

    @Volatile
    var sessionsCreated: Long = 0
        private set

    private var session: StoredTileSession? = null
    private var sessionRetryAtMs = 0L
    private var sessionFailures = 0

    @Volatile
    private var quotaUntilMs = 0L

    /**
     * Sessione valida (salvata o nuova), null se non si può avere adesso: chiave mancante, 403,
     * quota, rete. Dopo un errore non riprova prima della pausa ([status] dice perché).
     */
    @Synchronized
    fun session(): StoredTileSession? {
        val key = apiKey()
        if (key.isEmpty()) {
            status = TileSourceStatus.MISSING_KEY
            return null
        }
        val now = clock()
        val current = session ?: store.load()?.takeIf { it.requestHash == REQUEST_HASH }
        if (current != null && current.expiryEpochMs - EXPIRY_MARGIN_MS > now) {
            session = current
            if (status != TileSourceStatus.QUOTA || now >= quotaUntilMs) status = TileSourceStatus.READY
            return current
        }
        session = null
        if (now < sessionRetryAtMs) return null
        return createSession(key, now)
    }

    /** Il token [token] non vale più (4xx sui tile): la prossima [session] ne chiede uno nuovo. */
    @Synchronized
    fun invalidate(token: String) {
        if (session?.token == token || session == null) {
            session = null
            store.save(null)
        }
    }

    private fun createSession(key: String, now: Long): StoredTileSession? {
        val url = baseUrl.newBuilder()
            .addPathSegments("v1/createSession")
            .addQueryParameter("key", key)
            .build()
        val req = Request.Builder().url(url).withHeaders()
            .post(SESSION_REQUEST.toRequestBody(JSON))
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    sessionFailed(resp.code, now)
                    return null
                }
                val json = JSONObject(body)
                val token = json.optString("session")
                val expiryS = json.optString("expiry").toLongOrNull()
                if (token.isEmpty() || expiryS == null) {
                    sessionFailed(-1, now)
                    return null
                }
                val s = StoredTileSession(token, expiryS * 1000L, REQUEST_HASH, json.optInt("tileWidth", TILE_SIZE))
                session = s
                store.save(s)
                sessionsCreated++
                sessionFailures = 0
                sessionRetryAtMs = 0L
                status = TileSourceStatus.READY
                return s
            }
        } catch (e: IOException) {
            sessionFailed(-1, now)
            return null
        } catch (e: org.json.JSONException) {
            sessionFailed(-1, now)
            return null
        }
    }

    private fun sessionFailed(code: Int, now: Long) {
        sessionFailures++
        status = statusFor(code) ?: TileSourceStatus.SESSION_FAILED
        val pause = when (status) {
            TileSourceStatus.FORBIDDEN -> FORBIDDEN_PAUSE_MS
            TileSourceStatus.QUOTA -> QUOTA_PAUSE_MS
            else -> (SESSION_RETRY_MS shl (sessionFailures - 1).coerceAtMost(3))
        }
        if (status == TileSourceStatus.QUOTA) quotaUntilMs = now + QUOTA_PAUSE_MS
        sessionRetryAtMs = now + pause
    }

    /** Scarica il tile [key]; con [etag] chiede la rivalidazione (304 se non è cambiato). */
    fun tile(key: TileKey, token: String, etag: String? = null): TileFetch {
        if (clock() < quotaUntilMs) return TileFetch.Failed(429, TileSourceStatus.QUOTA)
        val url = baseUrl.newBuilder()
            .addPathSegments("v1/2dtiles/${key.z}/${key.x}/${key.y}")
            .addQueryParameter("session", token)
            .addQueryParameter("key", apiKey())
            .build()
        val b = Request.Builder().url(url).withHeaders().get()
        if (etag != null) b.header("If-None-Match", etag)
        return try {
            http.newCall(b.build()).execute().use { resp ->
                val maxAge = maxAgeS(resp.header("Cache-Control"))
                when {
                    resp.code == 304 -> TileFetch.NotModified(maxAge)
                    resp.isSuccessful -> {
                        val bytes = resp.body?.bytes() ?: return TileFetch.Failed(-1)
                        TileFetch.Ok(bytes, resp.header("ETag"), maxAge)
                    }
                    else -> {
                        val st = statusFor(resp.code)
                        if (st == TileSourceStatus.QUOTA) {
                            quotaUntilMs = clock() + QUOTA_PAUSE_MS
                            status = TileSourceStatus.QUOTA
                        }
                        TileFetch.Failed(resp.code, st)
                    }
                }
            }
        } catch (e: IOException) {
            TileFetch.Failed(-1)
        }
    }

    /**
     * Testo dell'attribuzione (`copyright` di `tile/v1/viewport`) per il riquadro dato; null su
     * errore.
     */
    fun viewport(token: String, zoom: Int, north: Double, south: Double, east: Double, west: Double): String? {
        val url = baseUrl.newBuilder()
            .addPathSegments("tile/v1/viewport")
            .addQueryParameter("session", token)
            .addQueryParameter("key", apiKey())
            .addQueryParameter("zoom", zoom.toString())
            .addQueryParameter("north", "%.6f".format(java.util.Locale.ROOT, north))
            .addQueryParameter("south", "%.6f".format(java.util.Locale.ROOT, south))
            .addQueryParameter("east", "%.6f".format(java.util.Locale.ROOT, east))
            .addQueryParameter("west", "%.6f".format(java.util.Locale.ROOT, west))
            .build()
        return try {
            http.newCall(Request.Builder().url(url).withHeaders().get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                JSONObject(resp.body?.string().orEmpty()).optString("copyright").takeIf { it.isNotBlank() }
            }
        } catch (e: IOException) {
            null
        } catch (e: org.json.JSONException) {
            null
        }
    }

    private fun Request.Builder.withHeaders(): Request.Builder {
        for ((k, v) in headers()) if (v.isNotEmpty()) header(k, v)
        return this
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://tile.googleapis.com/"
        const val TILE_SIZE = 512
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /** Rinnovo un'ora prima della scadenza dichiarata. */
        const val EXPIRY_MARGIN_MS = 3_600_000L
        const val SESSION_RETRY_MS = 15_000L
        const val FORBIDDEN_PAUSE_MS = 5 * 60_000L
        const val QUOTA_PAUSE_MS = 10 * 60_000L

        /**
         * Stile per il display additivo (nero = trasparente): tutto spento, poi accesi solo il
         * fondo nero, l'acqua appena visibile e le strade in tre grigi (locali scure, principali
         * medie, veloci chiare). Tutte sotto il percorso in luminosità (ciano circa 61%: veloci 45%,
         * principali 35%, locali 25%), così anche con poca saturazione in pieno giorno il percorso
         * resta la cosa più chiara della mappa, non le tangenziali (review lente del 14/12). Niente etichette (con la mappa ruotata sarebbero storte), niente
         * punti d'interesse, trasporti, confini. Base: `PROGETTO-maps-display.md` sezione E.
         */
        val STYLES: JSONArray = JSONArray().apply {
            put(style(null, null, "visibility" to "off"))
            put(style("landscape", "geometry", "visibility" to "on", "color" to "#000000"))
            put(style("water", "geometry", "visibility" to "on", "color" to "#101418"))
            put(style("road.local", "geometry.fill", "visibility" to "on", "color" to "#404040"))
            put(style("road.arterial", "geometry.fill", "visibility" to "on", "color" to "#5a5a5a"))
            put(style("road.highway", "geometry.fill", "visibility" to "on", "color" to "#737373"))
        }

        /** Corpo di `createSession`. */
        val SESSION_REQUEST: String = JSONObject().apply {
            put("mapType", "roadmap")
            put("language", "it-IT")
            put("region", "IT")
            put("scale", "scaleFactor2x")
            put("highDpi", true)
            put("styles", STYLES)
        }.toString()

        /** Impronta della richiesta: un token creato con un'altra richiesta (stile diverso) non vale. */
        val REQUEST_HASH: String = MessageDigest.getInstance("SHA-256")
            .digest(SESSION_REQUEST.toByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }

        private fun style(feature: String?, element: String?, vararg stylers: Pair<String, Any>): JSONObject =
            JSONObject().apply {
                feature?.let { put("featureType", it) }
                element?.let { put("elementType", it) }
                put("stylers", JSONArray().apply { stylers.forEach { (k, v) -> put(JSONObject().put(k, v)) } })
            }

        /** Stato della sorgente per un codice HTTP; null se non dice niente sulla sorgente intera. */
        fun statusFor(code: Int): TileSourceStatus? = when (code) {
            401, 403 -> TileSourceStatus.FORBIDDEN
            429 -> TileSourceStatus.QUOTA
            else -> null
        }

        /** `max-age` di un `Cache-Control`, null se manca. */
        fun maxAgeS(cacheControl: String?): Long? =
            cacheControl?.split(',')
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith("max-age=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim()
                ?.toLongOrNull()
    }
}

/**
 * Cache dei tile compressi (PNG come arrivano), solo in memoria, LRU per numero di voci e byte
 * (DESIGN 1.3: niente copie su disco, niente prefetch). Con scadenza da `max-age` ed ETag per la
 * rivalidazione. Thread-safe. Tempi in ms di un orologio monotono a scelta del chiamante.
 */
class TileByteCache(private val maxEntries: Int = 64, private val maxBytes: Long = 6L * 1024 * 1024) {

    class Entry(val bytes: ByteArray, val etag: String?, val expiresAtMs: Long) {
        fun expired(nowMs: Long) = nowMs >= expiresAtMs
    }

    private val map = LinkedHashMap<TileKey, Entry>(maxEntries, 0.75f, true)
    private var bytes = 0L

    @Synchronized
    fun get(key: TileKey): Entry? = map[key]

    @Synchronized
    fun put(key: TileKey, entry: Entry) {
        map.put(key, entry)?.let { bytes -= it.bytes.size }
        bytes += entry.bytes.size
        val it = map.entries.iterator()
        while ((map.size > maxEntries || bytes > maxBytes) && it.hasNext()) {
            val e = it.next()
            if (e.key == key && map.size == 1) break
            bytes -= e.value.bytes.size
            it.remove()
        }
    }

    /** Rinnova la scadenza dopo un 304. */
    @Synchronized
    fun refresh(key: TileKey, expiresAtMs: Long) {
        val e = map[key] ?: return
        map[key] = Entry(e.bytes, e.etag, expiresAtMs)
    }

    @Synchronized
    fun clear() {
        map.clear()
        bytes = 0
    }

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun totalBytes(): Long = bytes
}
