package com.jarvis.voice.mobile.glasses.nav

/**
 * Percorsi veri già chiesti per il posto aperto, ognuno col punto di partenza e l'ora. Dopo
 * [NavTripClient.TTL_MS], o spostandosi di [MOVED_M], non valgono più: km e minuti di un altro posto
 * non si mostrano mai come esatti. Le stime non si tengono, si rifanno da dove si è. Puro, immutabile.
 */
class NavTrips private constructor(private val map: Map<NavTravelMode, Got>) {
    constructor() : this(emptyMap())

    private class Got(val trip: NavTrip, val from: GeoPoint, val at: Long) {
        fun valid(here: GeoPoint?, now: Long): Boolean =
            here != null && now - at < NavTripClient.TTL_MS && NavModeRule.distanceM(from, here) <= MOVED_M
    }

    fun get(mode: NavTravelMode, here: GeoPoint?, now: Long): NavTrip? = map[mode]?.takeIf { it.valid(here, now) }?.trip

    /** Solo un percorso vero: una stima non toglie quello che c'è. */
    fun with(mode: NavTravelMode, trip: NavTrip, from: GeoPoint, now: Long): NavTrips =
        if (trip.exact) NavTrips(map + (mode to Got(trip, from, now))) else this

    /** Senza quelli che da [here] non valgono più. */
    fun valid(here: GeoPoint?, now: Long): NavTrips = NavTrips(map.filterValues { it.valid(here, now) })

    companion object {
        const val MOVED_M = 200
    }
}
