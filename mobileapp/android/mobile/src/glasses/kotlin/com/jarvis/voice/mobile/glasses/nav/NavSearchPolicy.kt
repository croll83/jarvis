package com.jarvis.voice.mobile.glasses.nav

import kotlin.math.floor

/** Quando cercare mentre Marco scrive, senza sprecare le 100 ricerche al giorno (2.1). Pura. */
object NavSearchPolicy {
    const val MIN_AUTO_CHARS = 4
    const val MIN_MANUAL_CHARS = 2
    const val PAUSE_MS = 800L
    /** Risultati chiesti dal telefono (stesso costo di 5). */
    const val PHONE_PAGE_SIZE = 10

    enum class Auto {
        /** Niente da fare. */
        NO,
        /** Cerca dopo [PAUSE_MS] senza altre modifiche. */
        AFTER_PAUSE,
        /** Servirebbe, ma le ricerche automatiche di oggi sono finite: col tasto Cerca. */
        CAPPED,
    }

    /** Testo come conta per le regole e per la cache; gli alfabeti non latini restano come sono. */
    fun key(text: String): String = NavDestinations.normalize(text).ifEmpty {
        text.lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** [new] è [old] con un pezzo tolto: si sta cancellando. */
    fun deleting(old: String, new: String): Boolean {
        if (new.length >= old.length) return false
        val head = old.commonPrefixWith(new).length
        return old.endsWith(new.substring(head))
    }

    /** [lastSearched] = [key] dell'ultima ricerca partita, "" se nessuna. */
    fun auto(old: String, new: String, lastSearched: String, autoAllowed: Boolean): Auto {
        val k = key(new)
        return when {
            k.length < MIN_AUTO_CHARS || k == lastSearched || deleting(old, new) -> Auto.NO
            autoAllowed -> Auto.AFTER_PAUSE
            else -> Auto.CAPPED
        }
    }

    fun manual(text: String): Boolean = key(text).length >= MIN_MANUAL_CHARS
}

/** Ultime ricerche in memoria: stesso testo nella stessa zona = niente richiesta. Thread-safe. */
class NavSearchCache(private val now: () -> Long) {
    private class Entry(val places: List<NavPlace>, val at: Long)

    private val map = LinkedHashMap<String, Entry>(16, 0.75f, true)

    @Synchronized
    fun get(text: String, near: GeoPoint?): List<NavPlace>? {
        val k = cacheKey(text, near)
        val e = map[k] ?: return null
        if (now() - e.at < TTL_MS) return e.places
        map.remove(k)
        return null
    }

    @Synchronized
    fun put(text: String, near: GeoPoint?, places: List<NavPlace>) {
        map[cacheKey(text, near)] = Entry(places, now())
        while (map.size > MAX) map.remove(map.keys.first())
    }

    private fun cacheKey(text: String, near: GeoPoint?): String =
        NavSearchPolicy.key(text) + "|" + (near?.let { "${cell(it.lat)},${cell(it.lng)}" } ?: "-")

    private fun cell(deg: Double): Long = floor(deg / ZONE_DEG).toLong()

    companion object {
        const val MAX = 20
        const val TTL_MS = 10 * 60_000L
        /** Lato della zona: circa 2 km in latitudine. */
        const val ZONE_DEG = 0.02
    }
}
