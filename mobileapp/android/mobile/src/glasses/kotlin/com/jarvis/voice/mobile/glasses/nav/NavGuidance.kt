package com.jarvis.voice.mobile.glasses.nav

import kotlin.math.cos
import kotlin.math.sqrt

/*
 * Logica pura del motore (DESIGN-navigazione.md, 1.2): traduzione degli errori dell'SDK, nuovi
 * tentativi, aggiornamento di NavState a ogni NavInfo, taglio della polilinea. Niente tipi del
 * Navigation SDK qui: i numeri sono le costanti lette con javap dall'AAR 7.9.1, così i test JVM
 * girano senza l'SDK. GoogleNavEngine fa solo la traduzione SDK -> questi tipi.
 */

/**
 * `NavInfo` del flusso turn-by-turn senza tipi dell'SDK. [navState] = costanti di
 * `turnbyturn.model.NavState` (0 UNKNOWN, 1 ENROUTE, 2 REROUTING, 3 STOPPED).
 */
data class NavInfoSnapshot(
    val navState: Int,
    val current: NavStep?,
    /** `getRemainingSteps()`: i passi dopo quello corrente (al più quelli chiesti in anteprima). */
    val remaining: List<NavStep>,
    val distanceToStepM: Int?,
    val timeToStepS: Int?,
    val distanceToFinalM: Int?,
    val timeToFinalS: Int?,
    val routeChanged: Boolean,
)

/** Esito di un errore: cosa mostrare e se ritentare da soli. */
data class NavFailure(val error: NavError, val message: String, val retry: Boolean = false)

object NavGuidance {

    // turnbyturn.model.NavState (javap, 7.9.1)
    const val SDK_UNKNOWN = 0
    const val SDK_ENROUTE = 1
    const val SDK_REROUTING = 2
    const val SDK_STOPPED = 3

    // NavigationApi.ErrorCode (javap, 7.9.1)
    const val ERR_NOT_AUTHORIZED = 1
    const val ERR_TERMS_NOT_ACCEPTED = 2
    const val ERR_NETWORK = 3
    const val ERR_LOCATION_PERMISSION = 4

    /**
     * Arrivo: la card "Sei arrivato" resta tanto, poi pulizia e [NavState.Idle] (DESIGN 1.8). Con
     * la lente da riaprire (P1: mappa chiusa all'arrivo) il conto parte dalla comparsa sulla lente
     * ([arrivalEndAt]).
     */
    const val ARRIVED_HOLD_MS = 8_000L

    /** Al più tanto dall'arrivo, anche se la lente non arriva mai a mostrarlo. */
    const val ARRIVED_MAX_HOLD_MS = 20_000L

    /**
     * Fine dell'arrivo partito ad [arrivedAtMs]: [ARRIVED_HOLD_MS] dopo, o più tardi fino a
     * [extendedUntilMs] (chiesto dalla lente: "Sei arrivato" per 8 s da quando compare), mai oltre
     * [ARRIVED_MAX_HOLD_MS] dall'arrivo.
     */
    fun arrivalEndAt(arrivedAtMs: Long, extendedUntilMs: Long): Long =
        minOf(maxOf(arrivedAtMs + ARRIVED_HOLD_MS, extendedUntilMs), arrivedAtMs + ARRIVED_MAX_HOLD_MS)

