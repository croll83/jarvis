package com.jarvis.voice.mobile.glasses.nav

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Quale quota di Google è finita (429). */
enum class NavQuotaKind { DAY, MINUTE }

/**
 * Richieste a Google fatte oggi (DESIGN-ux-app.md 2.1), in `jarvis_nav`: ricerche (telefono e voce),
 * ricerche partite da sole, percorsi. Il giorno è quello di Google: le quote si azzerano a
 * mezzanotte del Pacifico. I tetti sono dell'app, più bassi di quelli impostati nella console, che
 * restano il limite vero. Solo numeri e date, istanza unica da [Nav.quota].
 */
class NavQuota(private val storage: NavStorage, private val now: () -> Long = System::currentTimeMillis) {

    data class Counts(val search: Int, val auto: Int, val route: Int, val blocked: Boolean)

    /** Contatori di oggi (Sviluppo). */
    @Synchronized
    fun counts(): Counts {
        roll()
        return Counts(int(KEY_SEARCH), int(KEY_AUTO), int(KEY_ROUTE), searchBlocked())
    }

    /** Si può ancora cercare da soli, senza che Marco prema Cerca. */
    @Synchronized
    fun autoAllowed(): Boolean {
        roll()
        return int(KEY_AUTO) < MAX_AUTO && !searchBlocked()
    }

    /** [autoAllowed] più l'ora in cui torna la quota, se è quella a mancare. */
    @Synchronized
    fun searchGate(): NavSearchGate {
        val auto = autoAllowed()
        return NavSearchGate(auto, if (searchBlocked()) storage.get(KEY_BLOCKED_UNTIL)?.toLongOrNull() else null)
    }

    @Synchronized
    fun routeAllowed(): Boolean {
        roll()
        return int(KEY_ROUTE) < MAX_ROUTE
    }

    /** Una ricerca arrivata a Google; [auto] = partita da sola dopo la pausa. */
    @Synchronized
    fun onSearch(auto: Boolean) {
        roll()
        storage.put(buildMap {
            put(KEY_SEARCH, (int(KEY_SEARCH) + 1).toString())
            if (auto) put(KEY_AUTO, (int(KEY_AUTO) + 1).toString())
        })
    }

    @Synchronized
    fun onRoute() {
        roll()
        storage.put(KEY_ROUTE, (int(KEY_ROUTE) + 1).toString())
    }

    /** Google ha detto "ricerche del giorno finite": quelle automatiche si fermano fino a [resetAtMs]. */
    @Synchronized
    fun onSearchDayLimit() {
        roll()
        storage.put(KEY_BLOCKED_UNTIL, resetAtMs().toString())
    }

    /** Quota del giorno dei percorsi finita (è un'altra quota): basta percorsi per oggi. */
    @Synchronized
    fun onRouteDayLimit() {
        roll()
        storage.put(KEY_ROUTE, MAX_ROUTE.toString())
    }

    /** Prossima mezzanotte del Pacifico, epoch ms. */
    fun resetAtMs(): Long = day(now()).plusDays(1).atStartOfDay(PACIFIC).toInstant().toEpochMilli()

    private fun searchBlocked(): Boolean = now() < (storage.get(KEY_BLOCKED_UNTIL)?.toLongOrNull() ?: 0L)

    private fun roll() {
        val today = day(now()).toString()
        if (storage.get(KEY_DAY) == today) return
        storage.put(mapOf(KEY_DAY to today, KEY_SEARCH to null, KEY_AUTO to null, KEY_ROUTE to null, KEY_BLOCKED_UNTIL to null))
    }

    private fun int(key: String): Int = storage.get(key)?.toIntOrNull() ?: 0

    companion object {
        /** Ricerche automatiche al giorno: le altre restano al tasto Cerca e alla voce. */
        const val MAX_AUTO = 60
        /** Percorsi al giorno: al più 930 al mese, sotto le 1.000 richieste gratuite. */
        const val MAX_ROUTE = 30
        val PACIFIC: ZoneId = ZoneId.of("America/Los_Angeles")

        const val KEY_DAY = "quota_day"
        const val KEY_SEARCH = "quota_search"
        const val KEY_AUTO = "quota_auto"
        const val KEY_ROUTE = "quota_route"
        const val KEY_BLOCKED_UNTIL = "quota_blocked_until"

        fun day(epochMs: Long): LocalDate = Instant.ofEpochMilli(epochMs).atZone(PACIFIC).toLocalDate()

        /** Quota finita secondo il corpo di un 429: del giorno se lo dice, altrimenti al minuto. */
        fun kindOf(body: String): NavQuotaKind =
            if (DAY_MARKS.any { body.contains(it, ignoreCase = true) }) NavQuotaKind.DAY else NavQuotaKind.MINUTE

        private val DAY_MARKS = listOf("1/d/", "per day", "PerDay")
    }
}
