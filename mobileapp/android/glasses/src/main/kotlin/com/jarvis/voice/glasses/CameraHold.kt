package com.jarvis.voice.glasses

/**
 * Fotocamera pronta durante la live (DESIGN-fase3-4.md, sezione 2.1): decide se lo stream va
 * tenuto aperto ([Decision.hold]) e cosa dire all'hub con `video{on, paused, reason}`. Solo la
 * decisione, testabile in JVM: aprire e chiudere tocca a GlassesLink con [GlassesCamera].
 *
 * Tabella 2.1, in ordine di precedenza:
 *  - batteria bassa (`BATTERY_LOW`): spenta fino a fine live, `{on:false, reason:"battery"}`;
 *  - caldo (`THERMAL_HOT` o `thermal` da SEVERE in su): spenta, `{on:false, reason:"thermal"}`,
 *    di nuovo pronta solo dopo [COOL_MS] di fila con `thermal` a MODERATE o meno;
 *  - cerniera chiusa (`hingeOpen` falso o `HINGE_CLOSED`): `{on:false, reason:"hinge"}`, pronta
 *    quando si riapre;
 *  - errore dello stream (`PEAK_POWER_LIMIT`, `STREAM_ERROR`, `TIMEOUT`, apertura fallita):
 *    hold rilasciato, un solo nuovo tentativo dopo [ERROR_RETRY_MS]; all'hub `{on:true}`, perché
 *    la foto a richiesta (come nella 0.6.3) resta possibile;
 *  - impostazione spenta durante la live: hold rilasciato, all'hub `{on:true}` (foto a richiesta).
 *  Solo caldo, batteria e cerniera dicono all'hub `on:false`: lì nemmeno la foto a richiesta
 *  riuscirebbe. Un `on:false` per un solo errore lasciava l'hub senza `guarda` (review 13/12);
 *  - muto dal tocco singolo: `{on:true, paused:true, reason:"muted"}`;
 *  - sessione in pausa: `{on:true, paused:true, reason:"session_paused"}`;
 *  - altrimenti `{on:true, paused:false}` e, con l'impostazione accesa, stream tenuto aperto.
 * Impostazione spenta dall'inizio della live: comportamento della 0.6.3 (fotocamera a richiesta),
 * gli errori dello stream non la fermano.
 */
class CameraHold(private val clock: () -> Long) {

    data class Inputs(
        /** Live accettata dall'hub con la fotocamera (`video` nell'offer e nell'accept). */
        val live: Boolean,
        /** Impostazione "Fotocamera pronta durante la live". */
        val prefOn: Boolean,
        /** Fotocamera usabile (preferenza, registrazione, permesso in Meta AI). */
        val available: Boolean = true,
        val muted: Boolean = false,
        val sessionPaused: Boolean = false,
        /** null = stato della cerniera sconosciuto. */
        val hingeOpen: Boolean? = true,
        /** Nome del ThermalLevel del DAT (UNKNOWN, NONE, LIGHT, MODERATE, SEVERE, ...). */
        val thermal: String = "",
    )

    /** `video{on, paused, reason}` per l'hub; [reason] vuoto = non mandato. */
    data class Video(val on: Boolean, val paused: Boolean, val reason: String = "")

    /**
     * [hold] = stream da tenere aperto; [release] = motivo per chiuderlo se è aperto (vuoto con
     * [hold]); [video] = stato per l'hub (null fuori dalla live).
     */
    data class Decision(val hold: Boolean, val release: String, val video: Video?)

    private var batteryBlocked = false
    private var thermalBlocked = false
    private var coolSince: Long? = null
    private var hingeError = false
    private var hingeErrorAt = 0L
    private var errorAt: Long? = null
    private var errorRetryUsed = false
    private var errorBlocked = false
    private var prefSeenOn = false

