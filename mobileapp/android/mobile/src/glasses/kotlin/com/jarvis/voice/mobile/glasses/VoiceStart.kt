package com.jarvis.voice.mobile.glasses

import kotlinx.coroutines.CompletableDeferred

/** Esito di un avvio a voce ("Hey Meta, apri Jarvis"). */
sealed interface VoiceOutcome {
    /** Turno o live avviati adesso (chiamati `ask()` o `requestLive()`). */
    data class Started(val mode: GlassesLink.Mode) : VoiceOutcome

    /** C'era già un turno o una live degli occhiali: restano come sono (niente tap, niente stop). */
    data class AlreadyActive(val live: Boolean) : VoiceOutcome

    /**
     * Navigazione attiva con la mappa nascosta (chiusa col medio, pinch, "Solo voce"): la mappa
     * torna sulla lente, niente live. Un secondo "Hey Meta" con la mappa visibile avvia la live.
     */
    data object NavMapShown : VoiceOutcome

    /** Non partito: [why] dice perché (nel log e nella risposta a Meta AI). */
    data class Failed(val why: Why, val mode: GlassesLink.Mode) : VoiceOutcome

    enum class Why {
        /** RECORD_AUDIO mai concesso a Jarvis. */
        NO_MIC_PERMISSION,
        /** Android non ha dato il microfono: mostrata la notifica "premi Parla/Live". */
        TAP_NEEDED,
        /** Android non ha dato il microfono e le notifiche sono spente. */
        NO_MIC,
        /** GlassesLink.start ha rifiutato (service sparito nel frattempo). */
        START_FAILED,
        /**
         * Solo l'intent, nessun LaunchApp sul canale entro [VoiceStartPolicy.LAUNCH_WAIT_MS], con
         * il canale in ascolto o il telefono bloccato: non si avvia niente (l'intent si può
         * falsificare). Nessuna risposta: non c'è un LaunchApp a cui darla.
         */
        NO_LAUNCH,
        /** Nessun esito entro il tempo massimo (rete di sicurezza). */
        TIMEOUT,
    }
}

/** Risposta a Meta AI: sendSuccess o sendFailure con un testo breve. */
data class VoiceReply(val success: Boolean, val text: String)

/**
 * Come si avvia Jarvis da "Hey Meta, apri Jarvis". Solo logica, per la JVM; l'esecuzione è in
 * [HeyMeta].
 *
 * Due segnali per ogni "Hey Meta" (vedi GlassesVoice): l'intent con cui Meta AI apre l'app
 * (MainActivity, l'activity del launcher) e il LaunchApp sul canale, che porta la risposta. Il
 * primo dei due apre un tentativo, l'altro si aggancia ([VoiceAttempts]).
 *
 * Chi avvia: il LaunchApp, che arriva dal canale verso gli occhiali e non si può falsificare.
 * L'intent (basta l'extra `source`, qualunque app lo può mettere) da solo prepara soltanto:
 * MainActivity in primo piano, anche sopra la schermata di blocco con una copertura nera, e il
 * service col microfono. Avvia da solo solo a telefono sbloccato e col canale non in ascolto
 * (avvio a freddo con il canale ancora da aprire), dopo [INTENT_ONLY_WAIT_MS].
 *
 * Il microfono: da Android 14 un foreground service `microphone` nasce o si riarma solo con
 * un'activity visibile (o dal tocco di una notifica). L'intent di Meta AI porta su MainActivity,
 * che a telefono bloccato si mostra sopra la schermata di blocco (come BirdSpotter): il suo
 * onResume avvia o riarma il service. Un LaunchApp senza intent (app già aperta, o Meta AI che
 * non apre l'activity) aspetta [INTENT_GRACE_MS] l'intent, poi apre WakeActivity come il
 * telecomando (serve "Mostra sopra altre app"); senza, la notifica "premi Live".
 *
 * La risposta a Meta AI parte appena la decisione è presa (avvio, "già attivo", fallimento), PRIMA
 * di `GlassesLink.start`: Meta AI tiene gli occhiali finché non risponde (BirdSpotter risponde
 * all'arrivo) e una sessione DAT aperta nel frattempo può essere chiusa. Se la decisione tarda
 * (si aspetta il microfono), dopo [ANSWER_DEADLINE_MS] parte comunque un successo "si sta
 * avviando" ([pendingReply]); un fallimento successivo lo dice la notifica sul telefono.
 */
object VoiceStartPolicy {
    /** LaunchApp senza intent: tanto si aspetta l'activity di Meta AI prima di aprire WakeActivity. */
    const val INTENT_GRACE_MS = 1_500L

    /** Solo l'intent, telefono sbloccato e canale non in ascolto: tanto si aspetta il LaunchApp. */
    const val INTENT_ONLY_WAIT_MS = 2_000L

    /** Attesa massima del service col microfono, dall'inizio del tentativo. */
    const val DEADLINE_MS = 6_000L

    /** Solo l'intent: attesa massima del LaunchApp (a freddo il canale si apre dopo l'activity). */
    const val LAUNCH_WAIT_MS = 10_000L

