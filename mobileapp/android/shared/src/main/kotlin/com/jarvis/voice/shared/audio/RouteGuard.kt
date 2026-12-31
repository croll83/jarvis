package com.jarvis.voice.shared.audio

/**
 * Decisioni del controllo della rotta di una live (vedi [LiveAudioRouting]): solo la logica,
 * niente Android, così si prova sulla JVM con un orologio finto.
 *
 * Fase 0, T3 (DAT-FASE0.md, "perché la rotta HFP si perde al ping 4"): Android imposta
 * MODE_IN_COMMUNICATION e il dispositivo di comunicazione una volta sola e non li rifà. Se l'app
 * perde il microfono (niente servizio in primo piano col tipo microphone) prima silenzia la
 * registrazione (zeri digitali, anche su SCO), poi dopo 6-12 s riporta il mode a NORMAL, il link
 * SCO si chiude e la registrazione ricade sul microfono del telefono, silenziato anche lui.
 * Quindi:
 *  - registrazione silenziata (Android lo dice, oppure almeno [zeroRunFrames] frame di zeri
 *    digitali di fila) = [Health.BLOCKED]: si avvisa e non si rifà niente, Android lo ignorerebbe.
 *    Gli zeri non contano mentre il modello suona e per [playbackMarginMs] dopo ([notePlayback]):
 *    con VOICE_COMMUNICATION, AEC e NS la soppressione dell'eco consegna silenzio digitale quando
 *    parla solo Gemini (prova sul campo 0.6.6, DIAGNOSI-066.md sezione 4). Il silenziamento detto
 *    da Android ([Snapshot.clientSilenced]) vale sempre; [Decision.cause] dice quale dei due;
 *  - mode tornato a NORMAL o dispositivo di comunicazione cambiato con il microfono disponibile =
 *    [Action.REAPPLY] (setMode, setCommunicationDevice e ingresso preferito della registrazione di
 *    nuovo), al più [maxReapplies] volte in [windowMs] e non più spesso di [minGapMs]; finiti i
 *    tentativi [Health.LOST] con [Action.FALLBACK_SPEAKER] una volta: vivavoce e microfono del
 *    telefono per il resto della live, senza altri tentativi (meglio della voce del telefono che
 *    del silenzio all'hub);
 *  - mode di un'altra app (chiamata, squillo, redirect) = [Health.OTHER_APP] senza toccare
 *    niente: mai litigare con una telefonata;
 *  - con la rotta SCO voluta e la registrazione sul microfono del telefono, i frame non vanno
 *    all'hub ([Decision.forwardMic] false): si manda silenzio, mai il microfono del telefono;
 *    se dura più di [offTargetGraceMs] si rifà la rotta;
 *  - SCO sparito (occhiali scollegati) = [Health.NO_TARGET] e [Action.FALLBACK_SPEAKER] una volta:
 *    vivavoce e microfono del telefono finché lo SCO non torna, poi di nuovo [Action.REAPPLY].
 */
