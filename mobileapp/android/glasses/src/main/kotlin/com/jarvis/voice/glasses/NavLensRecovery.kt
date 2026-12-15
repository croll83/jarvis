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
    /**
     * Chiusa da chi indossa (medio-pollice della Neural Band = Back di sistema, che sugli occhiali
     * veri chiude l'app e la sessione: meta-wearables-dat-ios#349). Mai contesa: lente nascosta
     * fino alla manovra dopo (P1 del 15/12, sezione 9).
     */
    WEARER,
    /** Un'altra app o funzione ha preso la sessione (`STOPPED`): navigatore Meta, Companion. Conta per la contesa. */
    OTHER_SESSION,
    /** Errore della sessione o del collegamento. Conta per la contesa. */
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
    /**
     * Manovra corrente (NavManeuverKey lato telefono: passo più ricalcolo), null = non nota (si
     * tiene l'ultima). Nascosta e contesa finiscono anche al cambio di manovra a finestra aperta.
     */
    val maneuverKey: String? = null,
    /** Arrivati: "Sei arrivato" va sempre sulla lente, via nascosta e contesa, senza attesa. */
    val arrived: Boolean = false,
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
     * Lente contesa: due riaperture richiuse entro 10 s da un'altra sessione, dalla lente spenta da
     * fuori o da un errore (mai dalla chiusura di chi indossa). Si smette fino a [untilMs] (60 s),
     * alla prossima finestra di manovra o al cambio di manovra; la notifica offre "Riprendi lente".
     */
    data class Contested(val untilMs: Long) : NavRecoveryAction

    /**
     * Nascosta fino alla prossima manovra (pinch o tocco sulla mappa, chiusura di chi indossa):
     * nascosta fuori dalla finestra, torna quando la finestra si apre; nascosta dentro la finestra,
     * torna al passo dopo anche se la finestra non si chiude mai. Sempre all'arrivo.
     */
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

    /**
     * "Riprendi lente" (notifica, Web App) o "Hey Meta, avvia Jarvis" con la mappa nascosta: via
     * contesa e nascosta, si riapre subito se si può. [force] = per qualche secondo non vale il
     * blocco "Hey Meta" (la risposta a Meta AI è appena partita: siamo noi la richiesta).
     */
    fun onResumeRequested(nowMs: Long, force: Boolean = false)

    /** Pinch, tocco o doppio tocco sulla mappa: lente nascosta fino alla prossima manovra. */
    fun onHideRequested(nowMs: Long)

    /** Cosa fare adesso. Da chiamare a ogni sveglia del pilota della lente. */
    fun next(input: NavRecoveryInput): NavRecoveryAction

    /** Dimentica tutto (fine navigazione). */
    fun reset()
}
