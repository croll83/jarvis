package com.jarvis.voice.mobile.glasses.nav

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.Normalizer
import java.util.concurrent.TimeUnit

/**
 * Un risultato della ricerca Places (New). [address] = `shortFormattedAddress`, vuoto se manca.
 * toString senza nome, indirizzo né coordinate.
 */
data class NavPlace(val placeId: String, val name: String, val point: GeoPoint?, val address: String = "") {
    override fun toString(): String = "NavPlace(point=${point != null}, address=${address.isNotEmpty()})"

    fun destination(): NavDestination = NavDestination.Place(placeId, name)
}

/**
 * Opzioni della ricerca (DESIGN-nav-voce.md 3.4.10): [nearby] = ricerca per categoria intorno a
 * Marco (`rankPreference: DISTANCE`, bias di 5 km), [openNow] = solo posti aperti adesso (filtro
 * della richiesta, non un campo: nessun costo in più), [pageSize] = risultati chiesti (5 a voce, 10
 * sul telefono, stesso costo).
 */
data class NavSearchOptions(
    val nearby: Boolean = false,
    val openNow: Boolean = false,
    val pageSize: Int = NavDestinations.MAX_RESULTS,
)

/** Esito di una ricerca. */
sealed interface NavSearchResult {
    data class Found(val places: List<NavPlace>) : NavSearchResult
    /**
     * [message] in italiano, da mostrare o dire così. [quota] = quale quota è finita (429);
     * [reached] = false se la richiesta non è arrivata a Google (chiave assente, rete giù): non conta.
     */
    data class Failed(
        val message: String,
        val httpCode: Int = 0,
        val quota: NavQuotaKind? = null,
        val reached: Boolean = true,
    ) : NavSearchResult
}

/**
 * Destinazioni (DESIGN-navigazione.md, 1.7, "Ricerca").
 *
 * 1. Preferiti locali ([NavFavoritesStore], file `jarvis_nav` escluso dal backup), mai nel repo e
 *    mai nei log. "casa" è un preferito come gli altri, salvato da Marco.
 * 2. Places API (New) Text Search via REST con OkHttp: `X-Goog-FieldMask` limitato a id,
 *    posizione, nome e indirizzo breve (tutti Text Search Pro), `locationBias` di 30 km intorno
 *    all'ultimo fix (5 km per le ricerche "vicino"), chiave ristretta ad Android quindi con
 *    `X-Android-Package` e `X-Android-Cert` ([NavKeys.androidHeaders]).
 *
 * Nel log solo il numero di risultati, il codice HTTP, le opzioni e il tempo, mai il testo cercato
 * (può essere un indirizzo), i nomi né le coordinate.
 */