    /**
     * Attese dei nuovi tentativi di `getNavigator` su `NETWORK_ERROR` (e sul `TERMS_NOT_ACCEPTED`
     * spurio con i termini già accettati, finché la correzione 7.9.1 "rolling out gradually" non
     * arriva a tutti). Dopo l'ultima: errore [NavError.NETWORK].
     */
    val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)

    /** Attesa prima del tentativo numero [attempt] (0 = il primo nuovo tentativo), null = basta. */
    fun retryDelay(attempt: Int): Long? = RETRY_DELAYS_MS.getOrNull(attempt)

    /** `NavigatorListener.onError(code)`. [termsAccepted] = `NavigationApi.areTermsAccepted`. */
    fun navigatorError(code: Int, termsAccepted: Boolean): NavFailure = when (code) {
        ERR_NOT_AUTHORIZED -> NavFailure(
            NavError.NOT_AUTHORIZED,
            "Chiave Google rifiutata: restrizioni della chiave o certificato dell'app non registrato",
        )
        // Termini già accettati e controllo fallito lo stesso: è la rete (DESIGN 1.2, verifica 14/12)
        ERR_TERMS_NOT_ACCEPTED -> if (termsAccepted) {
            NavFailure(NavError.NETWORK, "Controllo dei termini Google fallito, riprovo", retry = true)
        } else {
            NavFailure(NavError.TERMS_NOT_ACCEPTED, "Termini di Google da accettare nelle impostazioni della navigazione")
        }
        ERR_NETWORK -> NavFailure(NavError.NETWORK, "Rete non disponibile per la navigazione, riprovo", retry = true)
        ERR_LOCATION_PERMISSION -> NavFailure(NavError.LOCATION_PERMISSION, "Permesso di posizione mancante")
        else -> NavFailure(NavError.SDK, "Errore del navigatore ($code)")
    }

    /**
     * `Navigator.RouteStatus` per nome (l'enum dell'SDK). null = percorso pronto (OK) oppure
     * richiesta annullata da una più nuova (ROUTE_CANCELED), che non è un errore da mostrare.
     */
    fun routeStatus(name: String): NavFailure? = when (name) {
        "OK", "ROUTE_CANCELED" -> null
        "NO_ROUTE_FOUND" -> NavFailure(NavError.NO_ROUTE, "Nessun percorso trovato")
        "WAYPOINT_ERROR" -> NavFailure(NavError.NO_ROUTE, "Destinazione non valida")
        "DUPLICATE_WAYPOINTS_ERROR" -> NavFailure(NavError.NO_ROUTE, "Sei già a destinazione")
        "NETWORK_ERROR" -> NavFailure(NavError.NETWORK, "Rete non disponibile per calcolare il percorso")
        "QUOTA_CHECK_FAILED" -> NavFailure(NavError.NOT_AUTHORIZED, "Quota Google della navigazione esaurita o chiave non abilitata")
        "LOCATION_DISABLED" -> NavFailure(NavError.NO_LOCATION, "Posizione spenta sul telefono")
        "LOCATION_UNKNOWN" -> NavFailure(NavError.NO_LOCATION, "Posizione non ancora trovata")
        else -> NavFailure(NavError.SDK, "Percorso non calcolato ($name)")
    }

    /**
     * Calcolo del percorso senza esito (rete appesa senza `NETWORK_ERROR`, callback mai arrivata):
     * dopo tanto la navigazione diventa [NavError.NETWORK] invece di restare "Calcolo il percorso"
     * con il servizio acceso. Comprende i nuovi tentativi di `getNavigator` (2 + 5 + 10 s).
     */
    const val ROUTING_TIMEOUT_MS = 90_000L

    /** Controlli di fila (uno ogni 5 s) con la guida dell'SDK ferma prima di chiudere la navigazione. */
    const val GUIDANCE_OFF_TICKS = 3

    /** La guida dell'SDK è ferma da [offTicks] controlli: la navigazione va chiusa. */
    fun guidanceLost(offTicks: Int): Boolean = offTicks >= GUIDANCE_OFF_TICKS

    /** Navigazione in corso agli occhi della lente, del telecomando e del servizio. */
    fun isActive(state: NavState): Boolean =
        state is NavState.Routing || state is NavState.Guiding || state is NavState.Arrived

    /**
     * Nuovo stato a un NavInfo (circa 1 Hz). Solo da [NavState.Routing] o [NavState.Guiding]:
     * un NavInfo arrivato dopo uno stop o un arrivo non riaccende niente. [nowMs] =
     * elapsedRealtime, [epochMs] = currentTimeMillis (per l'ETA). [startedAtMs] = avvio della
     * guida (startGuidance). STOPPED non cambia lo stato: lo stop lo decide il motore.
     */
    fun onNavInfo(
        prev: NavState,
        info: NavInfoSnapshot,
        nowMs: Long,
        epochMs: Long,
        startedAtMs: Long,
        route: NavRoute?,
    ): NavState {
        val (label, mode, simulated) = when (prev) {
            is NavState.Routing -> Triple(prev.destinationLabel, prev.travelMode, prev.simulated)
            is NavState.Guiding -> Triple(prev.destinationLabel, prev.travelMode, prev.simulated)
            else -> return prev
        }
        if (info.navState == SDK_STOPPED) return prev
        val g = prev as? NavState.Guiding
        val rerouting = info.navState == SDK_REROUTING
        // Ricalcolo concluso: dal REROUTING si torna a ENROUTE, oppure (ricalcolo senza
        // REROUTING visto, per esempio entro lo stesso secondo) la rotta è cambiata
        val rerouted = g != null && !rerouting &&
            (g.rerouting || (info.routeChanged && info.navState == SDK_ENROUTE))
        val enroute = info.navState == SDK_ENROUTE
        val step = if (enroute) info.current else null
        val next = if (enroute) info.remaining.firstOrNull { it.stepNumber == null || it.stepNumber != step?.stepNumber } else null
        return NavState.Guiding(
            destinationLabel = label,
            travelMode = mode,
            simulated = simulated,
            step = step,
            distanceToStepM = if (enroute) info.distanceToStepM else null,
            timeToStepS = if (enroute) info.timeToStepS else null,
            next = next,
            remainingDistanceM = info.distanceToFinalM ?: g?.remainingDistanceM,
            remainingTimeS = info.timeToFinalS ?: g?.remainingTimeS,
            etaEpochMs = (info.timeToFinalS ?: g?.remainingTimeS)?.let { epochMs + it * 1_000L },
            rerouting = rerouting,
            route = route ?: g?.route,
            startedAtMs = g?.startedAtMs ?: startedAtMs,
            reroutedAtMs = if (rerouted) nowMs else g?.reroutedAtMs,
            updatedAtMs = nowMs,
        )
    }

    /** Primo stato di guida a startGuidance, prima del primo NavInfo. */
    fun guidingStarted(prev: NavState, nowMs: Long, route: NavRoute?): NavState {
        val r = prev as? NavState.Routing ?: return prev
        return NavState.Guiding(
            destinationLabel = r.destinationLabel,
            travelMode = r.travelMode,
            simulated = r.simulated,
            step = null,
            distanceToStepM = null,
            timeToStepS = null,
            remainingDistanceM = null,
            remainingTimeS = null,
            etaEpochMs = null,
            route = route,
            startedAtMs = nowMs,
            updatedAtMs = nowMs,
        )
    }

    /** Stato con la geometria nuova (ricalcolo, traffico, aggiornamento del percorso fatto). */
    fun withRoute(prev: NavState, route: NavRoute): NavState =
        (prev as? NavState.Guiding)?.copy(route = route) ?: prev

    // ── geometria ──────────────────────────────────────────────────────────

    /**
     * La parte di [points] da [at] in avanti: proiezione di [at] sul segmento più vicino, poi i
     * punti successivi. Distanze in proiezione equirettangolare locale (errore trascurabile sulle
     * poche centinaia di metri che contano). Con meno di due punti o senza posizione: [points].
     */
    fun remainingFrom(points: List<GeoPoint>, at: GeoPoint?): List<GeoPoint> {
        if (at == null || points.size < 2) return points
        val kx = METERS_PER_DEG * cos(Math.toRadians(at.lat))
        val ky = METERS_PER_DEG
        var best = 0
        var bestT = 0.0
        var bestD = Double.MAX_VALUE
        for (i in 0 until points.size - 1) {
            val a = points[i]
            val b = points[i + 1]
            val ax = (a.lng - at.lng) * kx
            val ay = (a.lat - at.lat) * ky
            val dx = (b.lng - a.lng) * kx
            val dy = (b.lat - a.lat) * ky
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val px = ax + t * dx
            val py = ay + t * dy
            val d = sqrt(px * px + py * py)
            if (d < bestD) {
                bestD = d; best = i; bestT = t
            }
        }
        val a = points[best]
        val b = points[best + 1]
        val head = GeoPoint(a.lat + (b.lat - a.lat) * bestT, a.lng + (b.lng - a.lng) * bestT)
        val out = ArrayList<GeoPoint>(points.size - best)
        out.add(head)
        // Proiezione proprio sul punto finale del segmento: quel punto è già la testa
        val from = if (bestT >= 1.0) best + 2 else best + 1
        for (i in from until points.size) out.add(points[i])
        return out
    }

    /**
     * Come [remainingFrom], ma la proiezione si cerca prima IN AVANTI dal tratto [hint] (quello
     * trovato la volta prima), entro [FORWARD_WINDOW_M] di percorso: su un andata e ritorno o
     * dopo un'inversione i due tratti sono vicini e la ricerca su tutto il percorso può agganciare
     * quello del ritorno, tagliando via il pezzo prima dell'inversione. Il più vicino in assoluto
     * vince solo se è più vicino di [JUMP_M] (posizione davvero altrove, suggerimento vecchio).
     * Con la direzione del fix ([bearingDeg]) un tratto percorso in senso opposto (oltre 90 gradi)
     * paga [WRONG_WAY_M]: è quello che distingue andata e ritorno a pochi metri l'uno dall'altro.
     * Restituisce il rimanente e il tratto trovato, da ripassare come [hint] la volta dopo.
     */
    fun remainingAhead(
        points: List<GeoPoint>,
        at: GeoPoint?,
        hint: Int,
        bearingDeg: Float? = null,
    ): Pair<List<GeoPoint>, Int> {
        if (at == null || points.size < 2) return points to 0
        val segs = points.size - 1
        val h = hint.coerceIn(0, segs - 1)
        var end = h
        var along = 0.0
        while (end < segs - 1 && along < FORWARD_WINDOW_M) {
            along += distanceM(points[end], points[end + 1])
            end++
        }
        val ahead = nearest(points, at, maxOf(0, h - 1), end, bearingDeg)
        val all = nearest(points, at, 0, segs - 1, bearingDeg)
        val pick = if (all.third + JUMP_M < ahead.third) all else ahead
        return cut(points, pick.first, pick.second) to pick.first
    }

    /** Tratto più vicino ad [at] fra [from] e [to] compresi: (indice, t sul tratto, distanza in m). */
    private fun nearest(points: List<GeoPoint>, at: GeoPoint, from: Int, to: Int, bearingDeg: Float?): Triple<Int, Double, Double> {
        val kx = METERS_PER_DEG * cos(Math.toRadians(at.lat))
        val ky = METERS_PER_DEG
        var best = from
        var bestT = 0.0
        var bestD = Double.MAX_VALUE
        for (i in from..to) {
            val a = points[i]
            val b = points[i + 1]
            val ax = (a.lng - at.lng) * kx
            val ay = (a.lat - at.lat) * ky
            val dx = (b.lng - a.lng) * kx
            val dy = (b.lat - a.lat) * ky
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
            val px = ax + t * dx
            val py = ay + t * dy
            var d = sqrt(px * px + py * py)
            if (bearingDeg != null && len2 > 0.0) {
                // Direzione del tratto (0 = nord, in senso orario) contro quella del fix
                val segBearing = Math.toDegrees(kotlin.math.atan2(dx, dy))
                var diff = Math.abs(((segBearing - bearingDeg) % 360.0 + 360.0) % 360.0)
                if (diff > 180.0) diff = 360.0 - diff
                if (diff > 90.0) d += WRONG_WAY_M
            }
            if (d < bestD) {
                bestD = d; best = i; bestT = t
            }
        }
        return Triple(best, bestT, bestD)
    }

    private fun cut(points: List<GeoPoint>, best: Int, bestT: Double): List<GeoPoint> {
        val a = points[best]
        val b = points[best + 1]
        val head = GeoPoint(a.lat + (b.lat - a.lat) * bestT, a.lng + (b.lng - a.lng) * bestT)
        val out = ArrayList<GeoPoint>(points.size - best)
        out.add(head)
        val from = if (bestT >= 1.0) best + 2 else best + 1
        for (i in from until points.size) out.add(points[i])
        return out
    }

    /** Finestra della ricerca in avanti di [remainingAhead], in metri di percorso. */
    const val FORWARD_WINDOW_M = 1_500.0

    /** Di quanto il più vicino in assoluto deve battere quello in avanti per vincere. */
    const val JUMP_M = 30.0

    /** Penalità di un tratto percorso in senso opposto alla direzione del fix. */
    const val WRONG_WAY_M = 50.0

    /** Distanza in metri tra due punti (stessa approssimazione di [remainingFrom]). */
    fun distanceM(a: GeoPoint, b: GeoPoint): Double {
        val kx = METERS_PER_DEG * cos(Math.toRadians((a.lat + b.lat) / 2))
        val dx = (b.lng - a.lng) * kx
        val dy = (b.lat - a.lat) * METERS_PER_DEG
        return sqrt(dx * dx + dy * dy)
    }

    private const val METERS_PER_DEG = 111_320.0
}
