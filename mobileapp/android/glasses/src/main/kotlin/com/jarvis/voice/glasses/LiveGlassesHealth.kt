package com.jarvis.voice.glasses

/**
 * Supervisore della live sugli occhiali (DESIGN-fase3-4.md, 6.2): riceve eventi (stato degli
 * occhiali, errori di sessione e dello stream, passare del tempo) e restituisce le azioni che
 * GlassesLink esegue. La fotocamera la decide [CameraHold]; qui piega, collegamento perso, caldo
 * e lente da riprovare. Solo la decisione, testabile in JVM.
 *
 * | Evento | Azione |
 * | cerniera chiusa (o HINGE_CLOSED) | timer di [FOLD_END_LIVE_MS] |
 * | cerniera riaperta prima (evento, o Tick con cerniera aperta e link collegato) | timer annullato (sessione e audio si riagganciano da soli) |
 * | timer scaduto | fine della live |
 * | link perso a cerniera aperta per [LINK_WARNING_MS] | avviso sul telefono, la live continua |
 * | thermal da SEVERE in su o THERMAL_HOT | avviso sulla lente per [ALERT_MS] (una volta per episodio) |
 * | THERMAL_CRITICAL o THERMAL_EMERGENCY della sessione | lente riprovata una volta dopo [LENS_RETRY_MS], con thermal a MODERATE o meno |
 */
class LiveGlassesHealth {

    sealed class Event {
        /** Metadati degli occhiali (link, cerniera, livello termico). */
        data class Glasses(val link: GlassesLinkState?, val hingeOpen: Boolean?, val thermal: String) : Event()
        /** Errore della sessione DAT (nome di DeviceSessionError). */
        data class SessionError(val name: String) : Event()
        /** Errore dello stream della fotocamera (nome di StreamError). */
        data class StreamError(val name: String) : Event()
        /**
         * Passare del tempo, con lo stato attuale degli occhiali: [GlassesSdk.devices] è uno
         * StateFlow e non riemette metadati uguali, quindi una cerniera riaperta dopo un
         * `HINGE_CLOSED` dello stream si vede solo qui.
         */
        data class Tick(val hingeOpen: Boolean? = null, val link: GlassesLinkState? = null) : Event() {
            override fun toString() = "Tick"
        }
    }

    sealed class Action {
        data class FoldStarted(val ms: Long) : Action()
        object FoldCancelled : Action() { override fun toString() = "FoldCancelled" }
        data class EndLive(val why: String) : Action()
        data class LensAlert(val text: String, val ms: Long) : Action()
        /** Avviso nella home del telefono; null = togli l'avviso. */
        data class PhoneWarning(val text: String?) : Action()
        object RetryLens : Action() { override fun toString() = "RetryLens" }
    }

    private var foldAt: Long? = null
    private var linkLostAt: Long? = null
    private var linkWarned = false
    private var thermalAlerted = false
    private var thermalOk = true
    private var lensFailedAt: Long? = null
    private var lensRetried = false

    @Synchronized
    fun onEvent(e: Event, now: Long): List<Action> = when (e) {
        is Event.Glasses -> onGlasses(e, now)
        is Event.StreamError -> when (e.name) {
            "HINGE_CLOSED" -> fold(now)
            "THERMAL_HOT" -> thermalAlert()
            else -> emptyList()
        }
        is Event.SessionError -> {
            if (e.name == "THERMAL_CRITICAL" || e.name == "THERMAL_EMERGENCY") {
                lensFailedAt = now
                lensRetried = false
            }
            emptyList()
        }
        is Event.Tick -> tick(e, now)
    }

    /** Fine della live: tutto azzerato (e l'avviso del telefono tolto, se c'era). */
    @Synchronized
    fun reset(): List<Action> {
        val warned = linkWarned
        foldAt = null
        linkLostAt = null
        linkWarned = false
        thermalAlerted = false
        thermalOk = true
        lensFailedAt = null
        lensRetried = false
        return if (warned) listOf(Action.PhoneWarning(null)) else emptyList()
    }

    private fun onGlasses(e: Event.Glasses, now: Long): List<Action> {
        val out = mutableListOf<Action>()
        if (e.hingeOpen == false) out += fold(now)
        else if (e.hingeOpen == true && foldAt != null) {
            foldAt = null
            out += Action.FoldCancelled
        }
        when (e.link) {
            GlassesLinkState.CONNECTED -> {
                linkLostAt = null
                if (linkWarned) {
                    linkWarned = false
                    out += Action.PhoneWarning(null)
                }
            }
            GlassesLinkState.DISCONNECTED -> if (e.hingeOpen != false && linkLostAt == null) linkLostAt = now
            else -> {}
        }
        val rank = ThermalLevels.rank(e.thermal)
        if (rank >= ThermalLevels.SEVERE) {
            thermalOk = false
            out += thermalAlert()
        } else if (rank >= 0) {
            thermalOk = true
            thermalAlerted = false
        }
        return out
    }

    private fun fold(now: Long): List<Action> {
        if (foldAt != null) return emptyList()
        foldAt = now
        return listOf(Action.FoldStarted(FOLD_END_LIVE_MS))
    }

    private fun thermalAlert(): List<Action> {
        if (thermalAlerted) return emptyList()
        thermalAlerted = true
        return listOf(Action.LensAlert(THERMAL_ALERT, ALERT_MS))
    }

    private fun tick(e: Event.Tick, now: Long): List<Action> {
        val out = mutableListOf<Action>()
        // Occhiali collegati con la cerniera aperta da almeno HINGE_STALE_MS dopo la piega: la piega
        // è finita anche senza un evento nuovo (gli occhiali piegati di solito perdono il link)
        foldAt?.let {
            if (e.hingeOpen == true && e.link == GlassesLinkState.CONNECTED && now - it >= HINGE_STALE_MS) {
                foldAt = null
                out += Action.FoldCancelled
            }
        }
        foldAt?.let {
            if (now - it >= FOLD_END_LIVE_MS) {
                foldAt = null
                out += Action.EndLive(FOLD_END_WHY)
            }
        }
        linkLostAt?.let {
            if (!linkWarned && now - it >= LINK_WARNING_MS) {
                linkWarned = true
                out += Action.PhoneWarning(LINK_WARNING)
            }
        }
        lensFailedAt?.let {
            if (!lensRetried && thermalOk && now - it >= LENS_RETRY_MS) {
                lensRetried = true
                out += Action.RetryLens
            }
        }
        return out
    }

    companion object {
        /** Dopo una piega, cerniera aperta e link collegato a un Tick almeno tanto dopo: piega finita. */
        const val HINGE_STALE_MS = 3_000L
        /** Cerniera chiusa per tanto durante la live: la live finisce. */
        const val FOLD_END_LIVE_MS = 20_000L
        /** Link perso (cerniera aperta) per tanto: avviso sul telefono. */
        const val LINK_WARNING_MS = 120_000L
        /** Sessione chiusa per il caldo: la lente si riprova una volta dopo tanto. */
        const val LENS_RETRY_MS = 120_000L
        const val ALERT_MS = 8_000L
        const val THERMAL_ALERT = "Occhiali caldi: fotocamera spenta"
        const val LINK_WARNING = "Occhiali scollegati da 2 minuti: la live continua sul telefono"
        const val FOLD_END_WHY = "occhiali piegati"
    }
}
