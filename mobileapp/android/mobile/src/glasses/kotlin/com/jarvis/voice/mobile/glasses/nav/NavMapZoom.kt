package com.jarvis.voice.mobile.glasses.nav

import kotlin.math.abs

/**
 * Zoom della mappa per velocità e distanza dalla manovra (DESIGN-navigazione.md, 1.3), logica pura
 * con test JVM (NavZoomTest). Zoom "di vista" alla Google Maps (tile da 256 px):
 * - 17 a piedi, sotto 15 km/h, ed entro 150 m dalla manovra in città;
 * - 16 fra 15 e 50 km/h;
 * - 15 fra 50 e 90 km/h, ed entro 500 m dalla manovra su strada veloce;
 * - 14 sopra 90 km/h.
 *
 * Mai salti di livello a ogni secondo: un nuovo obiettivo vale solo se resta lo stesso per
 * [holdMs] (5 s), salvo l'avvicinamento a una manovra, che stringe subito (a 50 km/h 150 m sono
 * 11 s: aspettarne 5 vorrebbe dire arrivare alla svolta ancora larghi). Lo zoom mostrato va verso
 * l'obiettivo di al più [ratePerSecond] livelli al secondo, con i tile del livello intero più
 * vicino scalati (TileMath.tileLevel).
 */
class NavMapZoom(
    private val holdMs: Long = HOLD_MS,
    private val ratePerSecond: Double = RATE_PER_S,
) {

    private var adopted: Int? = null
    private var candidate: Int? = null
    private var candidateSinceMs = 0L
    private var current: Double? = null
    private var lastMs = 0L

    /** Zoom di vista da usare per il fotogramma a [nowMs]. */
    fun update(
        nowMs: Long,
        speedMps: Float?,
        distanceToStepM: Int?,
        travelMode: NavTravelMode,
    ): Double {
        val t = target(speedMps, distanceToStepM, travelMode, adopted)
        val a = adopted
        when {
            a == null -> adopt(t.zoom, nowMs)
            t.zoom == a -> candidate = null
            t.nearManeuver && t.zoom > a -> adopt(t.zoom, nowMs)
            t.zoom != candidate -> {
                candidate = t.zoom
                candidateSinceMs = nowMs
            }
            nowMs - candidateSinceMs >= holdMs -> adopt(t.zoom, nowMs)
        }
        val goal = adopted!!.toDouble()
        val c = current
        current = if (c == null) {
            goal
        } else {
            val dt = ((nowMs - lastMs).coerceIn(0L, MAX_STEP_MS)) / 1000.0
            val step = ratePerSecond * dt
            val diff = goal - c
            if (abs(diff) <= step) goal else c + step * Math.signum(diff)
        }
        lastMs = nowMs
        return current!!
    }

    /** Obiettivo adottato (dopo l'isteresi), null prima del primo fotogramma. */
    fun adoptedZoom(): Int? = adopted

    fun reset() {
        adopted = null
        candidate = null
        current = null
        lastMs = 0L
    }

    private fun adopt(zoom: Int, nowMs: Long) {
        adopted = zoom
        candidate = null
        candidateSinceMs = nowMs
    }

    /** Obiettivo calcolato e se viene dalla vicinanza della manovra. */
    data class Target(val zoom: Int, val nearManeuver: Boolean)

    companion object {
        const val HOLD_MS = 5_000L
        const val RATE_PER_S = 0.5
        private const val MAX_STEP_MS = 2_000L

        const val ZOOM_WALK = 17
        const val ZOOM_CITY = 16
        const val ZOOM_FAST = 15
        const val ZOOM_HIGHWAY = 14

        /** Entro questa distanza dalla manovra, in città, si stringe a 17. */
        const val NEAR_CITY_M = 150
        /** Entro questa distanza dalla manovra, sopra 90 km/h, si stringe a 15. */
        const val NEAR_FAST_M = 500

        /**
         * Obiettivo per velocità e distanza. Senza velocità si tiene [previous] (o 17 a piedi, 16
         * altrimenti): una velocità che manca per un secondo non deve allargare la mappa.
         */
        fun target(
            speedMps: Float?,
            distanceToStepM: Int?,
            travelMode: NavTravelMode,
            previous: Int? = null,
        ): Target {
            if (travelMode == NavTravelMode.WALKING) return Target(ZOOM_WALK, false)
            val kmh = speedMps?.let { it * 3.6f }
                ?: return Target(previous ?: if (travelMode == NavTravelMode.CYCLING) ZOOM_WALK else ZOOM_CITY, false)
            val d = distanceToStepM ?: Int.MAX_VALUE
            return when {
                kmh < 15f -> Target(ZOOM_WALK, false)
                kmh < 50f -> if (d <= NEAR_CITY_M) Target(ZOOM_WALK, true) else Target(ZOOM_CITY, false)
                kmh < 90f -> Target(ZOOM_FAST, false)
                else -> if (d <= NEAR_FAST_M) Target(ZOOM_FAST, true) else Target(ZOOM_HIGHWAY, false)
            }
        }
    }
}
