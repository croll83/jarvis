package com.jarvis.voice.glasses

/**
 * Finestra di manovra (FM) della navigazione sulla lente (DESIGN-navigazione.md 1.5 e sezione 10).
 * Logica pura, test JVM. Dentro la FM vince sempre la mappa piena; fuori, contenuti, live e
 * conferme passano davanti, la mappa è piccola ("mappa sempre" con la fascia) oppure spenta
 * ("solo vicino alle manovre").
 *
 * Regola della 0.7.3 (P1 bis del 15/12: in città, con manovre ogni 150-350 m, la regola "25 s
 * OPPURE 300 m" con l'uscita a isteresi teneva la FM sempre aperta, quindi fascia piccola e "solo
 * vicino alle manovre" non si vedevano mai):
 *  - **apertura**: tempo alla manovra entro [Config.openS] (20 s) E distanza entro la soglia del
 *    modo ([Config.walkM] 60 m a piedi, [Config.townM] 300 m in città, [Config.fastM] 800 m su
 *    strada veloce), cioè il più corto dei due anticipi; oppure manovra imminente (entro
 *    [Config.imminentS] o [Config.imminentM], a piedi [Config.imminentWalkM]); oppure nei primi
 *    [Config.startMs] dopo l'avvio o un ricalcolo, durante il ricalcolo e all'arrivo. Senza il
 *    tempo dell'SDK il tempo si stima dalla distanza con la velocità tipica del modo;
 *  - **chiusura**: aperta per una manovra, la FM resta aperta finché quella manovra non è passata
 *    (cambia la chiave della manovra, `NavManeuverKey`), e per [Config.postMs] dopo; niente
 *    isteresi sulla distanza. Allora si guarda la manovra nuova: si chiude solo se la FM resterebbe
 *    chiusa almeno [Config.minClosedS] (tempo alla manovra nuova meno [Config.openS]), altrimenti le
 *    due manovre si fondono in un solo tratto di mappa piena. Lo stesso alla fine dei primi 10 s
 *    dopo avvio o ricalcolo. Senza chiave (vecchi chiamanti) si chiude quando il tempo stimato supera
 *    [Config.openS] più [Config.minClosedS];
 *  - **fra due manovre** ([State.keepLens], per "solo vicino alle manovre"): la sessione si chiude
 *    solo se resterebbe chiusa almeno [Config.minOffS], calcolato alla chiusura con la riapertura
 *    [Config.reopenLeadS] prima della FM (sessione e collegamento veloce costano circa 1,5 s);
 *    altrimenti la sessione resta aperta e la lente resta nera (fix della review della 0.7.3: con la
 *    mappa tenuta, in città "solo vicino alle manovre" era identico a "mappa sempre"). Da chiusa
 *    o nera, la mappa torna a [Config.openS] più [Config.reopenLeadS] secondi dalla manovra
 *    ([State.reopening]);
 *  - [State.untilOpenS]: secondi stimati all'apertura della FM, per la fascia piccola (piena poco
 *    prima dell'apertura) e per il disegno.
 *
 * Con 30 km/h (simulazione sulla classe compilata): manovre ogni 150 m (18 s) restano un tratto
 * solo di mappa piena; ogni 350 m (42 s) circa 18 s di FM chiusa, cioè circa 14 s di fascia piccola
 * ("mappa sempre") o circa 13 s di lente nera più 5 s di mappa in anticipo ("solo vicino alle
 * manovre"); ogni 600 m (72 s) circa 43 s di lente spenta. Sopra i 40 km/h con manovre ogni
 * 150-350 m la FM resta aperta: il limite è fisico, non delle soglie.
 *
 * Strada veloce: velocità sopra [Config.fastMps] (50 km/h); si torna in città solo sotto
 * [Config.townMps] (40 km/h), così a 50 km/h la soglia non salta tra 300 e 800 m a ogni fix.
 *
 * Durata massima: aperta di fila per [Config.maxOpenMs], la FM si "rilascia" per
 * [Config.releaseMs] anche se la manovra è vicina, così contenuti e conferme in coda passano. Solo
 * se qualcosa è davvero in coda (`queued`) e mai a manovra imminente. L'arrivo non si rilascia.
 *
 * Soglie [NON VERIFICATO], da tarare nelle prove. Tempi in `SystemClock.elapsedRealtime()`.
 */
