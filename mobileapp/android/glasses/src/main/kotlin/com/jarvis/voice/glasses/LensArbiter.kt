package com.jarvis.voice.glasses

/*
 * Arbitro della lente con la navigazione come livello persistente (DESIGN-navigazione.md, 1.5).
 * INTERFACCIA FISSATA. Logica pura, senza Android a parte il tipo Bitmap dentro le card (test JVM
 * come LensPolicy). Al posto dell'ordine fisso di oggi in GlassesLink.currentCard() (avviso,
 * conferma, contenuto, stato) decide quale composizione va sulla lente.
 *
 * Il chiamante (GlassesLink) prepara le card di ogni livello come fa oggi e le passa tutte;
 * l'arbitro sceglie e, dove serve, compone (NAV_STRIP con il testo della live, conferma con la
 * riga di navigazione nel meta). Niente coordinate negli ingressi: solo distanze, tempi, velocità.
 */

/** Modalità della lente durante la navigazione (DESIGN 1.10). */
enum class LensNavMode {
    /** Lente sempre accesa con la mappa. */
    ALWAYS,
    /** Lente accesa solo nella finestra di manovra, ai ricalcoli, ai primi 10 s e all'arrivo. */
    MANEUVERS_ONLY,
}

/** Navigazione vista dall'arbitro. Assente ([LensArbiterInput.nav] null) = nessuna navigazione. */
data class NavLensInput(
    /** Ultimo fotogramma pieno ([LensCard.Kind.NAV], 600x600); null finché non c'è. */
    val full: LensCard?,
    /** Ultimo fotogramma della banda ([LensCard.Kind.NAV_STRIP], 600x150); null finché non c'è. */
    val strip: LensCard?,
    /** Distanza dalla manovra (`NavInfo.getDistanceToCurrentStepMeters`), null se ignota. */
    val distanceToStepM: Int?,
    /** Tempo alla manovra (`NavInfo.getTimeToCurrentStepSeconds`), null se ignoto. */
    val timeToStepS: Int?,
    /** Velocità in m/s, null se ignota. */
    val speedMps: Float?,
    /** A piedi: soglia di distanza della finestra di manovra più corta (60 m). */
    val walking: Boolean,
    /** Avvio della guida, `elapsedRealtime` (finestra dei primi 10 s). */
    val startedAtMs: Long,
    /** Ultimo ricalcolo concluso, `elapsedRealtime`; null se mai (finestra dei 10 s dopo). */
    val reroutedAtMs: Long?,
    /** Ricalcolo in corso. */
    val rerouting: Boolean,
    /** Arrivati: "Sei arrivato" vince come una manovra. */
    val arrived: Boolean,
    val mode: LensNavMode,
    /**
     * Lente nascosta fino alla prossima finestra di manovra: doppio tocco, oppure sessione chiusa da
     * chi indossa (DESIGN 2, punto 5). Fuori dalla finestra la navigazione non si mostra.
     */
    val hiddenUntilWindow: Boolean = false,
    /** Riga breve per la conferma fuori dalla finestra ("Tra 300 m a destra"). */
    val navLine: String = "",
    /**
     * Mappa chiesta adesso ("Hey Meta, avvia Jarvis" con la mappa nascosta): per un po' il livello
     * 6 vale come [LensNavMode.ALWAYS] anche in "solo vicino alle manovre".
     */
    val peek: Boolean = false,
    /**
     * Chiave della manovra corrente (`NavManeuverKey`): la finestra di manovra aperta per una
     * manovra resta aperta finché la chiave non cambia (sezione 10). null = non nota.
     */
    val maneuverKey: String? = null,
    /**
     * Card nera della navigazione ([LensCard.Kind.NAV] con un fotogramma tutto nero): in "solo
     * vicino alle manovre", fra due manovre troppo vicine per chiudere la sessione, va sulla lente
     * al posto della mappa (sulla lente il nero non si vede: come spenta, senza riaperture). null =
     * la mappa come prima della correzione.
     */
    val dark: LensCard? = null,
    /**
     * "Solo vicino alle manovre" senza tornare alla home di Meta (prova su strada del 16/12): fra due
     * manovre a qualunque distanza resta [dark] (sessione aperta, niente sulla lente), anche senza
     * un fotogramma della mappa. false = come prima: card nera solo fra manovre vicine, altrimenti
     * niente (la sessione si chiude).
     */
    val keepDark: Boolean = false,
)