class RouteGuard(
    /** true = rotta voluta Bluetooth SCO (occhiali); false = vivavoce del telefono. */
    private val wantSco: Boolean,
    private val clock: () -> Long,
    private val minGapMs: Long = MIN_GAP_MS,
    private val maxReapplies: Int = MAX_REAPPLIES,
    private val windowMs: Long = WINDOW_MS,
    private val offTargetGraceMs: Long = OFF_TARGET_GRACE_MS,
    private val zeroRunFrames: Int = ZERO_RUN_FRAMES,
    private val enterGraceMs: Long = ENTER_GRACE_MS,
    private val playbackMarginMs: Long = PLAYBACK_MARGIN_MS,
) {
    /** Stato dell'audio come lo legge [LiveAudioRouting]. */
    data class Snapshot(
        /** AudioManager.getMode(). */
        val mode: Int,
        /** Il dispositivo di comunicazione è quello voluto (SCO o vivavoce). */
        val commOnTarget: Boolean,
        /** Il dispositivo voluto è tra quelli disponibili (per il vivavoce sempre true). */
        val targetAvailable: Boolean,
        /** La registrazione arriva dal dispositivo voluto; null = non si sa o non conta (vivavoce). */
        val captureOnTarget: Boolean?,
        /** AudioRecordingConfiguration.isClientSilenced della nostra registrazione. */
        val clientSilenced: Boolean,
    )

    enum class Health {
        OK,
        /** Rotta persa, la si sta rifacendo: nessun avviso finché i tentativi bastano. */
        REROUTING,
        /** Android ha silenziato la registrazione (app senza microfono, telefono bloccato). */
        BLOCKED,
        /** Il mode è di un'altra app: telefonata, squillo, chiamata VoIP. */
        OTHER_APP,
        /** Tentativi finiti: la rotta voluta non torna, si usa il telefono fino alla fine della live. */
        LOST,
        /** Dispositivo voluto (SCO) non disponibile: si usa il telefono. */
        NO_TARGET,
    }

    enum class Action { NONE, REAPPLY, FALLBACK_SPEAKER }

    /** Perché la registrazione è [Health.BLOCKED]. */
    enum class Cause {
        /** Android lo dice (AudioRecordingConfiguration.isClientSilenced): vero muto, avviso subito. */
        SILENCED,
        /** Zeri digitali di fila senza voce del modello: forse muto, avviso solo se dura. */
        ZEROS,
    }

    data class Decision(
        val health: Health,
        val action: Action,
        val forwardMic: Boolean,
        /** Solo con [Health.BLOCKED]: chi l'ha deciso. */
        val cause: Cause? = null,
        /** Il modello suonava (o aveva appena smesso, entro il margine) alla decisione. */
        val modelPlaying: Boolean = false,
    )

    private var zeroRun = 0
    private var offTargetSince: Long? = null
    private var fallbackApplied = false
    /** Rotta persa per sempre: vivavoce e microfono del telefono fino alla fine della live. */
    private var lostOnSpeaker = false
    private val reapplies = ArrayDeque<Long>()
    private var forward = true
    /** Ingresso nella live: la prima rotta SCO impiega circa 0,7 s (T3, T6b), non va rifatta subito. */
    private val enteredAt = clock()
    /** Ultima scrittura della voce del modello sull'AudioTrack (thread del player), [clock]. */
    @Volatile private var lastPlaybackAt: Long? = null

    /**
     * La rotta voluta non c'era già all'ingresso e si è partiti dal vivavoce: niente
     * [Action.FALLBACK_SPEAKER] da rifare, e se lo SCO compare si passa a lui.
     */
    @Synchronized
    fun startedOnFallback() {
        fallbackApplied = true
    }

    /**
     * La voce del modello è appena passata all'AudioTrack (thread del player, a ogni pezzo da
     * 20 ms): da qui e per [playbackMarginMs] gli zeri del microfono sono l'AEC, non un muto.
     */
    fun notePlayback() {
        lastPlaybackAt = clock()
    }

    /** Il modello suona adesso, o ha smesso da meno di [playbackMarginMs]. */
    fun playbackRecent(): Boolean {
        val at = lastPlaybackAt ?: return false
        return clock() - at < playbackMarginMs
    }

    /**
     * Un frame del microfono (thread del microfono). true = da mandare all'hub così com'è,
     * false = da sostituire con silenzio (decisione dell'ultimo [evaluate]). [playbackRecent] =
     * il modello suona o ha appena smesso: gli zeri non contano (e la serie riparte da capo).
     */
    @Synchronized
    fun onFrame(allZero: Boolean, playbackRecent: Boolean = false): Boolean {
        zeroRun = if (allZero && !playbackRecent) zeroRun + 1 else 0
        return forward
    }

    /** Frame di soli zeri digitali di fila adesso abbastanza da dire "silenziato". */
    @get:Synchronized
    val zerosBlocked: Boolean get() = zeroRun >= zeroRunFrames

    @Synchronized
    fun evaluate(s: Snapshot): Decision {
        val now = clock()
        val d = decide(s, now).let { if (it.health == Health.BLOCKED) it else it.copy(modelPlaying = playbackRecent()) }
        forward = d.forwardMic
        if (d.action == Action.REAPPLY) reapplies.addLast(now)
        if (d.action == Action.FALLBACK_SPEAKER) {
            fallbackApplied = true
            if (d.health == Health.LOST) lostOnSpeaker = true
        }
        return d
    }

    private fun decide(s: Snapshot, now: Long): Decision {
        // Off-target della registrazione: si conta da quando si vede, anche se poi decide altro
        // Dopo la rotta persa il microfono del telefono è quello voluto
        val offTarget = wantSco && !lostOnSpeaker && s.captureOnTarget == false
        if (!offTarget) offTargetSince = null else if (offTargetSince == null) offTargetSince = now

        val playing = playbackRecent()
        if (s.clientSilenced || zeroRun >= zeroRunFrames) {
            // Zeri (o microfono del telefono silenziato): all'hub va silenzio in ogni caso
            val cause = if (s.clientSilenced) Cause.SILENCED else Cause.ZEROS
            return Decision(Health.BLOCKED, Action.NONE, forwardMic = !offTarget, cause = cause, modelPlaying = playing)
        }
        if (s.mode != MODE_NORMAL && s.mode != MODE_IN_COMMUNICATION) {
            // Chiamata, squillo o redirect di un'altra app: il microfono non è nostro
            return Decision(Health.OTHER_APP, Action.NONE, forwardMic = !offTarget)
        }
        if (lostOnSpeaker) return Decision(Health.LOST, Action.NONE, forwardMic = true)
        if (wantSco && !s.targetAvailable) {
            val act = if (fallbackApplied) Action.NONE else Action.FALLBACK_SPEAKER
            return Decision(Health.NO_TARGET, act, forwardMic = true)
        }
        val routeLost = s.mode != MODE_IN_COMMUNICATION || !s.commOnTarget
        val offTooLong = offTarget && now - (offTargetSince ?: now) >= offTargetGraceMs
        val settling = now - enteredAt < enterGraceMs
        if (!settling && (routeLost || offTooLong)) {
            return if (canReapply(now)) {
                // Lo SCO è tornato dopo il ripiego: dal prossimo NO_TARGET il ripiego si rifà
                fallbackApplied = false
                Decision(Health.REROUTING, Action.REAPPLY, forwardMic = !offTarget)
            } else if (budgetLeft(now)) {
                Decision(Health.REROUTING, Action.NONE, forwardMic = !offTarget)
            } else {
                // Rotta persa con lo SCO presente: vivavoce e microfono del telefono, non silenzio
                Decision(Health.LOST, Action.FALLBACK_SPEAKER, forwardMic = true)
            }
        }
        if (offTarget || routeLost) return Decision(Health.REROUTING, Action.NONE, forwardMic = !offTarget)
        return Decision(Health.OK, Action.NONE, forwardMic = true)
    }

    private fun prune(now: Long) {
        while (reapplies.isNotEmpty() && now - reapplies.first() >= windowMs) reapplies.removeFirst()
    }

    private fun budgetLeft(now: Long): Boolean {
        prune(now)
        return reapplies.size < maxReapplies
    }

    private fun canReapply(now: Long): Boolean {
        if (!budgetLeft(now)) return false
        val last = reapplies.lastOrNull() ?: return true
        return now - last >= minGapMs
    }

    companion object {
        /** Valori di AudioManager.MODE_*, ripetuti qui per restare senza Android. */
        const val MODE_NORMAL = 0
        const val MODE_IN_COMMUNICATION = 3

        const val MIN_GAP_MS = 2_000L
        const val MAX_REAPPLIES = 4
        const val WINDOW_MS = 60_000L
        /** Registrazione sul microfono del telefono con la rotta SCO a posto: Android di solito la sposta da solo. */
        const val OFF_TARGET_GRACE_MS = 1_500L
        /**
         * 3 s di zeri digitali (frame da 20 ms) senza voce del modello. Con AGC e NS una stanza
         * silenziosa non li dà mai (T5, T6: zero frame a zero); 1 s (0.6.6) scattava per l'AEC
         * mentre parlava Gemini (DIAGNOSI-066.md sezione 4).
         */
        const val ZERO_RUN_FRAMES = 150
        /** Dopo l'ultima voce del modello gli zeri non contano ancora per tanto (coda dell'AudioTrack, AEC). */
        const val PLAYBACK_MARGIN_MS = 1_000L
        /**
         * Un [Health.BLOCKED] da zeri va sulla lente solo se dura tanto; uno da
         * [Snapshot.clientSilenced] subito ([alertDelayMs]).
         */
        const val BLOCKED_ALERT_DELAY_MS = 2_500L
        /** Dopo l'ingresso: la rotta SCO arriva in 641-731 ms nelle misure, con margine. */
        const val ENTER_GRACE_MS = 3_000L

        /**
         * true = [d] va riportato rispetto all'ultimo stato riportato ([prev], con [prevCause]):
         * cambia lo stato, oppure resta [Health.BLOCKED] con un'altra causa (zeri che diventano
         * silenziamento di Android: l'avviso non aspetta più, e il diario lo vede).
         */
        fun isChange(prev: Health, prevCause: Cause?, d: Decision): Boolean =
            d.health != prev || (d.health == Health.BLOCKED && d.cause != prevCause)

        /** Attesa prima dell'avviso sulla lente per un [Health.BLOCKED] con questa causa. */
        fun alertDelayMs(cause: Cause?): Long = if (cause == Cause.ZEROS) BLOCKED_ALERT_DELAY_MS else 0L

        /** true se il frame PCM int16 è fatto solo di zeri digitali. */
        fun allZero(frame: ByteArray): Boolean {
            for (b in frame) if (b.toInt() != 0) return false
            return true
        }
    }
}