    /** Rete di sicurezza: oltre, il tentativo è fallito comunque (TIMEOUT). */
    const val HARD_TIMEOUT_MS = 12_000L

    /** Risposta a un LaunchApp al più tanto dopo il suo arrivo (con [pendingReply] se non c'è un esito). */
    const val ANSWER_DEADLINE_MS = 2_500L

    /** Decisa la partenza, tanto si aspetta che la risposta parta prima di `GlassesLink.start`. */
    const val ANSWER_FIRST_MS = 500L

    /** Intent e LaunchApp più vicini di così sono lo stesso "Hey Meta". */
    const val JOIN_WINDOW_MS = 15_000L

    /** Passo del controllo mentre si aspetta il microfono. */
    const val POLL_MS = 100L

    /**
     * Dopo un "Hey Meta" la sessione DAT chiusa dagli occhiali (Meta AI che prende la lente) non
     * chiude la live: si riaggancia. Vale da ogni segnale fino a tanto dopo, e dalla risposta fino
     * a [VOICE_GRACE_AFTER_ANSWER_MS] dopo.
     */
    const val VOICE_GRACE_MS = 6_000L
    const val VOICE_GRACE_AFTER_ANSWER_MS = 4_000L

    data class Facts(
        /** Millisecondi dall'inizio del tentativo. */
        val elapsedMs: Long,
        val micPermission: Boolean,
        /** Turno o live degli occhiali in corso. */
        val busy: Boolean,
        val live: Boolean,
        /** Foreground service vivo e col tipo microphone. */
        val ready: Boolean,
        /** L'intent di Meta AI è arrivato (MainActivity sta prendendo il microfono). */
        val intentSeen: Boolean,
        /** WakeActivity già provata in questo tentativo. */
        val wakeTried: Boolean,
        /** "Mostra sopra altre app": WakeActivity si può aprire da background. */
        val canDrawOverlays: Boolean,
        /** Il LaunchApp è arrivato: solo lui autorizza l'avvio. */
        val launchSeen: Boolean = true,
        /** Intent arrivato a telefono sbloccato. */
        val intentUnlocked: Boolean = false,
        /** Canale delle invocazioni in ascolto adesso. */
        val channelListening: Boolean = true,
        /**
         * Navigazione attiva, nessun turno né live, mappa nascosta per scelta (GlassesLink.navMapHidden:
         * nascosta, "Solo voce", contesa, fuori dalle manovre con "solo vicino alle manovre"), letto
         * una volta al primo segnale: "Hey Meta, avvia Jarvis" riporta la mappa.
         */
        val navMapHidden: Boolean = false,
    )

    sealed interface Step {
        data class Done(val outcome: VoiceOutcome) : Step
        /** Service pronto: turno o live adesso. */
        data object StartNow : Step
        /** Si aspetta (il LaunchApp, o il service col microfono dall'activity o da WakeActivity). */
        data object Wait : Step
        /** Si apre WakeActivity (una volta per tentativo). */
        data object Wake : Step
        /** Niente microfono possibile: notifica "premi Parla/Live" ed esito fallito. */
        data object AskTap : Step
        /**
         * Navigazione con la mappa nascosta: la mappa torna sulla lente (GlassesLink.showNavMap),
         * dopo la risposta a Meta AI. Non serve il microfono.
         */
        data object ShowMap : Step
    }

    /** Solo l'intent può avviare: telefono sbloccato, canale non in ascolto, attesa passata. */
    fun intentAloneMayStart(f: Facts): Boolean =
        f.intentSeen && f.intentUnlocked && !f.channelListening && f.elapsedMs >= INTENT_ONLY_WAIT_MS

