package com.jarvis.voice.mobile.glasses.nav

import kotlin.math.abs
import kotlin.math.min

/**
 * Compensazione del ritardo della lente (DESIGN-navigazione.md, sezione 9): si disegna la posizione
 * e la distanza per l'istante in cui il fotogramma sarà sulla lente, non per quello del fix.
 * Logica pura, test JVM. Niente coordinate nei log: solo metri.
 *
 * Avanzamento lungo il percorso rimanente: `s = v * Δ`, con Δ dall'età del dato all'istante
 * obiettivo, al più [MAX_LEAD_MS] e [MAX_ADVANCE_M]. Nessun avanzamento sotto [MIN_SPEED_MPS], durante
 * un ricalcolo, con un fix non agganciato alla strada o meno preciso di [MAX_ACCURACY_M]. La
 * posizione si sposta sulla polilinea e la direzione segue il tratto; distanza alla manovra,
 * rimanente e tempi calano dello stesso avanzamento (mai sotto zero). Mai oltre la manovra
 * corrente: la posizione si ferma al punto della svolta e la distanza a 0 ("Ora") finché il motore
 * non passa al passo dopo (review della 0.7.1: con la direzione in alto la mappa girava sulla via
 * nuova prima che chi guida avesse girato, e chi frena prima della svolta peggiora la stima).
 */
object NavPredict {

    const val MAX_LEAD_MS = 4_000L
    const val MAX_ADVANCE_M = 150.0
    const val MIN_SPEED_MPS = 1f
    const val MAX_ACCURACY_M = 25f

    /** Stato e posizione stimati, e di quanti metri sono avanzati (0 = niente stima). */
    data class Result(val state: NavState.Guiding, val fix: NavFix?, val advancedM: Double)

    /** Stato e fix per l'istante [targetMs] (`elapsedRealtime`). */
    fun predict(g: NavState.Guiding, fix: NavFix?, targetMs: Long): Result {
        val none = Result(g, fix, 0.0)
        if (fix == null || g.rerouting || !fix.snapped) return none
        val v = fix.speedMps ?: return none
        if (v < MIN_SPEED_MPS) return none
        if ((fix.accuracyM ?: 0f) > MAX_ACCURACY_M) return none
        val remaining = g.route?.remaining.orEmpty()
        if (remaining.size < 2) return none

        // Mai oltre la manovra: quanto mancava alla svolta all'istante del fix (stimato dal NavInfo)
        val toTurnAtFix = g.distanceToStepM?.let { d ->
            (d - v * (fix.atMs - g.updatedAtMs).coerceAtLeast(0) / 1000.0).coerceAtLeast(0.0)
        }
        // Posizione: dall'età del fix
        val sFix = advance(v, targetMs - fix.atMs).let { s -> toTurnAtFix?.let { min(s, it) } ?: s }
        val (i, off) = TileMath.locate(remaining, fix.point)
        val moved = TileMath.pointAlong(remaining, i, off + sFix)
        val newFix = if (moved != null) {
            fix.copy(point = moved.first, bearingDeg = moved.second.toFloat())
        } else {
            // Oltre la fine del percorso: l'ultimo punto
            val n = remaining.size
            fix.copy(point = remaining[n - 1], bearingDeg = TileMath.bearingDeg(remaining[n - 2], remaining[n - 1]).toFloat())
        }

        // Distanze: dall'età del NavInfo
        val dtNav = (targetMs - g.updatedAtMs).coerceIn(0, MAX_LEAD_MS)
        val sNav = advance(v, dtNav).let { s -> g.distanceToStepM?.let { min(s, it.toDouble().coerceAtLeast(0.0)) } ?: s }
        val dtS = (dtNav / 1000.0).toInt()
        val toStep = g.distanceToStepM?.let { (it - sNav.toInt()).coerceAtLeast(0) }
        val timeToStep = g.timeToStepS?.let { (it - dtS).coerceAtLeast(0) }
        val predicted = g.copy(
            distanceToStepM = toStep,
            timeToStepS = timeToStep,
            remainingDistanceM = g.remainingDistanceM?.let { (it - sNav.toInt()).coerceAtLeast(0) },
            remainingTimeS = g.remainingTimeS?.let { (it - dtS).coerceAtLeast(0) },
        )
        return Result(predicted, newFix, sNav)
    }

    private fun advance(speedMps: Float, dtMs: Long): Double =
        min(speedMps * dt(dtMs) / 1000.0, MAX_ADVANCE_M)

    private fun dt(ms: Long): Double = ms.coerceIn(0, MAX_LEAD_MS).toDouble()
}

/**
 * Verifica della stima: il rimanente previsto per un istante contro quello vero del NavInfo arrivato
 * a quell'istante (al più [toleranceMs] di scarto). Errori in metri per la riga `stato`
 * (`pred_err=p50/p95`). Logica pura, un thread solo.
 */
class NavPredictionCheck(private val toleranceMs: Long = 700, private val capacity: Int = 20) {

    private val pending = ArrayDeque<Pair<Long, Int>>()
    private var lastActualAt = Long.MIN_VALUE

    /** Previsto [remainingM] all'istante [targetMs]. */
    fun onPredicted(targetMs: Long, remainingM: Int) {
        pending.addLast(targetMs to remainingM)
        while (pending.size > capacity) pending.removeFirst()
    }

    /**
     * NavInfo vero arrivato a [atMs] con [remainingM]: errore della previsione più vicina entro la
     * tolleranza, in metri; null se nessuna o se questo NavInfo era già stato visto.
     */
    fun onActual(atMs: Long, remainingM: Int): Int? {
        if (atMs <= lastActualAt) return null
        lastActualAt = atMs
        val best = pending.minByOrNull { abs(it.first - atMs) } ?: return null
        // Le previsioni per istanti già passati non servono più
        pending.removeAll { it.first <= atMs + toleranceMs && it !== best && it.first < best.first }
        if (abs(best.first - atMs) > toleranceMs) return null
        pending.remove(best)
        return abs(best.second - remainingM)
    }

    fun reset() {
        pending.clear()
        lastActualAt = Long.MIN_VALUE
    }
}
