package com.jarvis.voice.mobile.glasses.nav

import java.net.URLEncoder
import java.util.Locale

/**
 * Posto aperto nella scheda: da un risultato, un recente, un preferito o coordinate incollate.
 * toString senza dati personali.
 */
data class NavTarget(
    val name: String,
    val address: String = "",
    val point: GeoPoint? = null,
    val placeId: String? = null,
    val favoriteId: String? = null,
) {
    override fun toString(): String = "NavTarget(point=${point != null}, place=${placeId != null}, favorite=${favoriteId != null})"

    /** null = né id né coordinate: non ci si può andare. */
    fun destination(): NavDestination? = when {
        !placeId.isNullOrBlank() -> NavDestination.Place(placeId, name)
        point != null -> NavDestination.Coordinates(point, name)
        else -> null
    }

    /** Lo stesso posto, anche se aperto da un'altra parte o col nome di un preferito. */
    fun samePlace(o: NavTarget?): Boolean = when {
        o == null -> false
        placeId != null || o.placeId != null -> placeId == o.placeId
        else -> point != null && point == o.point
    }

    companion object {
        /** Nome di un punto scritto a coordinate. */
        const val POINT_NAME = "Punto indicato"

        fun of(p: NavPlace) = NavTarget(p.name, p.address, p.point, p.placeId)
        fun of(f: NavFavorite) = NavTarget(f.name, f.address, f.point, f.placeId, f.id)
        fun of(r: NavRecent) = NavTarget(r.name, r.address, r.point, r.placeId)
        fun of(p: GeoPoint) = NavTarget(POINT_NAME, point = p)
    }
}

/** Testo per il foglio di condivisione: nome e link a Google Maps. Le coordinate ci vanno solo qui. */
object NavShare {
    private const val BASE = "https://www.google.com/maps/search/?api=1&query="

    fun link(t: NavTarget): String? = when {
        !t.placeId.isNullOrBlank() ->
            BASE + enc(listOf(t.name, t.address).filter { it.isNotBlank() }.joinToString(", ")) + "&query_place_id=" + enc(t.placeId)
        t.point != null -> BASE + enc(String.format(Locale.ROOT, "%.6f,%.6f", t.point.lat, t.point.lng))
        else -> null
    }

    fun text(t: NavTarget): String? = link(t)?.let { "${t.name}\n$it" }

    /** Come nei link di Google: spazi `%20`, non `+` (alcune app non lo riconvertono). */
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

/**
 * Due destinazioni sono lo stesso posto: stesso place id, oppure, se una delle due è a coordinate,
 * punti ([pa], [pb], null = ignoti) entro [SAME_PLACE_M] metri.
 */
internal fun sameDestination(a: NavDestination, pa: GeoPoint?, b: NavDestination, pb: GeoPoint?): Boolean {
    if (a is NavDestination.Place && b is NavDestination.Place) return a.placeId == b.placeId
    return pa != null && pb != null && NavModeRule.distanceM(pa, pb) <= SAME_PLACE_M
}

/** Punto della destinazione, null per un posto di Google (si conosce solo l'id). */
internal fun NavDestination.pointOrNull(): GeoPoint? = (this as? NavDestination.Coordinates)?.point

/** Un preferito e un risultato di Google entro tanto sono lo stesso posto. */
private const val SAME_PLACE_M = 30

/** Cosa manca prima di Avvia, in ordine. Pura: i dialoghi li fa la schermata. */
object NavStart {
    enum class Need { KEY, TERMS, PRECISE_LOCATION, LOCATION_ON, CHANGE_DESTINATION }

    data class Facts(
        val hasKey: Boolean,
        val termsAccepted: Boolean,
        val preciseLocation: Boolean,
        val locationOn: Boolean,
        /** Guida o calcolo del percorso in corso. */
        val navigating: Boolean,
    )

    /** La prima cosa che manca, null = si parte. [changeConfirmed] = "Cambiare destinazione?" già accettato. */
    fun next(f: Facts, changeConfirmed: Boolean = false): Need? = when {
        !f.hasKey -> Need.KEY
        !f.termsAccepted -> Need.TERMS
        !f.preciseLocation -> Need.PRECISE_LOCATION
        !f.locationOn -> Need.LOCATION_ON
        f.navigating && !changeConfirmed -> Need.CHANGE_DESTINATION
        else -> null
    }

    /**
     * Avvia per il posto e il mezzo già in calcolo ([running]), partito dal telefono o a voce: come a
     * voce non si rifà il percorso e non si chiede "Cambiare destinazione?".
     */
    fun alreadyComputing(target: NavTarget, mode: NavTravelMode, running: NavComputing?): Boolean {
        val d = target.destination() ?: return false
        return running != null && running.mode == mode &&
            sameDestination(running.destination, running.destination.pointOrNull(), d, target.point)
    }

    /** Mezzo di una partenza dal telefono: il preferito di Marco, altrimenti la regola dei 500 m. */
    fun mode(preferred: NavTravelMode?, distanceM: Int?): NavTravelMode = NavModeRule.choose(preferred, distanceM).mode

    /** Senza occhiali e con la voce del telefono spenta per questo mezzo non si sente niente. */
    fun silent(glassesConnected: Boolean, phoneVoice: Boolean?, mode: NavTravelMode): Boolean =
        !NavVoicePolicy.settingsFor(
            NavVoiceContext(
                travelMode = mode, phoneCall = false, glassesAvailable = glassesConnected, bluetoothAudio = true,
                voiceDuringCalls = false, phoneVoiceWithoutGlasses = phoneVoice,
            ),
        ).voice
}

/** Testi della navigazione sul telefono. Puri. */
object NavText {
    /** "12 min", "1 h", "1 h 5 min"; mai meno di un minuto. */
    fun duration(seconds: Int): String {
        val min = ((seconds.coerceAtLeast(0) + 30) / 60).coerceAtLeast(1)
        val h = min / 60
        val m = min % 60
        return when {
            h == 0 -> "$m min"
            m == 0 -> "$h h"
            else -> "$h h $m min"
        }
    }

    /** Riga della guida: "12 min · 3,4 km · arrivo 14:32" ([arrival] già scritta, vuota se ignota). */
    fun remaining(timeS: Int?, distanceM: Int?, arrival: String): String = listOfNotNull(
        timeS?.let(::duration),
        distanceM?.let(NavModeRule::formatDistance),
        arrival.takeIf { it.isNotEmpty() }?.let { "arrivo $it" },
    ).joinToString(" · ")

    fun mode(m: NavTravelMode): String = when (m) {
        NavTravelMode.DRIVING -> "Auto"
        NavTravelMode.WALKING -> "A piedi"
        NavTravelMode.CYCLING -> "Bici"
    }

    /** "Nessun preferito", "1 preferito", "4 preferiti". */
    fun favorites(n: Int): String = when (n) {
        0 -> "Nessun preferito"
        1 -> "1 preferito"
        else -> "$n preferiti"
    }
}
