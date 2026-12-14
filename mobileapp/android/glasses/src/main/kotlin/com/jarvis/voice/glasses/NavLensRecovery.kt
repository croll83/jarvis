package com.jarvis.voice.glasses

/*
 * Ripresa della lente durante la navigazione (DESIGN-navigazione.md, sezione 2, regola comune).
 * INTERFACCIA FISSATA. Logica pura, test JVM.
 *
 * La navigazione non si ferma mai per una cosa successa sugli occhiali: se la sessione DAT cade, la
 * lente è "da riaprire" e questa regola dice quando. Sostituisce, a navigazione attiva, la finestra
 * di riaggancio di 90 s (`RECONNECT_WINDOW_MS`) e i tentativi ogni 3 s del pilota (`FAILED_RETRY_MS`).
 */

/** Perché la lente è caduta. */
enum class LensLossCause {
    /** `SESSION_ENDED_BY_DEVICE` con occhiali chiusi o tolti (piega, DOFFED). */
    DEVICE,
    /** Chiusa da chi indossa (gesto di uscita, Meta AI): lente nascosta fino alla prossima finestra. */
    WEARER,
    /** Un'altra app o funzione ha preso la sessione (`STOPPED`): navigatore Meta, Companion. */
    OTHER_SESSION,
    /** Errore della sessione o del collegamento. */
    ERROR,
    /**
     * Solo la lente spenta da fuori (Display STOPPED) con la sessione ancora avviata: la sessione
     * resta (fotocamera pronta, comandi), si toglie e si riaggiunge solo il Display. Conta per la
     * contesa come un'altra sessione.
     */
    DISPLAY,
}

/** Perché non si riapre adesso. */
enum class LensBlock {
    /** Occhiali piegati. */
    FOLDED,
    /** Occhiali tolti (DOFFED). */
    DOFFED,
    /** Collegamento Bluetooth non CONNECTED. */
    DISCONNECTED,
    /** Squillo, chiamata, o IN_COMMUNICATION di un'altra app (nessuna live o HFP nostro). */
    PHONE_CALL,
    /** Segnale "Hey Meta" recente (`HeyMeta.inVoiceGrace`). */
    HEY_META,
    /** Trasferimento di una foto in corso (`capturePhoto`): gli invii arriverebbero a raffica dopo. */
    CAPTURE,
}

/** Stato del mondo a un istante, per decidere. Tempi in `SystemClock.elapsedRealtime()`. */
data class NavRecoveryInput(
    val nowMs: Long,
    /** Navigazione attiva. Spenta = [NavRecoveryAction.None]. */
    val navActive: Boolean,
    /** Lente pronta (sessione READY): niente da riprendere. */
    val lensUp: Boolean,
    /** La navigazione vuole la lente adesso (decisione dell'arbitro non vuota). */
    val wanted: Boolean,
    val glassesOpen: Boolean,
    val donned: Boolean,
    val linkConnected: Boolean,
    /** Mode audio RINGTONE o IN_CALL, oppure IN_COMMUNICATION senza live o HFP nostri. */
    val phoneCall: Boolean,
    val heyMetaGrace: Boolean,
    val capturing: Boolean,
    /** Finestra di manovra aperta (dall'arbitro): attesa breve. */
    val maneuverWindow: Boolean,
)

/** Cosa fare della lente. */
sealed interface NavRecoveryAction {
    /** Niente: lente su, nessuna navigazione, o la navigazione non vuole la lente adesso. */
    data object None : NavRecoveryAction

    /** Non riaprire finché dura [reason]. */
    data class Blocked(val reason: LensBlock) : NavRecoveryAction

    /** Riaprire non prima di [atMs] (2 s dentro la finestra di manovra, 8 s fuori). */
    data class WaitUntil(val atMs: Long) : NavRecoveryAction

    /** Riaprire adesso. */
    data object Reopen : NavRecoveryAction

    /**
     * Lente contesa: due riaperture richiuse entro 10 s. Si smette fino a [untilMs] (60 s) o alla
     * prossima finestra di manovra; la notifica offre "Riprendi lente".
     */
    data class Contested(val untilMs: Long) : NavRecoveryAction

    /** Nascosta fino alla prossima finestra di manovra (doppio tocco, chiusura di chi indossa). */
    data object HiddenUntilWindow : NavRecoveryAction
}

/**
 * La regola. Implementazione: [DefaultNavLensRecovery]. Con stato (ultime cadute, contesa):
 * un'istanza per GlassesLink, chiamata da un solo thread.
 */
interface NavLensRecovery {

    /** La lente è caduta per [cause] mentre la navigazione era attiva. */
    fun onLensLost(nowMs: Long, cause: LensLossCause)

    /** La lente è tornata su (primo `sendContent` riuscito dopo una riapertura). */
    fun onLensShown(nowMs: Long)

    /** "Riprendi lente" (notifica, Web App, tocco): via contesa e nascosta, si riapre subito se si può. */
    fun onResumeRequested(nowMs: Long)

    /** Doppio tocco a navigazione attiva: lente nascosta fino alla prossima finestra di manovra. */
    fun onHideRequested(nowMs: Long)

    /** Cosa fare adesso. Da chiamare a ogni sveglia del pilota della lente. */
    fun next(input: NavRecoveryInput): NavRecoveryAction

    /** Dimentica tutto (fine navigazione). */
    fun reset()
}