class NavDestinations(
    private val favorites: () -> List<NavFavorite>,
    private val quota: NavQuota,
    private val apiKey: () -> String,
    private val headers: () -> Map<String, String>,
    private val client: OkHttpClient = defaultClient,
    private val baseUrl: String = PLACES_URL,
) {

    constructor(context: Context) : this(
        favorites = { Nav.favorites(context).items },
        quota = Nav.quota(context),
        apiKey = { NavKeys.mapsApiKey(context.applicationContext) },
        headers = { NavKeys.androidHeaders(context.applicationContext) },
    )

    // ── preferiti ─────────────────────────────────────────────────────────

    /** I preferiti che corrispondono a [query] ("casa", "a casa", "verso l'ufficio"). Nessuna richiesta a Google. */
    fun matchFavorites(query: String): List<NavFavorite> = matchFavorites(favorites(), query)

    // ── Places (New) ──────────────────────────────────────────────────────

    /**
     * Text Search. [near] = ultimo fix per il `locationBias` (30 km), null = nessun bias. [auto] =
     * partita da sola mentre Marco scrive. Thread IO, sospende.
     */
    suspend fun search(
        query: String, near: GeoPoint?, opts: NavSearchOptions = NavSearchOptions(), auto: Boolean = false,
    ): NavSearchResult = counted(client, query, near, opts, auto)

    /**
     * Text Search della navigazione a voce: al più [timeoutMs] in tutto (5 s), con un client
     * con quel timeout. Bloccante: mai dal thread principale.
     */
    fun searchBlocking(query: String, near: GeoPoint, opts: NavSearchOptions, timeoutMs: Long = VOICE_TIMEOUT_MS): NavSearchResult {
        val c = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        return runBlocking { counted(c, query, near, opts, auto = false) }
    }

    /** Una ricerca, contata in [quota] se è arrivata a Google. */
    private suspend fun counted(c: OkHttpClient, query: String, near: GeoPoint?, opts: NavSearchOptions, auto: Boolean): NavSearchResult {
        val r = search(c, baseUrl, apiKey(), headers(), query, near, opts)
        if (r !is NavSearchResult.Failed || r.reached) withContext(Dispatchers.IO) { quota.onSearch(auto) }
        if (r is NavSearchResult.Failed && r.quota == NavQuotaKind.DAY) withContext(Dispatchers.IO) { quota.onSearchDayLimit() }
        return r
    }

    companion object {
        private const val TAG = "JarvisNavDest"
        const val PLACES_URL = "https://places.googleapis.com/v1/places:searchText"
        const val FIELD_MASK = "places.id,places.location,places.displayName,places.shortFormattedAddress"
        const val BIAS_RADIUS_M = 30_000.0
        /** Bias delle ricerche per categoria intorno a Marco (`nearby`). */
        const val NEARBY_RADIUS_M = 5_000.0
        /** Risultati chiesti (`pageSize`, al posto di `maxResultCount`, deprecato). */
        const val MAX_RESULTS = 5
        /** Risultati mostrati sulla lente (DESIGN-nav-voce.md 3.6). */
        const val MAX_SHOWN = 4
        /** Tempo massimo della ricerca della navigazione a voce. */
        const val VOICE_TIMEOUT_MS = 5_000L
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
            opts: NavSearchOptions = NavSearchOptions(),
        ): NavSearchResult = withContext(Dispatchers.IO) {
            if (key.isEmpty()) return@withContext NavSearchResult.Failed(NavKeys.MISSING_KEY_MESSAGE, reached = false)
            val t0 = System.nanoTime()
            fun ms() = (System.nanoTime() - t0) / 1_000_000
            val body = searchBody(query, near, opts).toString().toRequestBody(JSON)
            val req = Request.Builder().url(url).post(body)
                .header("X-Goog-Api-Key", key)
                .header("X-Goog-FieldMask", FIELD_MASK)
                .apply { headers.forEach { (k, v) -> if (v.isNotEmpty()) header(k, v) } }
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val quota = if (resp.code == 429) NavQuota.kindOf(text) else null
                        NavLog.i(TAG, "ricerca Places: HTTP ${resp.code}${quota?.let { " quota=$it" } ?: ""} nearby=${opts.nearby} open_now=${opts.openNow} ms=${ms()}")
                        return@withContext NavSearchResult.Failed(httpMessage(resp.code), resp.code, quota)
                    }
                    val places = parsePlaces(text)
                    NavLog.i(TAG, "ricerca Places: ${places.size} risultati HTTP ${resp.code} nearby=${opts.nearby} open_now=${opts.openNow} ms=${ms()}")
                    NavSearchResult.Found(places)
                }
            } catch (e: Exception) {
                Log.w(TAG, "ricerca Places fallita: ${e.javaClass.simpleName} ms=${ms()}")
                NavSearchResult.Failed("Ricerca non riuscita: rete non disponibile", reached = !neverSent(e))
            }
        }

        /** Errore prima che la richiesta parta: telefono senza rete o Google irraggiungibile. */
        internal fun neverSent(e: Exception): Boolean =
            e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.NoRouteToHostException

        /**
         * Corpo della richiesta Text Search (italiano, Italia, `pageSize` di [opts]). Bias di 30 km, di 5 km
         * con [NavSearchOptions.nearby] (più `rankPreference: DISTANCE`, che Google consiglia solo
         * per le query di categoria); `openNow` solo se chiesto.
         */
        fun searchBody(query: String, near: GeoPoint?, opts: NavSearchOptions = NavSearchOptions()): JSONObject = JSONObject().apply {
            put("textQuery", query.trim())
            put("languageCode", "it")
            put("regionCode", "IT")
            put("pageSize", opts.pageSize)
            if (near != null) {
                put("locationBias", JSONObject().put("circle", JSONObject()
                    .put("center", JSONObject().put("latitude", near.lat).put("longitude", near.lng))
                    .put("radius", if (opts.nearby) NEARBY_RADIUS_M else BIAS_RADIUS_M)))
            }
            if (opts.nearby) put("rankPreference", "DISTANCE")
            if (opts.openNow) put("openNow", true)
        }

        /** Risposta di Text Search: `places[].id`, `displayName.text`, `location`, `shortFormattedAddress`. */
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
                out.add(NavPlace(id, name, point, p.optString("shortFormattedAddress").trim()))
            }
            return out
        }

        fun httpMessage(code: Int): String = when (code) {
            403 -> "Ricerca rifiutata da Google (chiave o certificato dell'app non abilitati)"
            429 -> "Quota della ricerca Google esaurita"
            in 500..599 -> "Ricerca Google non disponibile, riprova"
            else -> "Ricerca non riuscita (HTTP $code)"
        }

        // ── testo e confronto ─────────────────────────────────────────────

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
        private val LEADING = setOf(
            "portami", "naviga", "navigazione", "andiamo", "vai", "torna", "torniamo", "tornare", "verso", "fino",
            "a", "al", "allo", "alla", "ai", "agli", "alle", "all", "in", "da", "dal", "dallo", "dalla", "dai",
            "il", "lo", "la", "l", "i", "gli", "le",
        )

        /** Articoli e preposizioni dentro un nome: "casa degli Albani" è "Casa Albani". */
        private val LINKS = setOf(
            "il", "lo", "la", "l", "i", "gli", "le", "a", "al", "allo", "alla", "ai", "agli", "alle", "all",
            "di", "del", "dello", "della", "dei", "degli", "delle", "dell", "d", "da", "dal", "dallo", "dalla",
        )

        private val POSSESSIVES = setOf("mio", "mia", "nostro", "nostra")

        private val HOME_WORDS = setOf("casa")
        private val WORK_WORDS = setOf("lavoro", "ufficio", "posto lavoro")

        private fun strip(q: String): String {
            var words = normalize(q).split(' ').filter { it.isNotEmpty() }
            while (words.size > 1 && words.first() in LEADING) words = words.drop(1)
            return words.joinToString(" ")
        }

        /** Nome senza articoli né preposizioni. L'ultima parola resta sempre: "Casa A" non è "casa". */
        private fun key(s: String): String {
            val words = strip(s).split(' ')
            return words.filterIndexed { i, w -> i == words.lastIndex || w !in LINKS }.joinToString(" ")
        }

        private fun withoutPossessives(key: String): String {
            val words = key.split(' ').filter { it !in POSSESSIVES }
            return words.joinToString(" ").ifEmpty { key }
        }

        /**
         * I preferiti di [list] che sono il posto detto in [query]. Il nome deve essere quello intero,
         * senza badare a maiuscole, accenti e articoli: "casa della pizza" non è "Casa", perché di un
         * preferito ci si fida senza chiedere a Google. Vince il primo gruppo che trova qualcosa: nome
         * uguale, nome senza articoli, sinonimo, lo stesso senza "mio" e "nostro", poi il tipo ("casa" e
         * "casa mia" = Casa, "lavoro" e "ufficio" = Lavoro). Più preferiti nello stesso gruppo restano
         * tutti, nell'ordine dell'elenco. Il mezzo ("in bici") non arriva qui: lo tolgono già l'hub e la
         * skill, che lo mandano a parte (DESIGN-nav-voce.md 3.5.2).
         */
        fun matchFavorites(list: List<NavFavorite>, query: String): List<NavFavorite> {
            val q = normalize(query)
            if (q.isEmpty()) return emptyList()
            val k = key(q)
            val own = withoutPossessives(k)
            val type = when (own) {
                in HOME_WORDS -> NavFavoriteType.HOME
                in WORK_WORDS -> NavFavoriteType.WORK
                else -> null
            }
            fun names(f: NavFavorite) = (listOf(f.name) + f.aliases).map(::key)
            val groups = sequenceOf<(NavFavorite) -> Boolean>(
                { normalize(it.name) == q },
                { key(it.name) == k },
                { k in names(it) },
                { f -> names(f).any { withoutPossessives(it) == own } },
                { type != null && it.type == type },
            )
            return groups.map { list.filter(it) }.firstOrNull { it.isNotEmpty() }.orEmpty()
        }
    }
}
