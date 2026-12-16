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
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Distanza e tempo di un viaggio. [exact] = percorso vero di Google, altrimenti la stima. [loose] = il
 * percorso finisce a un luogo noto lontano dalla destinazione ([NavTripClient.LOOSE_M]): vale "circa".
 */
data class NavTrip(val distanceM: Int, val durationS: Int, val exact: Boolean, val loose: Boolean = false) {
    /** Numeri da mostrare come "circa". */
    val about: Boolean get() = !exact || loose
}

/**
 * Km e minuti su strada senza consumare una destinazione del Navigation SDK (DESIGN-ux-app.md 2):
 * Places Nearby Search con `routingSummaries`, che dà il percorso fino al luogo noto più vicino al
 * punto d'arrivo. Funziona con la chiave di oggi, ma è la fascia di Places più cara: si chiede solo
 * per il posto aperto e il mezzo scelto, con una cache di 10 minuti e al più [NavQuota.MAX_ROUTE]
 * al giorno. Qualunque intoppo dà la stima di [NavModeRule], mai un errore.
 *
 * Nel log solo codice HTTP, mezzo, esito e millisecondi.
 */
class NavTripClient(
    private val quota: NavQuota,
    private val apiKey: () -> String,
    private val headers: () -> Map<String, String>,
    private val now: () -> Long,
    private val client: OkHttpClient = defaultClient,
    private val url: String = NEARBY_URL,
) {
    constructor(context: Context) : this(
        Nav.quota(context),
        apiKey = { NavKeys.mapsApiKey(context.applicationContext) },
        headers = { NavKeys.androidHeaders(context.applicationContext) },
        now = android.os.SystemClock::elapsedRealtime,
    )

    /** [trip] null = Google non ha un percorso: per un po' non si richiede. */
    private class Cached(val trip: NavTrip?, val at: Long)

    private val cache = LinkedHashMap<String, Cached>()

    /** Percorso vero, o la stima. [destKey] distingue l'arrivo (id del posto, o vuoto = le coordinate). */
    suspend fun trip(origin: GeoPoint, dest: GeoPoint, destKey: String, mode: NavTravelMode): NavTrip {
        val straight = NavModeRule.distanceM(origin, dest)
        val estimate = estimate(straight, mode)
        if (straight < MIN_STRAIGHT_M) return estimate
        val k = cacheKey(origin, dest, destKey, mode)
        synchronized(cache) {
            cache[k]?.let { c -> if (now() - c.at < TTL_MS) return c.trip ?: estimate else cache.remove(k) }
        }
        val key = apiKey()
        if (key.isEmpty()) return estimate
        return withContext(Dispatchers.IO) {
            if (!quota.routeAllowed()) {
                NavLog.i(TAG, "percorso: tetto del giorno raggiunto, stima (${NavModeRule.wire(mode)})")
                estimate
            } else {
                fetch(k, key, origin, dest, straight, mode) ?: estimate
            }
        }
    }

    private fun fetch(k: String, key: String, origin: GeoPoint, dest: GeoPoint, straight: Int, mode: NavTravelMode): NavTrip? {
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        val m = NavModeRule.wire(mode)
        val req = Request.Builder().url(url)
            .post(body(origin, dest, straight, mode).toString().toRequestBody(JSON))
            .header("X-Goog-Api-Key", key)
            .header("X-Goog-FieldMask", FIELD_MASK)
            .apply { headers().forEach { (h, v) -> if (v.isNotEmpty()) header(h, v) } }
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                quota.onRoute()
                if (!resp.isSuccessful) {
                    if (resp.code == 429 && NavQuota.kindOf(text) == NavQuotaKind.DAY) quota.onRouteDayLimit()
                    NavLog.i(TAG, "percorso: HTTP ${resp.code} mezzo=$m ms=${ms()}")
                    return null
                }
                val trip = parse(text, dest)
                NavLog.i(TAG, "percorso: HTTP ${resp.code} mezzo=$m trovato=${trip != null} ms=${ms()}")
                synchronized(cache) {
                    cache[k] = Cached(trip, now())
                    while (cache.size > MAX_CACHE) cache.remove(cache.keys.first())
                }
                trip
            }
        } catch (e: Exception) {
            // Partita e senza risposta: per Google conta
            if (!NavDestinations.neverSent(e)) quota.onRoute()
            Log.w(TAG, "percorso non riuscito: ${e.javaClass.simpleName} mezzo=$m ms=${ms()}")
            null
        }
    }

    companion object {
        private const val TAG = "JarvisNavTrip"
        const val NEARBY_URL = "https://places.googleapis.com/v1/places:searchNearby"
        const val FIELD_MASK = "places.location,routingSummaries.legs"
        /** Sotto questa distanza in linea d'aria basta la stima. */
        const val MIN_STRAIGHT_M = 500
        const val TTL_MS = 10 * 60_000L
        private const val MAX_CACHE = 40
        /** Partenza arrotondata a circa 200 m: spostarsi di poco non rifà la richiesta. */
        private const val ORIGIN_CELL_DEG = 0.002
        private val JSON = "application/json; charset=utf-8".toMediaType()

        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
        }

        /** Oltre questi metri fra la destinazione e la fine del percorso, i numeri sono "circa". */
        const val LOOSE_M = 200

        /** Stima dalla linea d'aria: km e minuti con lo stesso fattore di strada, così si confrontano. */
        fun estimate(straightM: Int, mode: NavTravelMode): NavTrip =
            NavTrip(NavModeRule.roadM(straightM, mode), (NavModeRule.etaMin(straightM, mode) ?: 1) * 60, exact = false)

        /** Raggio della ricerca intorno all'arrivo: 5% della linea d'aria, fra 150 e 1.000 m. */
        fun radiusM(straightM: Int): Double = (straightM * 0.05).coerceIn(150.0, 1_000.0)

        fun body(origin: GeoPoint, dest: GeoPoint, straightM: Int, mode: NavTravelMode): JSONObject = JSONObject().apply {
            put("maxResultCount", 1)
            put("rankPreference", "DISTANCE")
            put("locationRestriction", JSONObject().put("circle", JSONObject()
                .put("center", latLng(dest)).put("radius", radiusM(straightM))))
            put("routingParameters", JSONObject().put("origin", latLng(origin)).put("travelMode", travelMode(mode)).apply {
                // Con il traffico: Google lo accetta solo per l'auto
                if (mode == NavTravelMode.DRIVING) put("routingPreference", "TRAFFIC_AWARE")
            })
        }

        /** Metri e secondi della prima tratta verso [dest]; null se manca qualcosa (`{}` compreso). */
        fun parse(json: String, dest: GeoPoint): NavTrip? = runCatching {
            val root = JSONObject(json)
            val legs: JSONArray = root.optJSONArray("routingSummaries")?.optJSONObject(0)?.optJSONArray("legs") ?: return null
            val leg = legs.optJSONObject(0) ?: return null
            val meters = leg.optDouble("distanceMeters", Double.NaN)
            // "2436s", ma anche con i decimali: "2436.102s"
            val seconds = leg.optString("duration").removeSuffix("s").toDoubleOrNull() ?: return null
            if (!meters.isFinite() || meters < 0 || !seconds.isFinite() || seconds < 0) null
            else NavTrip(meters.roundToInt(), seconds.roundToInt(), exact = true, loose = farFrom(root, dest))
        }.getOrNull()

        /** Il luogo a cui arriva il percorso è lontano da [dest] (o Google non dice dov'è). */
        private fun farFrom(root: JSONObject, dest: GeoPoint): Boolean {
            val l = root.optJSONArray("places")?.optJSONObject(0)?.optJSONObject("location") ?: return true
            val lat = l.optDouble("latitude", Double.NaN)
            val lng = l.optDouble("longitude", Double.NaN)
            return !lat.isFinite() || !lng.isFinite() || NavModeRule.distanceM(dest, GeoPoint(lat, lng)) > LOOSE_M
        }

        private fun latLng(p: GeoPoint) = JSONObject().put("latitude", p.lat).put("longitude", p.lng)

        private fun travelMode(m: NavTravelMode) = when (m) {
            NavTravelMode.DRIVING -> "DRIVE"
            NavTravelMode.WALKING -> "WALK"
            NavTravelMode.CYCLING -> "BICYCLE"
        }

        private fun cacheKey(origin: GeoPoint, dest: GeoPoint, destKey: String, mode: NavTravelMode): String {
            fun cell(d: Double) = (d / ORIGIN_CELL_DEG).roundToLong()
            val to = destKey.ifEmpty { "${dest.lat},${dest.lng}" }
            return "$to|${mode.name}|${cell(origin.lat)},${cell(origin.lng)}"
        }
    }
}
