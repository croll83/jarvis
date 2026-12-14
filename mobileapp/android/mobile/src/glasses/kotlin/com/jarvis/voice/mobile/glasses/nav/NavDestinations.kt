package com.jarvis.voice.mobile.glasses.nav

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.concurrent.TimeUnit

/** Un preferito: nome ("casa"), sinonimi e coordinate. toString senza coordinate. */
data class NavFavorite(val name: String, val point: GeoPoint, val aliases: List<String> = emptyList()) {
    override fun toString(): String = "NavFavorite(name=$name, aliases=$aliases)"

    fun destination(): NavDestination = NavDestination.Coordinates(point, name)
}

/** Un risultato della ricerca Places (New). toString senza coordinate. */
data class NavPlace(val placeId: String, val name: String, val point: GeoPoint?) {
    override fun toString(): String = "NavPlace(name=$name)"

    fun destination(): NavDestination = NavDestination.Place(placeId, name)
}

/** Esito di una ricerca. */
sealed interface NavSearchResult {
    data class Found(val places: List<NavPlace>) : NavSearchResult
    /** [message] in italiano, da mostrare così. */
    data class Failed(val message: String, val httpCode: Int = 0) : NavSearchResult
}

/**
 * Destinazioni (DESIGN-navigazione.md, 1.7, "Ricerca").
 *
 * 1. Preferiti locali in [NavPrefs.favoritesJson] (file `jarvis_nav`, escluso dal backup), mai
 *    nel repo e mai nei log. "casa" è un preferito come gli altri, salvato da Marco.
 * 2. Places API (New) Text Search via REST con OkHttp: `X-Goog-FieldMask` limitato a id,
 *    posizione e nome, `locationBias` di 30 km intorno all'ultimo fix, chiave ristretta ad
 *    Android quindi con `X-Android-Package` e `X-Android-Cert` ([NavKeys.androidHeaders]).
 *
 * Nel log solo il numero di risultati e il codice HTTP, mai il testo cercato (può essere un
 * indirizzo) né le coordinate.
 */
