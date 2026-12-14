package com.jarvis.voice.mobile.glasses

import kotlinx.coroutines.CompletableDeferred

/** Esito di un avvio a voce ("Hey Meta, apri Jarvis"). */
sealed interface VoiceOutcome {
    /** Turno o live partiti adesso. */
    data class Started(val mode: GlassesLink.Mode) : VoiceOutcome

    /** C'era già un turno o una live degli occhiali: restano come sono (niente tap, niente stop). */
    data class AlreadyActive(val live: Boolean) : VoiceOutcome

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
 * primo dei due avvia, l'altro si aggancia allo stesso tentativo ([VoiceAttempts]).
 *
 * Il microfono: da Android 14 un foreground service `microphone` nasce o si riarma solo con
 * un'activity visibile (o dal tocco di una notifica). L'intent di Meta AI porta su MainActivity,
 * che a telefono bloccato si mostra sopra la schermata di blocco (come BirdSpotter): il suo
 * onResume avvia o riarma il service. Un LaunchApp senza intent (app già aperta, o Meta AI che
 * non apre l'activity) aspetta [INTENT_GRACE_MS] l'intent, poi apre WakeActivity come il
 * telecomando (serve "Mostra sopra altre app"); senza, la notifica "premi Live".
 */
object VoiceStartPolicy {
    /** LaunchApp senza intent: tanto si aspetta l'activity di Meta AI prima di aprire WakeActivity. */
    const val INTENT_GRACE_MS = 1_500L

    /** Attesa massima del service col microfono, dall'inizio del tentativo. */
    const val DEADLINE_MS = 6_000L

    /** Rete di sicurezza: oltre, il tentativo è fallito comunque (TIMEOUT). */
    const val HARD_TIMEOUT_MS = 7_000L

    /** Attesa massima dell'esito per rispondere a un LaunchApp, dal suo arrivo. */
    const val ANSWER_TIMEOUT_MS = 8_000L

    /** Intent e LaunchApp più vicini di così sono lo stesso "Hey Meta". */
    const val JOIN_WINDOW_MS = 15_000L

    /** Passo del controllo mentre si aspetta il microfono. */
    const val POLL_MS = 100L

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
    )

    sealed interface Step {
        data class Done(val outcome: VoiceOutcome) : Step
        /** Service pronto: turno o live adesso. */
        data object StartNow : Step
        /** Si aspetta il service col microfono (dall'activity di Meta AI o da WakeActivity). */
        data object Wait : Step
        /** Si apre WakeActivity (una volta per tentativo). */
        data object Wake : Step
        /** Niente microfono possibile: notifica "premi Parla/Live" ed esito fallito. */
        data object AskTap : Step
    }

    fun decide(f: Facts, mode: GlassesLink.Mode): Step = when {
        !f.micPermission -> Step.Done(VoiceOutcome.Failed(VoiceOutcome.Why.NO_MIC_PERMISSION, mode))
        // Un secondo "Hey Meta" non chiude e non riavvia: la live o il turno restano
        f.busy -> Step.Done(VoiceOutcome.AlreadyActive(f.live))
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
            VoiceReply(true, if (o.mode == GlassesLink.Mode.LIVE) "Jarvis Live in ascolto" else "Jarvis ti ascolta")
        is VoiceOutcome.AlreadyActive ->
            VoiceReply(true, if (o.live) "Jarvis Live è già attivo" else "Jarvis è già attivo")
        is VoiceOutcome.Failed -> VoiceReply(
            false,
            when (o.why) {
                VoiceOutcome.Why.NO_MIC_PERMISSION -> "Jarvis non ha il permesso del microfono"
                VoiceOutcome.Why.TAP_NEEDED ->
                    if (o.mode == GlassesLink.Mode.LIVE) "Premi Live nella notifica sul telefono"
                    else "Premi Parla nella notifica sul telefono"
                VoiceOutcome.Why.NO_MIC -> "Il telefono non ha dato il microfono a Jarvis"
                VoiceOutcome.Why.START_FAILED -> "Jarvis non è riuscito a partire"
                VoiceOutcome.Why.TIMEOUT -> "Jarvis non è partito in tempo"
            },
        )
    }
}

/**
 * Tentativi di avvio a voce: aggancia intent e LaunchApp dello stesso "Hey Meta". Un segnale si
 * aggancia all'ultimo tentativo se è entro [windowMs] e non ha ancora un segnale del suo tipo;
 * altrimenti apre un tentativo nuovo (un secondo "Hey Meta" è un tentativo nuovo, che troverà
 * la live in corso). Sincronizzata: l'intent arriva dal thread principale, il LaunchApp da un
 * thread del DAT.
 */
class VoiceAttempts(private val windowMs: Long, private val clock: () -> Long) {

    class Attempt(val id: Int, val startedAt: Long) {
        @Volatile var intentSeen = false
            internal set
        @Volatile var invocationSeen = false
            internal set
        /** Esito, completato una volta sola da [VoiceAttempts.finish]. */
        val result = CompletableDeferred<VoiceOutcome>()
    }

    /** [isNew] = tocca a chi lo riceve avviarlo. */
    data class Join(val attempt: Attempt, val isNew: Boolean)

    private var last: Attempt? = null
    private var nextId = 1

    @Synchronized
    fun onIntent(): Join = join(intent = true)

    @Synchronized
    fun onInvocation(): Join = join(intent = false)

    private fun join(intent: Boolean): Join {
        val now = clock()
        val a = last
        if (a != null && now - a.startedAt < windowMs && !(if (intent) a.intentSeen else a.invocationSeen)) {
            if (intent) a.intentSeen = true else a.invocationSeen = true
            return Join(a, isNew = false)
        }
        val n = Attempt(nextId++, now)
        if (intent) n.intentSeen = true else n.invocationSeen = true
        last = n
        return Join(n, isNew = true)
    }

    /** Esito del tentativo; false = già deciso prima (resta il primo). */
    fun finish(a: Attempt, outcome: VoiceOutcome): Boolean = a.result.complete(outcome)
}
