package com.jarvis.voice.glasses

/**
 * Finestra di manovra (FM) della navigazione sulla lente (DESIGN-navigazione.md 1.5, verifica del
 * 14/12). Logica pura, test JVM. Dentro la FM vince sempre la mappa piena; fuori, contenuti, live e
 * conferme passano davanti.
 *
 * Aperta se:
 *  - il TEMPO alla manovra è sotto [Config.timeS] (25 s), oppure la DISTANZA è sotto una soglia
 *    per modo: [Config.walkM] a piedi (60 m), [Config.townM] in città (300 m), [Config.fastM] su
 *    strada veloce (800 m). La sola distanza a piedi non va: a 5 km/h 300 m sono 3,5 minuti e la
 *    FM resterebbe aperta quasi sempre;
 *  - nei primi [Config.startMs] (10 s) dopo l'avvio o dopo un ricalcolo, durante il ricalcolo, e
 *    all'arrivo.
 *
 * Strada veloce: velocità sopra [Config.fastMps] (50 km/h); si torna in città solo sotto
 * [Config.townMps] (40 km/h), così a 50 km/h la soglia non salta tra 300 e 800 m a ogni fix.
 * Uscita con isteresi: aperta per la manovra, si chiude solo quando tempo e distanza superano le
 * soglie di [Config.exitFactor] (il tempo stimato oscilla di qualche secondo da un NavInfo all'altro).
 *
 * Durata massima: aperta di fila per [Config.maxOpenMs], la FM si "rilascia" per
 * [Config.releaseMs] anche se la manovra successiva è vicina, così contenuti e conferme in coda
 * passano. Solo se qualcosa è davvero in coda (`queued`): senza, rilasciarla toglierebbe la mappa
 * per niente e in "solo manovre" chiuderebbe la sessione ogni minuto in coda al semaforo. E mai a
 * manovra imminente ([Config.imminentS] o [Config.imminentM]): il rilascio non deve cadere proprio
 * sulla svolta. L'arrivo non si rilascia (dura 8 s).
 *
 * Soglie [NON VERIFICATO], da tarare in P2 e P3. Tempi in `SystemClock.elapsedRealtime()`.
 */
class ManeuverWindow(private val config: Config = Config()) {

    data class Config(
        val timeS: Int = 25,
        val walkM: Int = 60,
        val townM: Int = 300,
        val fastM: Int = 800,
        val fastMps: Float = 50f / 3.6f,
        val townMps: Float = 40f / 3.6f,
        val startMs: Long = 10_000L,
        val maxOpenMs: Long = 60_000L,
        val releaseMs: Long = 10_000L,
        val exitFactor: Float = 1.2f,
        val imminentS: Int = 10,
        val imminentM: Int = 60,
    )

    /** Perché la FM è aperta (per i log). */
    enum class Reason { NONE, MANEUVER, START, REROUTE, REROUTING, ARRIVED }

    /** Esito: [open] aperta; [released] chiusa solo perché rilasciata dopo [Config.maxOpenMs]. */
    data class State(val open: Boolean, val reason: Reason, val released: Boolean = false)

    private var openSince: Long? = null
    private var releaseUntil = 0L
    private var near = false
    private var fastRoad = false

    /** Aggiorna e risponde. Da chiamare a ogni decisione dell'arbitro, con tempi crescenti. */
    fun update(
        nowMs: Long,
        distanceToStepM: Int?,
        timeToStepS: Int?,
        speedMps: Float?,
        walking: Boolean,
        startedAtMs: Long,
        reroutedAtMs: Long?,
        rerouting: Boolean,
        arrived: Boolean,
        queued: Boolean = false,
    ): State {
        if (speedMps != null) {
            if (speedMps >= config.fastMps) fastRoad = true
            else if (speedMps < config.townMps) fastRoad = false
        }
        near = nearManeuver(distanceToStepM, timeToStepS, walking)
        val reason = when {
            arrived -> Reason.ARRIVED
            rerouting -> Reason.REROUTING
            nowMs - startedAtMs in 0 until config.startMs -> Reason.START
            reroutedAtMs != null && nowMs - reroutedAtMs in 0 until config.startMs -> Reason.REROUTE
            near -> Reason.MANEUVER
            else -> Reason.NONE
        }
        if (reason == Reason.ARRIVED) {
            openSince = openSince ?: nowMs
            return State(true, reason)
        }
        if (reason == Reason.NONE) {
            openSince = null
            return State(false, reason)
        }
        val imminent = imminent(distanceToStepM, timeToStepS)
        if (nowMs < releaseUntil && !imminent) return State(false, reason, released = true)
        val since = openSince ?: nowMs.also { openSince = it }
        if (nowMs - since >= config.maxOpenMs && queued && !imminent) {
            openSince = null
            releaseUntil = nowMs + config.releaseMs
            return State(false, reason, released = true)
        }
        return State(true, reason)
    }

    /** Dimentica tutto (fine navigazione). */
    fun reset() {
        openSince = null
        releaseUntil = 0L
        near = false
        fastRoad = false
    }

    /** Soglia di distanza del modo attuale, in metri. */
    fun thresholdM(walking: Boolean): Int = when {
        walking -> config.walkM
        fastRoad -> config.fastM
        else -> config.townM
    }

    /** Svolta a pochi secondi o metri: la FM non si rilascia (e un rilascio in corso finisce). */
    private fun imminent(distanceM: Int?, timeS: Int?): Boolean =
        (timeS != null && timeS in 0..config.imminentS) || (distanceM != null && distanceM in 0..config.imminentM)

    private fun nearManeuver(distanceM: Int?, timeS: Int?, walking: Boolean): Boolean {
        val limitM = thresholdM(walking)
        // Entrata: tempo o distanza sotto soglia. Uscita (già vicini): entrambi oltre la soglia allargata.
        val factor = if (near) config.exitFactor else 1f
        val byTime = timeS != null && timeS >= 0 && timeS <= config.timeS * factor
        val byDistance = distanceM != null && distanceM >= 0 && distanceM <= limitM * factor
        return byTime || byDistance
    }
}
