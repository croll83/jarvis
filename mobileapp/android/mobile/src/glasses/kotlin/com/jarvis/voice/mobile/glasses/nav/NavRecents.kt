package com.jarvis.voice.mobile.glasses.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Un posto aperto dalla ricerca. toString senza dati personali. */
data class NavRecent(
    val name: String,
    val address: String,
    val placeId: String?,
    val point: GeoPoint?,
    /** Ora del muro (epoch ms) dell'ultima apertura. */
    val atMs: Long,
) {
    override fun toString(): String = "NavRecent(***)"
}

/**
 * Ultimi [MAX] posti aperti dalla ricerca, il più recente per primo, nel file delle preferenze della
 * navigazione (escluso dal backup). Istanza unica da [Nav.recents]. MAI nei log.
 */
class NavRecents(private val storage: NavStorage, private val now: () -> Long = System::currentTimeMillis) {

    private val _items = MutableStateFlow(parse(storage.get(KEY).orEmpty()))
    val items: StateFlow<List<NavRecent>> = _items.asStateFlow()

    @Synchronized
    fun add(name: String, address: String, placeId: String?, point: GeoPoint?) {
        if (name.isBlank() || (placeId.isNullOrBlank() && point == null)) return
        val r = NavRecent(name, address, placeId?.takeIf { it.isNotBlank() }, point, now())
        save((listOf(r) + _items.value.filterNot { same(it, r) }).take(MAX))
    }

    @Synchronized
    fun clear() = save(emptyList())

    /** Rimette [items] tolti con [clear]; quelli aperti nel frattempo restano in cima. */
    @Synchronized
    fun restore(items: List<NavRecent>) {
        val now = _items.value
        save((now + items.filterNot { r -> now.any { same(it, r) } }).take(MAX))
    }

    private fun save(list: List<NavRecent>) {
        storage.put(KEY, if (list.isEmpty()) null else write(list))
        _items.value = list
    }

    companion object {
        const val KEY = "recents"
        const val MAX = 10

        private fun same(a: NavRecent, b: NavRecent): Boolean =
            if (a.placeId != null || b.placeId != null) a.placeId == b.placeId else a.point == b.point

        fun write(list: List<NavRecent>): String = JSONArray().apply {
            list.forEach { r ->
                put(JSONObject().put("name", r.name).put("address", r.address).put("at", r.atMs).apply {
                    r.placeId?.let { put("place_id", it) }
                    r.point?.let { put("lat", it.lat).put("lng", it.lng) }
                })
            }
        }.toString()

        /** Voci rotte saltate; testo illeggibile = nessun recente (non vale la pena di una copia). */
        fun parse(json: String): List<NavRecent> {
            val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val placeId = o.optString("place_id").takeIf { it.isNotBlank() }
                val lat = o.optDouble("lat", Double.NaN)
                val lng = o.optDouble("lng", Double.NaN)
                val point = if (lat.isFinite() && lng.isFinite()) GeoPoint(lat, lng) else null
                if (placeId == null && point == null) null
                else NavRecent(name, o.optString("address"), placeId, point, o.optLong("at"))
            }.take(MAX)
        }
    }
}
