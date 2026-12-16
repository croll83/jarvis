package com.jarvis.voice.glasses

/**
 * Cosa fare della sessione DAT a ogni sveglia del pilota della lente, dato lo stato della
 * sessione. Solo la decisione (testabile in JVM): aprire, togliere il display o chiudere tocca a
 * chi la usa ([GlassesSession]).
 */
object LensPolicy {

    /** C'è una card da mostrare. */
    enum class OnAction {
        /** Aprire (sessione e lente, o solo la lente) prima di mostrare. */
        OPEN,
        /** Niente da aprire: lente pronta, oppure apertura, pausa o riaggancio in corso. */
        KEEP,
    }

    /** Non c'è niente da mostrare. */
    enum class OffAction {
        /** Niente: sessione già chiusa, oppure un'apertura in corso decide quando finisce. */
        NONE,
        /** Togliere solo la capability Display: la sessione serve ancora (fotocamera). */
        RELEASE_DISPLAY,
        /** Chiudere tutta la sessione: gli occhiali tornano a Meta AI. */
        CLOSE,
    }

    /**
     * Card da mostrare con la sessione in [status]. FAILED si riapre come CLOSED, ma solo se
     * [retryFailed] (card nuova e pausa minima passata), altrimenti a ogni cambio di stato si
     * riproverebbe di continuo con gli occhiali spenti o piegati.
     */
    fun whenOn(status: GlassesSession.Status, retryFailed: Boolean): OnAction = when (status) {
        GlassesSession.Status.CLOSED, GlassesSession.Status.LENS_OFF -> OnAction.OPEN
        GlassesSession.Status.FAILED -> if (retryFailed) OnAction.OPEN else OnAction.KEEP
        else -> OnAction.KEEP
    }

    /**
     * Niente da mostrare con la sessione in [status]; [busy] = turno o live in corso,
     * [keepSession] = una capability diversa dalla lente usa la sessione (oggi solo la fotocamera
     * degli occhiali tenuta calda per "guarda"; l'HFP è Bluetooth classico e non la usa). Senza, la
     * sessione si chiude anche a turno o live in corso: tenerla aperta toglierebbe il touchpad a
     * Meta AI, e riaprirla costa 0,8-0,9 s (fase 0, primo addDisplay circa 650 ms).
     * Una sessione FAILED si chiude sempre: potrebbe avere ancora una lente in partenza.
     * Anche una sessione in pausa (tap singolo a lente spenta) si chiude: la pausa tiene muto il
     * microfono della live solo finché la sessione resta aperta per altro (fotocamera), decisione
     * del 12/12 sul punto (a)9 di DAT-FASE0.md.
     *
     * [navActive] = navigazione attiva (DESIGN-navigazione.md 1.5): niente da mostrare vuol dire
     * "solo vicino alle manovre" tra una manovra e l'altra, oppure lente nascosta, e la sessione si
     * chiude come a riposo (gli occhiali tornano a Meta AI). Con la fotocamera calda la navigazione
     * tiene la sessione come un turno (solo il Display tolto). Una sessione RECONNECTING non si
     * tocca: con la navigazione è la verifica di chi l'ha chiusa (GlassesSession), che finisce in
     * NavLensRecovery.
     */
    fun whenOff(
        status: GlassesSession.Status,
        busy: Boolean,
        keepSession: Boolean,
        navActive: Boolean = false,
    ): OffAction = when (status) {
        GlassesSession.Status.CLOSED -> OffAction.NONE
        GlassesSession.Status.OPENING, GlassesSession.Status.WAITING_DEVICE -> OffAction.NONE
        GlassesSession.Status.FAILED -> OffAction.CLOSE
        GlassesSession.Status.RECONNECTING -> if (navActive) OffAction.NONE else offAction(busy, keepSession)
        else -> offAction(busy || navActive, keepSession)
    }

    /** Sulla lente va solo la card nera della navigazione (fra due manovre, dopo l'arrivo). */
    enum class DarkAction {
        /** La sessione resta com'è: nera (READY) o in un passaggio che finisce da solo. */
        KEEP,
        /** La lente è già spenta: mai aprire una sessione per il nero, semmai [whenOff]. */
        OFF,
    }

    /**
     * Card nera con la sessione in [status]. Una sessione finita durante il nero non si riapre: la
     * lente è già come deve essere, la riapre la mappa alla prossima manovra. Con la sola lente persa
     * (LENS_OFF) o un errore la sessione si lascia ([OFF], poi [whenOff]). Una pausa di sistema si
     * aspetta al più [DARK_PAUSED_MAX_MS] ([pausedMs] = da quanto dura): una sessione rimasta in
     * pausa terrebbe la mappa fuori dalla manovra dopo.
     */
    fun whenDark(status: GlassesSession.Status, pausedMs: Long = 0L): DarkAction = when (status) {
        GlassesSession.Status.READY, GlassesSession.Status.OPENING, GlassesSession.Status.WAITING_DEVICE,
        GlassesSession.Status.RECONNECTING -> DarkAction.KEEP
        GlassesSession.Status.PAUSED -> if (pausedMs < DARK_PAUSED_MAX_MS) DarkAction.KEEP else DarkAction.OFF
        GlassesSession.Status.CLOSED, GlassesSession.Status.LENS_OFF, GlassesSession.Status.FAILED -> DarkAction.OFF
    }

    /**
     * Card da mostrare (mappa, contenuto, conferma) con la sessione in pausa da [pausedMs], iniziata
     * con la lente nera ([pausedInDark]): true = riaprire (`GlassesSession.open` prima prova `resume()`).
     * Senza, la pausa ereditata dal nero terrebbe la mappa fuori dalla manovra; prima del nero a
     * qualunque distanza non poteva succedere, perché fra le manovre la sessione era chiusa. Le altre
     * pause si aspettano come sempre.
     */
    fun resumePaused(status: GlassesSession.Status, pausedInDark: Boolean, pausedMs: Long): Boolean =
        status == GlassesSession.Status.PAUSED && pausedInDark && pausedMs >= DARK_PAUSED_RESUME_MS

    /** Sessione in pausa con la lente nera: oltre tanto si chiude. */
    const val DARK_PAUSED_MAX_MS = 15_000L
    /** Pausa iniziata col nero e qualcosa da mostrare: tanto per leggere una notifica, poi si riprende la lente. */
    const val DARK_PAUSED_RESUME_MS = 5_000L

    private fun offAction(busy: Boolean, keepSession: Boolean): OffAction =
        if (busy && keepSession) OffAction.RELEASE_DISPLAY else OffAction.CLOSE
}