class ManeuverWindow(private val config: Config = Config()) {

    data class Config(
        val openS: Int = 20,
        val walkM: Int = 60,
        val townM: Int = 300,
        val fastM: Int = 800,
        val fastMps: Float = 50f / 3.6f,
        val townMps: Float = 40f / 3.6f,
        val startMs: Long = 10_000L,
        val maxOpenMs: Long = 60_000L,
        val releaseMs: Long = 10_000L,
        val imminentS: Int = 8,
        val imminentM: Int = 60,
        val imminentWalkM: Int = 30,
        val postMs: Long = 3_000L,
        val minClosedS: Int = 10,
        val minOffS: Int = 15,
        val reopenLeadS: Int = 5,
        /** Velocità tipiche per stimare il tempo quando l'SDK non lo dà (m/s). */
        val walkSpeedMps: Float = 1.4f,
        val townSpeedMps: Float = 30f / 3.6f,
        val fastSpeedMps: Float = 80f / 3.6f,
    )

    /** Perché la FM è aperta (per i log). */
    enum class Reason { NONE, MANEUVER, START, REROUTE, REROUTING, ARRIVED }

    /**
     * Esito: [open] aperta; [released] chiusa solo perché rilasciata dopo [Config.maxOpenMs];
     * [untilOpenS] secondi stimati all'apertura per la manovra corrente (0 o meno = adesso, null =
     * ignoto); [keepLens] = FM chiusa ma la sessione resta aperta anche in "solo vicino alle
     * manovre" (intervallo troppo corto per chiudere la sessione, o riapertura in anticipo);
     * [reopening] = la FM si apre entro [Config.reopenLeadS]: in "solo vicino alle manovre" la mappa
     * torna già adesso, prima solo la lente nera (sessione aperta, niente sulla lente).
     */
    data class State(
        val open: Boolean,
        val reason: Reason,
        val released: Boolean = false,
        val untilOpenS: Int? = null,
        val keepLens: Boolean = false,
        val reopening: Boolean = false,
    )

    /** Secondi di anticipo della riapertura della lente prima della FM ("solo vicino alle manovre"). */
    val reopenLeadS: Int get() = config.reopenLeadS

