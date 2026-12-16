package com.jarvis.voice.mobile.glasses.nav

import com.jarvis.voice.glasses.GlassesInput
import com.jarvis.voice.shared.hub.LiveGeo
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Mezzo della navigazione avviata a voce (DESIGN-nav-voce.md, 3.5): regola dei 500 m, stima di
 * minuti nella card, formato delle distanze, etichette e ciclo dei mezzi per lo swipe. Pura,
 * testata in JVM. Unico punto dell'app che applica la regola dei 500 m.
 */
object NavModeRule {

    /** Sotto questa distanza in linea d'aria si va a piedi (3.5.1). */
    const val NAV_WALK_MAX_M = 500

    /** Perché quel mezzo: valore di `mode_why` nel blocco `nav` (3.1.2). */
    enum class Why(val wire: String) {
        /** Mezzo detto nella richiesta. */
        SPOKEN("spoken"),
        /** Sotto [NAV_WALK_MAX_M]. */
        NEAR("near"),
        /** [NAV_WALK_MAX_M] o più. */
        FAR("far"),
        /** Distanza ignota: auto. */
        UNKNOWN("unknown"),
        /** Cambiato con lo swipe o con `choose`. */
        CHANGED("changed"),
    }

    data class Choice(val mode: NavTravelMode, val why: Why)

    /** Regola di 3.5.1: il mezzo detto vince, poi la distanza in linea d'aria, poi l'auto. */
    fun choose(spoken: NavTravelMode?, distanceM: Int?): Choice = when {
        spoken != null -> Choice(spoken, Why.SPOKEN)
        distanceM == null -> Choice(NavTravelMode.DRIVING, Why.UNKNOWN)
        distanceM < NAV_WALK_MAX_M -> Choice(NavTravelMode.WALKING, Why.NEAR)
        else -> Choice(NavTravelMode.DRIVING, Why.FAR)
    }

    // ── stima (3.5.3) ──────────────────────────────────────────────────────

    private const val WALK_FACTOR = 1.3
    private const val BIKE_FACTOR = 1.3
    private const val CAR_FACTOR = 1.4
    private const val WALK_KMH = 4.8
    private const val BIKE_KMH = 15.0

    /** Velocità dell'auto per la distanza in linea d'aria: 25 km/h fino a 5 km, 45 fino a 30, 80 oltre. */
    private fun carKmh(distanceM: Int): Double = when {
        distanceM <= 5_000 -> 25.0
        distanceM <= 30_000 -> 45.0
        else -> 80.0
    }

    /**
     * Minuti stimati ("circa") per [distanceM] in linea d'aria: `max(1, ceil(d * fattore / v))`;
     * null senza distanza. Non è un percorso calcolato.
     */
    fun etaMin(distanceM: Int?, mode: NavTravelMode): Int? {
        val d = distanceM ?: return null
        if (d < 0) return null
        val kmh = when (mode) {
            NavTravelMode.WALKING -> WALK_KMH
            NavTravelMode.CYCLING -> BIKE_KMH
            NavTravelMode.DRIVING -> carKmh(d)
        }
        val metersPerMin = kmh * 1_000.0 / 60.0
        // Il piccolo margine evita che 6,0000001 diventi 7 per l'aritmetica in virgola mobile
        return maxOf(1, ceil(d * factor(mode) / metersPerMin - 1e-9).toInt())
    }

    /** Metri di strada stimati per [distanceM] in linea d'aria: lo stesso fattore dei minuti. */
    fun roadM(distanceM: Int, mode: NavTravelMode): Int = (distanceM * factor(mode)).roundToInt()

    private fun factor(mode: NavTravelMode): Double = when (mode) {
        NavTravelMode.WALKING -> WALK_FACTOR
        NavTravelMode.CYCLING -> BIKE_FACTOR
        NavTravelMode.DRIVING -> CAR_FACTOR
    }

    // ── distanze (3.4.3) ───────────────────────────────────────────────────

    /**
     * "350 m" sotto 1.000 m (arrotondati a 10 m), "1,2 km" sotto 10 km (un decimale, virgola),
     * "12 km" oltre. Stesso formato dell'hub.
     */
    fun formatDistance(distanceM: Int): String {
        val d = distanceM.coerceAtLeast(0)
        val tens = ((d / 10.0).roundToLong() * 10).toInt()
        if (tens < 1_000) return "$tens m"
        val tenths = (d / 100.0).roundToLong()
        if (tenths < 100) return String.format(Locale.ROOT, "%d,%d km", tenths / 10, tenths % 10)
        return "${(d / 1_000.0).roundToInt()} km"
    }

    /** Distanza in linea d'aria (haversine di [LiveGeo.distanceM]), in metri interi. */
    fun distanceM(a: GeoPoint, b: GeoPoint): Int =
        LiveGeo.distanceM(LiveGeo(a.lat, a.lng, null, 0), LiveGeo(b.lat, b.lng, null, 0)).roundToInt()

    // ── mezzi ──────────────────────────────────────────────────────────────

    /** Ordine dello swipe sulla conferma: auto, piedi, bici. */
    val CYCLE: List<NavTravelMode> = listOf(NavTravelMode.DRIVING, NavTravelMode.WALKING, NavTravelMode.CYCLING)

    /** Swipe sulla conferma: destra e giù = successivo, sinistra e su = precedente (in giro). */
    fun next(mode: NavTravelMode, direction: GlassesInput.Direction): NavTravelMode {
        val i = CYCLE.indexOf(mode).coerceAtLeast(0)
        val d = when (direction) {
            GlassesInput.Direction.RIGHT, GlassesInput.Direction.DOWN -> 1
            GlassesInput.Direction.LEFT, GlassesInput.Direction.UP -> -1
        }
        return CYCLE[(i + d + CYCLE.size) % CYCLE.size]
    }

    /** Etichetta della card: "In auto", "A piedi", "In bici". */
    fun label(mode: NavTravelMode): String = when (mode) {
        NavTravelMode.DRIVING -> "In auto"
        NavTravelMode.WALKING -> "A piedi"
        NavTravelMode.CYCLING -> "In bici"
    }

    /** Valore sul filo: `driving`, `walking`, `cycling`. */
    fun wire(mode: NavTravelMode): String = mode.name.lowercase(Locale.ROOT)

    /** Dal filo; null = valore sconosciuto. */
    fun fromWire(value: String?): NavTravelMode? = when (value) {
        "driving" -> NavTravelMode.DRIVING
        "walking" -> NavTravelMode.WALKING
        "cycling" -> NavTravelMode.CYCLING
        else -> null
    }
}