class NavDestinations(
    private val prefs: NavPrefs,
    private val apiKey: () -> String,
    private val headers: () -> Map<String, String>,
    private val client: OkHttpClient = defaultClient,
    private val baseUrl: String = PLACES_URL,
) {

    constructor(context: Context) : this(
        NavPrefs(context.applicationContext),
        apiKey = { NavKeys.mapsApiKey(context.applicationContext) },
        headers = { NavKeys.androidHeaders(context.applicationContext) },
    )

    // ── preferiti ─────────────────────────────────────────────────────────

    fun favorites(): List<NavFavorite> = parseFavorites(prefs.favoritesJson)

    /** Aggiunge o sostituisce (stesso nome) un preferito. */
    fun save(fav: NavFavorite) {
        val list = favorites().filterNot { normalize(it.name) == normalize(fav.name) } + fav
        prefs.favoritesJson = favoritesToJson(list)
    }

    fun remove(name: String) {
        prefs.favoritesJson = favoritesToJson(favorites().filterNot { normalize(it.name) == normalize(name) })
    }

    /** Il preferito che corrisponde a [query] ("casa", "a casa", "verso l'ufficio"), o null. */
    fun matchFavorite(query: String): NavFavorite? = matchFavorite(favorites(), query)

    // ── Places (New) ──────────────────────────────────────────────────────

    /**
     * Text Search. [near] = ultimo fix per il `locationBias` (30 km), null = nessun bias.
     * Thread IO, sospende.
     */
    suspend fun search(query: String, near: GeoPoint?): NavSearchResult =
        search(client, baseUrl, apiKey(), headers(), query, near)

    companion object {
        private const val TAG = "JarvisNavDest"
        const val PLACES_URL = "https://places.googleapis.com/v1/places:searchText"
        const val FIELD_MASK = "places.id,places.location,places.displayName"
        const val BIAS_RADIUS_M = 30_000.0
        const val MAX_RESULTS = 5
        private val JSON = "application/json; charset=utf-8".toMediaType()

        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }

        /** Text Search con client, indirizzo, chiave e intestazioni dati (testabile con MockWebServer). */
        suspend fun search(
            client: OkHttpClient,
            url: String,
            key: String,
            headers: Map<String, String>,
            query: String,
            near: GeoPoint?,
        ): NavSearchResult = withContext(Dispatchers.IO) {
            if (key.isEmpty()) return@withContext NavSearchResult.Failed(NavKeys.MISSING_KEY_MESSAGE)
            val body = searchBody(query, near).toString().toRequestBody(JSON)
            val req = Request.Builder().url(url).post(body)
                .header("X-Goog-Api-Key", key)
                .header("X-Goog-FieldMask", FIELD_MASK)
                .apply { headers.forEach { (k, v) -> if (v.isNotEmpty()) header(k, v) } }
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "ricerca Places: HTTP ${resp.code}")
                        return@withContext NavSearchResult.Failed(httpMessage(resp.code), resp.code)
                    }
                    val places = parsePlaces(text)
                    NavLog.i(TAG, "ricerca Places: ${places.size} risultati")
                    NavSearchResult.Found(places)
                }
            } catch (e: Exception) {
                Log.w(TAG, "ricerca Places fallita: ${e.javaClass.simpleName}")
                NavSearchResult.Failed("Ricerca non riuscita: rete non disponibile")
            }
        }

        /** Corpo della richiesta Text Search (italiano, Italia, bias di 30 km). */
        fun searchBody(query: String, near: GeoPoint?): JSONObject = JSONObject().apply {
            put("textQuery", query.trim())
            put("languageCode", "it")
            put("regionCode", "IT")
            put("maxResultCount", MAX_RESULTS)
            if (near != null) {
                put("locationBias", JSONObject().put("circle", JSONObject()
                    .put("center", JSONObject().put("latitude", near.lat).put("longitude", near.lng))
                    .put("radius", BIAS_RADIUS_M)))
            }
        }

        /** Risposta di Text Search: `places[].id`, `displayName.text`, `location`. */
        fun parsePlaces(json: String): List<NavPlace> {
            if (json.isBlank()) return emptyList()
            val arr = JSONObject(json).optJSONArray("places") ?: return emptyList()
            val out = ArrayList<NavPlace>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val id = p.optString("id").takeIf { it.isNotEmpty() } ?: continue
                val name = p.optJSONObject("displayName")?.optString("text").orEmpty().ifEmpty { id }
                val loc = p.optJSONObject("location")
                val point = if (loc != null && loc.has("latitude") && loc.has("longitude")) {
                    GeoPoint(loc.getDouble("latitude"), loc.getDouble("longitude"))
                } else null
                out.add(NavPlace(id, name, point))
            }
            return out
        }

        fun httpMessage(code: Int): String = when (code) {
            403 -> "Ricerca rifiutata da Google (chiave o certificato dell'app non abilitati)"
            429 -> "Quota della ricerca Google esaurita"
            in 500..599 -> "Ricerca Google non disponibile, riprova"
            else -> "Ricerca non riuscita (HTTP $code)"
        }

        // ── preferiti: JSON e confronto ───────────────────────────────────

        fun parseFavorites(json: String): List<NavFavorite> {
            if (json.isBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(json)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val name = o.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (!o.has("lat") || !o.has("lng")) return@mapNotNull null
                    val aliases = o.optJSONArray("aliases")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                        ?.filter { it.isNotBlank() }.orEmpty()
                    NavFavorite(name, GeoPoint(o.getDouble("lat"), o.getDouble("lng")), aliases)
                }
            }.getOrDefault(emptyList())
        }

        fun favoritesToJson(list: List<NavFavorite>): String = JSONArray().apply {
            list.forEach { f ->
                put(JSONObject().put("name", f.name).put("lat", f.point.lat).put("lng", f.point.lng)
                    .put("aliases", JSONArray(f.aliases)))
            }
        }.toString()

        /**
         * Coordinate scritte a mano per un preferito: "45.46415, 9.19160" (come le copia Google
         * Maps), anche separate da spazio o punto e virgola, oppure "45,46415; 9,19160" con la
         * virgola decimale. null = non valide o fuori scala (la latitudine prima).
         */
        fun parseCoordinates(text: String): GeoPoint? {
            val t = text.trim().removePrefix("(").removeSuffix(")").trim()
            if (t.isEmpty()) return null
            val parts: List<String> = when {
                ';' in t -> t.split(';').map { it.trim().replace(',', '.') }
                t.count { it == ',' } == 1 && t.contains(Regex(",\\s")) -> t.split(',')
                t.count { it == ',' } == 1 && !t.contains(' ') && t.count { it == '.' } == 2 -> t.split(',')
                t.count { it == ',' } == 0 -> t.split(Regex("\\s+"))
                else -> return null
            }.map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size != 2) return null
            val lat = parts[0].toDoubleOrNull() ?: return null
            val lng = parts[1].toDoubleOrNull() ?: return null
            if (lat.isNaN() || lng.isNaN() || lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
            return GeoPoint(lat, lng)
        }

        /** Minuscole, senza accenti né apostrofi, spazi singoli. */
        fun normalize(s: String): String {
            val noAccents = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            return noAccents.replace(Regex("[^a-z0-9]+"), " ").trim()
        }

        /** Parole iniziali da ignorare: "portami a casa", "verso l'ufficio", "al lavoro". */
        private val LEADING = listOf(
            "portami", "naviga", "navigazione", "andiamo", "vai", "verso", "fino", "a", "al", "allo", "alla",
            "ai", "agli", "alle", "all", "in", "da", "dal", "dalla", "il", "lo", "la", "l", "i", "gli", "le",
        )

        private fun strip(q: String): String {
            var words = normalize(q).split(' ').filter { it.isNotEmpty() }
            while (words.size > 1 && words.first() in LEADING) words = words.drop(1)
            return words.joinToString(" ")
        }

        /** Nome o sinonimo uguale (dopo [normalize] e senza le parole iniziali), poi contenuto. */
        fun matchFavorite(list: List<NavFavorite>, query: String): NavFavorite? {
            val q = strip(query)
            if (q.isEmpty()) return null
            fun names(f: NavFavorite) = (listOf(f.name) + f.aliases).map(::strip)
            list.firstOrNull { f -> names(f).any { it == q } }?.let { return it }
            return list.firstOrNull { f -> names(f).any { n -> n.isNotEmpty() && Regex("\\b${Regex.escape(n)}\\b").containsMatchIn(q) } }
        }
    }
}