    private var openSince: Long? = null
    private var releaseUntil = 0L
    private var fastRoad = false
    /** Aperta per una manovra: fino al passaggio di [latchKey] (più [Config.postMs]). */
    private var latched = false
    private var latchKey: String? = null
    private var keyChangedAt: Long? = null
    private var inSpecial = false
    /** Intervallo corto fra due manovre, deciso alla chiusura: la lente resta ("solo manovre"). */
    private var shortGap = false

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
        maneuverKey: String? = null,
    ): State {
        if (speedMps != null) {
            if (speedMps >= config.fastMps) fastRoad = true
            else if (speedMps < config.townMps) fastRoad = false
        }
        val est = estimateS(distanceToStepM, timeToStepS, walking)
        val untilOpen = est?.let { it - config.openS }
        if (arrived) {
            openSince = openSince ?: nowMs
            latched = false
            shortGap = false
            return State(true, Reason.ARRIVED, untilOpenS = 0)
        }
        val nearNow = near(distanceToStepM, timeToStepS, est, walking)
        val special = when {
            rerouting -> Reason.REROUTING
            nowMs - startedAtMs in 0 until config.startMs -> Reason.START
            reroutedAtMs != null && nowMs - reroutedAtMs in 0 until config.startMs -> Reason.REROUTE
            else -> null
        }
        if (special != null) {
            inSpecial = true
            // Durante avvio e ricalcolo la FM è aperta comunque: la manovra vicina la tiene aperta
            // anche dopo, con la chiave di adesso
            if (nearNow) latch(maneuverKey)
        } else if (inSpecial) {
            inSpecial = false
            // Fine dei primi 10 s: come il passaggio di una manovra, senza l'attesa
            if (!latched && mergeOpen(untilOpen)) latch(maneuverKey)
            else if (!latched) close(untilOpen)
        }
        if (latched) {
            val changed = maneuverKey != null && latchKey != null && maneuverKey != latchKey
            if (changed) {
                val at = keyChangedAt ?: nowMs.also { keyChangedAt = it }
                if (nowMs - at >= config.postMs) {
                    keyChangedAt = null
                    if (nearNow || mergeOpen(untilOpen)) latch(maneuverKey) else close(untilOpen)
                }
            } else {
                keyChangedAt = null
                if (maneuverKey == null && !nearNow && !mergeOpen(untilOpen)) close(untilOpen)
            }
        } else if (nearNow && special == null) {
            latch(maneuverKey)
        }
        val reason = special ?: if (latched) Reason.MANEUVER else Reason.NONE
        if (reason == Reason.NONE) {
            openSince = null
            // Da chiusa: la lente si riapre poco prima della FM ("solo vicino alle manovre")
            val lead = untilOpen != null && untilOpen <= config.reopenLeadS
            return State(false, reason, untilOpenS = untilOpen, keepLens = shortGap || lead, reopening = lead)
        }
        val imminent = imminent(distanceToStepM, timeToStepS, walking)
        if (nowMs < releaseUntil && !imminent) return State(false, reason, released = true, untilOpenS = untilOpen)
        val since = openSince ?: nowMs.also { openSince = it }
        if (nowMs - since >= config.maxOpenMs && queued && !imminent) {
            openSince = null
            releaseUntil = nowMs + config.releaseMs
            return State(false, reason, released = true, untilOpenS = untilOpen)
        }
        return State(true, reason, untilOpenS = untilOpen)
    }

    /** Dimentica tutto (fine o inizio di una navigazione). */
    fun reset() {
        openSince = null
        releaseUntil = 0L
        fastRoad = false
        latched = false
        latchKey = null
        keyChangedAt = null
        inSpecial = false
        shortGap = false
    }

    /** Soglia di distanza del modo attuale, in metri. */
    fun thresholdM(walking: Boolean): Int = when {
        walking -> config.walkM
        fastRoad -> config.fastM
        else -> config.townM
    }

    /**
     * Tempo alla manovra in secondi: quello dell'SDK, altrimenti la distanza alla velocità tipica
     * del modo. null se non si sa niente.
     */
    fun estimateS(distanceM: Int?, timeS: Int?, walking: Boolean): Int? {
        if (timeS != null && timeS >= 0) return timeS
        val d = distanceM?.takeIf { it >= 0 } ?: return null
        val v = when {
            walking -> config.walkSpeedMps
            fastRoad -> config.fastSpeedMps
            else -> config.townSpeedMps
        }
        return Math.round(d / v)
    }

    private fun latch(key: String?) {
        latched = true
        latchKey = key
        keyChangedAt = null
        shortGap = false
    }

    private fun close(untilOpen: Int?) {
        latched = false
        latchKey = null
        keyChangedAt = null
        // Lente spenta solo se resterebbe spenta abbastanza (riapertura in anticipo compresa)
        shortGap = untilOpen != null && untilOpen - config.reopenLeadS < config.minOffS
    }

    /** La FM resterebbe chiusa meno di [Config.minClosedS]: meglio un tratto solo di mappa piena. */
    private fun mergeOpen(untilOpen: Int?): Boolean = untilOpen != null && untilOpen < config.minClosedS

    /** Svolta a pochi secondi o metri: la FM si apre e non si rilascia. */
    private fun imminent(distanceM: Int?, timeS: Int?, walking: Boolean): Boolean {
        val m = if (walking) config.imminentWalkM else config.imminentM
        return (timeS != null && timeS in 0..config.imminentS) || (distanceM != null && distanceM in 0..m)
    }

    private fun near(distanceM: Int?, timeS: Int?, est: Int?, walking: Boolean): Boolean {
        if (imminent(distanceM, timeS, walking)) return true
        val byTime = est != null && est <= config.openS
        val byDistance = distanceM == null || distanceM <= thresholdM(walking)
        return byTime && byDistance
    }
}