    @Synchronized
    fun evaluate(i: Inputs): Decision {
        if (!i.live) {
            resetLocked()
            return Decision(false, REASON_LIVE_END, null)
        }
        val now = clock()
        val rank = ThermalLevels.rank(i.thermal)
        if (rank >= ThermalLevels.SEVERE) {
            thermalBlocked = true
            coolSince = null
        } else if (thermalBlocked) {
            if (rank <= ThermalLevels.MODERATE) {
                val since = coolSince ?: now.also { coolSince = it }
                if (now - since >= COOL_MS) {
                    thermalBlocked = false
                    coolSince = null
                }
            } else {
                coolSince = null
            }
        }
        if (i.prefOn) prefSeenOn = true
        if (hingeError && i.hingeOpen == true && now - hingeErrorAt >= HINGE_ERROR_HOLD_MS) hingeError = false
        val e = errorAt
        if (e != null && now - e >= ERROR_RETRY_MS && !errorBlocked) {
            errorAt = null
            errorRetryUsed = true
        }
        val errorActive = i.prefOn && (errorBlocked || errorAt != null)
        val hinge = i.hingeOpen == false || hingeError
        val userOff = !i.prefOn && prefSeenOn
        val (video, release) = when {
            batteryBlocked -> Video(false, false, REASON_BATTERY) to REASON_BATTERY
            thermalBlocked -> Video(false, false, REASON_THERMAL) to REASON_THERMAL
            hinge -> Video(false, false, REASON_HINGE) to REASON_HINGE
            // Hold rilasciato, fotocamera a richiesta: per l'hub resta accesa (snapshot come nella 0.6.3)
            errorActive -> Video(true, false) to REASON_ERROR
            userOff -> Video(true, false) to REASON_USER_OFF
            i.muted -> Video(true, true, REASON_MUTED) to REASON_MUTED
            i.sessionPaused -> Video(true, true, REASON_SESSION_PAUSED) to REASON_SESSION_PAUSED
            !i.prefOn -> Video(true, false) to REASON_PREF_OFF
            !i.available -> Video(true, false) to REASON_UNAVAILABLE
            else -> Video(true, false) to ""
        }
        val hold = release.isEmpty()
        return Decision(hold, release, video)
    }

    /** Errore dello stream (nome di StreamError del DAT) o apertura fallita ([OPEN_FAILED]). */
    @Synchronized
    fun onStreamError(name: String) {
        when (name) {
            "THERMAL_HOT" -> {
                thermalBlocked = true
                coolSince = null
            }
            "BATTERY_LOW" -> batteryBlocked = true
            "HINGE_CLOSED" -> {
                hingeError = true
                hingeErrorAt = clock()
            }
            else -> if (errorRetryUsed) errorBlocked = true else if (errorAt == null) errorAt = clock()
        }
    }

    /** Fine della live: si riparte da zero. */
    @Synchronized
    fun reset() = resetLocked()

    private fun resetLocked() {
        batteryBlocked = false
        thermalBlocked = false
        coolSince = null
        hingeError = false
        errorAt = null
        errorRetryUsed = false
        errorBlocked = false
        prefSeenOn = false
    }

    companion object {
        /** Raffreddamento: thermal a MODERATE o meno per tanto, di fila, prima di riaprire. */
        const val COOL_MS = 60_000L
        /** Dopo un errore dello stream: un solo nuovo tentativo dopo tanto. */
        const val ERROR_RETRY_MS = 30_000L
        /** HINGE_CLOSED dello stream: vale finché la cerniera risulta aperta per almeno tanto. */
        const val HINGE_ERROR_HOLD_MS = 3_000L
        /** Apertura dello stream fallita (addCamera o start, a tutti i fotogrammi al secondo). */
        const val OPEN_FAILED = "OPEN_FAILED"

        const val REASON_LIVE_END = "live_end"
        const val REASON_MUTED = "muted"
        const val REASON_SESSION_PAUSED = "session_paused"
        const val REASON_THERMAL = "thermal"
        const val REASON_BATTERY = "battery"
        const val REASON_HINGE = "hinge"
        const val REASON_ERROR = "error"
        const val REASON_USER_OFF = "user_off"
        /** Impostazione spenta dall'inizio: fotocamera a richiesta, come la 0.6.3 (non va all'hub). */
        const val REASON_PREF_OFF = "pref_off"
        const val REASON_UNAVAILABLE = "unavailable"
    }
}

/** Livelli termici del DAT (ThermalLevel) in ordine, per nome. */
object ThermalLevels {
    private val ORDER = listOf("NONE", "LIGHT", "MODERATE", "SEVERE", "CRITICAL", "EMERGENCY", "SHUTDOWN")
    const val MODERATE = 2
    const val SEVERE = 3

    /** Posizione del livello (NONE = 0); -1 = sconosciuto (UNKNOWN o vuoto), che non blocca. */
    fun rank(name: String?): Int = ORDER.indexOf(name ?: "")
}
