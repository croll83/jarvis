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
        /** Togliere solo la capability Display: la sessione serve ancora (fotocamera, HFP). */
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
     * [keepSession] = una capability diversa dalla lente usa la sessione (fotocamera degli
     * occhiali, audio HFP, comandi Inputs attivi durante una live). Senza, la sessione si chiude
     * anche a turno in corso: tenerla aperta toglierebbe solo il touchpad a Meta AI, e riaprirla
     * costa circa 190 ms (fase 0).
     * Una sessione FAILED si chiude sempre: potrebbe avere ancora una lente in partenza.
     * [holdPaused] = una sessione in pausa (tap singolo) non si chiude finché il turno o la live
     * sono in corso: la pausa tiene muto il microfono della live e si toglie con un altro tap.
     */
    fun whenOff(
        status: GlassesSession.Status,
        busy: Boolean,
        keepSession: Boolean,
        holdPaused: Boolean = false,
    ): OffAction = when (status) {
        GlassesSession.Status.CLOSED -> OffAction.NONE
        GlassesSession.Status.OPENING, GlassesSession.Status.WAITING_DEVICE -> OffAction.NONE
        GlassesSession.Status.FAILED -> OffAction.CLOSE
        GlassesSession.Status.PAUSED -> if (busy && holdPaused) OffAction.NONE
            else if (busy && keepSession) OffAction.RELEASE_DISPLAY else OffAction.CLOSE
        else -> if (busy && keepSession) OffAction.RELEASE_DISPLAY else OffAction.CLOSE
    }
}