    fun decide(f: Facts, mode: GlassesLink.Mode): Step = when {
        // Mappa nascosta: torna la mappa, senza microfono (DESIGN-navigazione.md, sezione 9). Solo
        // col LaunchApp (o l'intent da solo, alle sue condizioni): l'intent si può falsificare.
        f.navMapHidden && !f.busy ->
            if (f.launchSeen || intentAloneMayStart(f)) Step.ShowMap
            else if (f.elapsedMs >= LAUNCH_WAIT_MS) Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_LAUNCH, mode))
            else Step.Wait
        !f.micPermission -> Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_MIC_PERMISSION, mode))
        // Un secondo "Hey Meta" non chiude e non riavvia: la live o il turno restano
        f.busy -> Step.Done(VoiceOutcome.AlreadyActive(f.live))
        !f.launchSeen && !intentAloneMayStart(f) ->
            if (f.elapsedMs >= LAUNCH_WAIT_MS) Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_LAUNCH, mode))
            else Step.Wait
        f.ready -> Step.StartNow
        f.elapsedMs >= DEADLINE_MS -> Step.AskTap
        f.intentSeen || f.wakeTried -> Step.Wait
        f.elapsedMs < INTENT_GRACE_MS -> Step.Wait
        f.canDrawOverlays -> Step.Wake
        else -> Step.AskTap
    }

    /** Testo breve per Meta AI (se lo pronunci non è documentato: frasi corte e chiare). */
    fun reply(o: VoiceOutcome): VoiceReply = when (o) {
        is VoiceOutcome.Started ->
            VoiceReply(true, if (o.mode == GlassesLink.Mode.LIVE) "Jarvis Live si avvia" else "Jarvis ti ascolta")
        is VoiceOutcome.AlreadyActive ->
            VoiceReply(true, if (o.live) "Jarvis Live è già attivo" else "Jarvis è già attivo")
        VoiceOutcome.NavMapShown -> VoiceReply(true, NAV_MAP_REPLY)
        is VoiceOutcome.Failed -> VoiceReply(
            false,
            when (o.why) {
                VoiceOutcome.Why.NO_MIC_PERMISSION -> "Jarvis non ha il permesso del microfono"
                VoiceOutcome.Why.TAP_NEEDED ->
                    if (o.mode == GlassesLink.Mode.LIVE) "Premi Live nella notifica sul telefono"
                    else "Premi Parla nella notifica sul telefono"
                VoiceOutcome.Why.NO_MIC -> "Il telefono non ha dato il microfono a Jarvis"
                VoiceOutcome.Why.START_FAILED -> "Jarvis non è riuscito a partire"
                VoiceOutcome.Why.NO_LAUNCH -> "Jarvis non ha ricevuto la richiesta"
                VoiceOutcome.Why.TIMEOUT -> "Jarvis non è partito in tempo"
            },
        )
    }

    /**
     * Risposta di riserva a [ANSWER_DEADLINE_MS] senza esito (si aspetta ancora il microfono):
     * successo, perché il tentativo continua e un fallimento lo mostra la notifica sul telefono.
     */
    fun pendingReply(): VoiceReply = VoiceReply(true, "Jarvis si sta avviando sul telefono")

    /** Risposta a Meta AI quando torna la mappa. */
    const val NAV_MAP_REPLY = "Mappa sulla lente"
}

/**
 * Tentativi di avvio a voce: aggancia intent e LaunchApp dello stesso "Hey Meta". Un segnale si
 * aggancia all'ultimo tentativo se è entro [windowMs] e non ha ancora un segnale del suo tipo;
 * in più un intent non si aggancia a un tentativo già concluso (non lo preparerebbe: niente
 * activity sopra la schermata di blocco né microfono), e un LaunchApp non si aggancia a un
 * tentativo chiuso per [VoiceOutcome.Why.NO_LAUNCH] (era proprio lui che mancava). Altrimenti
 * apre un tentativo nuovo (un secondo "Hey Meta" è un tentativo nuovo, che troverà la live in
 * corso). Sincronizzata: l'intent arriva dal thread principale, il LaunchApp da un thread del DAT.
 */
class VoiceAttempts(private val windowMs: Long, private val clock: () -> Long) {

    class Attempt(val id: Int, val startedAt: Long) {
        @Volatile var intentSeen = false
            internal set
        @Volatile var invocationSeen = false
            internal set
        /** Intent arrivato a telefono sbloccato (vedi [VoiceStartPolicy.intentAloneMayStart]). */
        @Volatile var intentUnlocked = false
            internal set
        /**
         * Esito deciso, completato una volta sola da [VoiceAttempts.finish]: per [VoiceOutcome.Started]
         * PRIMA di `GlassesLink.start`, così la risposta a Meta AI parte prima della sessione DAT.
         */
        val result = CompletableDeferred<VoiceOutcome>()
        /** Risposta al LaunchApp partita (la partenza la aspetta al più [VoiceStartPolicy.ANSWER_FIRST_MS]). */
        val answered = CompletableDeferred<Unit>()
    }

    /** [isNew] = tocca a chi lo riceve avviarlo. */
    data class Join(val attempt: Attempt, val isNew: Boolean)

    private var last: Attempt? = null
    private var nextId = 1

    @Synchronized
    fun onIntent(unlocked: Boolean = false): Join {
        val j = join(intent = true)
        if (unlocked) j.attempt.intentUnlocked = true
        return j
    }

    @Synchronized
    fun onInvocation(): Join = join(intent = false)

    private fun join(intent: Boolean): Join {
        val now = clock()
        val a = last
        if (a != null && now - a.startedAt < windowMs && joinable(a, intent)) {
            if (intent) a.intentSeen = true else a.invocationSeen = true
            return Join(a, isNew = false)
        }
        val n = Attempt(nextId++, now)
        if (intent) n.intentSeen = true else n.invocationSeen = true
        last = n
        return Join(n, isNew = true)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun joinable(a: Attempt, intent: Boolean): Boolean {
        if (intent) return !a.intentSeen && !a.result.isCompleted
        if (a.invocationSeen) return false
        if (!a.result.isCompleted) return true
        val o = a.result.getCompleted()
        return !(o is VoiceOutcome.Failed && o.why == VoiceOutcome.Why.NO_LAUNCH)
    }

    /** Esito del tentativo; false = già deciso prima (resta il primo). */
    fun finish(a: Attempt, outcome: VoiceOutcome): Boolean = a.result.complete(outcome)
}