/** Ingressi dell'arbitro a un istante. Le card sono quelle che GlassesLink costruisce già oggi. */
data class LensArbiterInput(
    /** `SystemClock.elapsedRealtime()`. */
    val nowMs: Long,
    /** Navigazione attiva, oppure null. */
    val nav: NavLensInput?,
    /** Livello 1: avviso dell'audio o del supervisore (8 s), già scaduto = null. */
    val alert: LensCard? = null,
    /** Livello 2: conferma L3 (C3), card [LensCard.Kind.CONFIRM] già costruita; null = nessuna. */
    val confirm: LensCard? = null,
    /** Quando è comparsa la conferma: dentro la finestra di manovra aspetta al più 15 s. */
    val confirmSinceMs: Long = 0,
    /**
     * Livello 4: contenuto da mostrare (strumento della live, Hermes, "Mostra sugli occhiali"),
     * già con pagina e fuoco; null = nessuno. Identificato da [LensCard.tag].
     */
    val content: LensCard? = null,
    /** Il contenuto è una lista con scelta: non scade finché Marco non sceglie o chiude. */
    val contentChoose: Boolean = false,
    /**
     * Livello 5: card della live o del turno (testo e sottotitoli, muto, pagine), come la dà oggi
     * `LensAutoOff`/`LensStatus`; null = niente live né turno (o silenzio della live).
     */
    val live: LensCard? = null,
    /** Live o turno in corso, anche se [live] è null (silenzio): con la navigazione resta il NAV pieno. */
    val liveActive: Boolean = false,
    /**
     * Livello 0: domanda locale chiesta adesso da chi indossa ("Fermo la navigazione?" dopo lo
     * swipe giù sulla mappa). Vince su tutto, anche dentro la finestra di manovra: l'ha appena
     * chiesta lui. null = nessuna.
     */
    val urgent: LensCard? = null,
)

/** Livello che ha vinto (per i log e per chi deve rispondere "in coda"). */
enum class LensLayer { NONE, ALERT, CONFIRM, MANEUVER, CONTENT, LIVE, NAV, STATUS }

/** Decisione dell'arbitro. */
data class LensArbiterDecision(
    /** Card da mostrare; null = niente (la sessione segue LensPolicy, con la navigazione attiva). */
    val card: LensCard?,
    val layer: LensLayer,
    /** Finestra di manovra aperta (DESIGN 1.5: tempo o distanza alla manovra, primi 10 s, arrivo). */
    val maneuverWindow: Boolean,
    /** Contenuto in coda per la manovra: lo strumento risponde "in coda: lo mostro dopo la svolta". */
    val contentDeferred: Boolean = false,
    /** Conferma in attesa della fine della manovra (al più 15 s). */
    val confirmDeferred: Boolean = false,
    /**
     * Avviso tenuto dietro la manovra: il chiamante ne ferma la scadenza (dura 8 s, la FM fino a
     * un minuto), così compare dopo la svolta invece di sparire senza essere visto.
     */
    val alertDeferred: Boolean = false,
)

/**
 * L'arbitro. Implementazione: [LayeredLensArbiter]. Con stato (durata continua della finestra di
 * manovra, da quanto è sulla lente un contenuto): un'istanza per sessione di GlassesLink, chiamata
 * da un solo thread, a ogni sveglia del pilota della lente.
 *
 * Senza navigazione ([LensArbiterInput.nav] null) deve dare ESATTAMENTE quello che dà oggi
 * `GlassesLink.currentCard()`: avviso, conferma, contenuto, stato.
 */
interface LensArbiter {

    fun decide(input: LensArbiterInput): LensArbiterDecision

    /** Dimentica lo stato (fine navigazione, nuova sessione). */
    fun reset()
}
