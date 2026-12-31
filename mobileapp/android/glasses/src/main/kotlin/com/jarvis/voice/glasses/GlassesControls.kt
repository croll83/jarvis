package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState

/**
 * Evento della capability Inputs (DAT 1.1.1, Beta) tradotto senza tipi DAT, per :mobile.
 * [source] è il nome dell'InputSource (CAPTOUCH, NEURAL_BAND, CAPTURE_BUTTON...), [timestampMs]
 * l'orologio degli occhiali (uptime, utile solo per ordine e intervalli).
 * Doc: https://wearables.developer.meta.com/docs/develop/dat/inputs
 */
sealed class GlassesInput {
    abstract val source: String
    abstract val timestampMs: Long

    enum class Direction { UP, DOWN, LEFT, RIGHT }
    enum class CapturePress { SHORT_PRESS, HOLD, DOUBLE_PRESS }

    /** Swipe sul touchpad o sulla Neural Band (la direzione dipende dalle impostazioni degli occhiali). */
    data class Nav(val direction: Direction, override val source: String, override val timestampMs: Long) : GlassesInput()
    /**
     * Tocco sul touchpad o pinch della Neural Band. Fase 0 (T8): un tap singolo è UN Select, un
     * doppio tap sono DUE Select a 211-276 ms sull'orologio degli occhiali (non esiste un evento di
     * doppio tap); li distingue [SelectClassifier].
     */
    data class Select(override val source: String, override val timestampMs: Long) : GlassesInput()
    /** Indietro: mai arrivato in fase 0 (T8), nemmeno con consumeBack. */
    data class Back(override val source: String, override val timestampMs: Long) : GlassesInput()
    /**
     * Tasto di cattura (fotocamera): un evento per gesto (SHORT_PRESS, HOLD, DOUBLE_PRESS). Con
     * una sessione DAT aperta la foto di Meta non scatta mai (T8); senza contenuto interattivo
     * sulla lente l'evento non arriva.
     */
    data class Capture(val press: CapturePress, override val source: String, override val timestampMs: Long) : GlassesInput()
    /** Tasto azione: non validato su tutti gli occhiali, per ora ignorato. */
    data class ActionButton(override val source: String, override val timestampMs: Long) : GlassesInput()
    /** Pinch e trascina della Neural Band: per ora ignorato (e non chiesto, vedi [GlassesSession]). */
    data class Drag(
        val phase: String, val x: Float, val y: Float, val dx: Float, val dy: Float,
        override val source: String, override val timestampMs: Long,
    ) : GlassesInput()
}

/** Stato della capability Inputs sulla sessione aperta. */
enum class InputsStatus {
    /** Non chiesta (preferenza spenta) o nessuna sessione. */
    OFF,
    ACTIVATING,
    ACTIVE,
    /** Negata, non supportata o caduta: restano il tasto della card e i comandi del telefono. */
    FAILED,
}

/**
 * Cosa fa Jarvis con un comando degli occhiali. Solo la decisione (testabile in JVM): eseguirla
 * tocca a chi la usa (GlassesLink). Mappatura dalle misure della fase 0 (T8, DAT-FASE0.md):
 *  - tocco sul touchpad: SINGOLO = azione non distruttiva (nel turno come il tap sul volto, nella
 *    live microfono muto o di nuovo acceso, a riposo chiude la risposta); DOPPIO (due Select
 *    entro [SelectClassifier.DOUBLE_WINDOW_MS]) = chiude live o turno e la sessione. Il pinch
 *    della Neural Band vale sempre come singolo (vedi [Tap]);
 *  - tasto di cattura (pressione breve o lunga) = "guarda": con la fotocamera disponibile, in live
 *    scatta una foto nitida ([GlassesCamera.detailPhoto]) per la prossima domanda e a riposo apre
 *    una live e scatta la foto; senza fotocamera in live un avviso sulla lente, a riposo una live
 *    normale; nel turno classico niente (l'hub, e quindi `guarda`, c'è solo nella live). L'hub non ha ancora un messaggio `look`: la foto la usa il primo `guarda`
 *    di Gemini (l'utente chiede "cosa vedi?"). Il messaggio `announce` NON va bene (l'hub lo
 *    incornicia come "annuncio da dare adesso" e Gemini lo leggerebbe ad alta voce). Doppia
 *    pressione ignorata;
 *  - swipe (Nav): avanti (RIGHT) e giù = pagina successiva della card lunga, indietro (LEFT) e su =
 *    pagina precedente. Lo swipe laterale NON nasconde più la card (fase 0: è il gesto naturale per
 *    "avanti", e a riposo chiudeva la sessione);
 *  - Back = nascondi (mai arrivato in fase 0); Drag e tasto azione ignorati.
 */
object GlassesControls {

    /** Tocco classificato: [SINGLE] anche per il pinch della band e per il tasto della card. */
    enum class Tap { SINGLE, DOUBLE }

    enum class Action {
        /** Live: foto nitida per la prossima domanda ("guarda"). */
        LOOK,
        /** Live in corso senza fotocamera disponibile: avviso sulla lente. */
        NO_CAMERA,
        /** A riposo: aprire una live (e, con la fotocamera, scattare la foto). */
        START_LIVE,
        /** Come il tap sul volto (turno classico: flush o stop della voce). */
        TAP,
        /** Live: microfono verso l'hub muto, oppure di nuovo acceso. */
        MUTE_TOGGLE,
        /** Chiudere live o turno e la sessione, come il tasto "Chiudi". */
        CLOSE,
        /** Nascondere la card: a riposo chiude la sessione, in corso aspetta la novità successiva. */
        DISMISS,
        PAGE_PREV,
        PAGE_NEXT,
        /**
         * Navigazione: mappa nascosta fino alla prossima manovra (la voce continua). Dalla 0.7.3
         * nessun gesto la dà più ([decideNavTap]): resta per il telefono e per usi futuri.
         */
        HIDE_NAV,
        /**
         * Navigazione, lente nera: gli occhiali tornano a Meta (sessione chiusa, o il solo Display con
         * la fotocamera calda). La mappa non è nascosta: torna alla prossima manovra.
         */
        RELEASE_DARK,
        /** Navigazione: domanda locale "Fermo la navigazione?" col fuoco su Annulla. */
        ASK_STOP_NAV,
        /**
         * Navigazione: domanda locale "Avvio Jarvis Live?" col fuoco su Avvia (pinch dell'indice
         * sulla mappa, richiesta di Marco del 15/12, 0.7.4): un secondo pinch avvia la live.
         */
        ASK_START_LIVE,
        /** Aprire il menu Casa (swipe a destra sulla card della live o sulla mappa). */
        OPEN_HOME,
        NONE,
    }

    /** Avviso sulla lente quando si preme il tasto di cattura in live senza fotocamera. */
    const val NO_CAMERA_NOTICE = "Fotocamera non disponibile"

    /** Fotocamera pronta sul telefono, ma l'hub di questa live non la usa (hub vecchio, video spento). */
    const val HUB_NO_VIDEO_NOTICE = "Questa live non usa la fotocamera"

    /** Avviso di [Action.NO_CAMERA]: [cameraReady] = permesso e preferenza a posto sul telefono. */
    fun noCameraNotice(cameraReady: Boolean): String = if (cameraReady) HUB_NO_VIDEO_NOTICE else NO_CAMERA_NOTICE

    /** Tra due pressioni del tasto di cattura: una pressione ripetuta non apre due live. */
    const val CAPTURE_DEBOUNCE_MS = 3_000L

    /**
     * Comando non di tocco (i Select passano da [SelectClassifier] e poi da [decideTap]).
     * [camera] = fotocamera degli occhiali utilizzabile adesso (permesso in Meta AI, preferenza).
     * [homeSwipe] = lo swipe a destra apre il menu Casa invece di voltare pagina ([homeSwipe]).
     */
    fun decide(input: GlassesInput, live: Boolean, state: HeadState, camera: Boolean = false, homeSwipe: Boolean = false): Action {
        val idle = !live && (state == HeadState.IDLE || state == HeadState.ERROR)
        return when (input) {
            is GlassesInput.Capture -> when {
                input.press == GlassesInput.CapturePress.DOUBLE_PRESS -> Action.NONE
                idle -> Action.START_LIVE
                live && camera -> Action.LOOK
                live -> Action.NO_CAMERA
                // Turno classico: niente hub, niente `guarda`
                else -> Action.NONE
            }
            // Un Select arrivato qui non è stato classificato: vale come tocco singolo
            is GlassesInput.Select -> decideTap(Tap.SINGLE, live, state)
            is GlassesInput.Nav -> if (homeSwipe && live && input.direction == GlassesInput.Direction.RIGHT) Action.OPEN_HOME else when (input.direction) {
                GlassesInput.Direction.UP, GlassesInput.Direction.LEFT -> Action.PAGE_PREV
                GlassesInput.Direction.DOWN, GlassesInput.Direction.RIGHT -> Action.PAGE_NEXT
            }
            is GlassesInput.Back -> Action.DISMISS
            is GlassesInput.ActionButton, is GlassesInput.Drag -> Action.NONE
        }
    }

    /**
     * Lo swipe a destra sulla card della live apre il menu Casa? Solo con l'interruttore acceso
     * ([enabled]) e quando non serve più a leggere: card di una pagina sola o già all'ultima
     * ([page] da 0 su [pages]), e non subito dopo un cambio di pagina ([sincePageMs]): chi sfoglia una
     * risposta lunga e fa uno swipe di troppo non deve aprire la casa.
     */
    fun homeSwipe(enabled: Boolean, page: Int, pages: Int, sincePageMs: Long): Boolean =
        enabled && page >= pages - 1 && sincePageMs >= HOME_AFTER_PAGE_MS

    const val HOME_AFTER_PAGE_MS = 1_500L

    /** Tocco (touchpad, pinch della band o tasto della card) già classificato. */
    fun decideTap(tap: Tap, live: Boolean, state: HeadState): Action {
        val idle = !live && (state == HeadState.IDLE || state == HeadState.ERROR)
        return when {
            idle -> Action.DISMISS
            tap == Tap.DOUBLE -> Action.CLOSE
            live -> Action.MUTE_TOGGLE
            state == HeadState.CONNECTING -> Action.NONE
            else -> Action.TAP
        }
    }

    /**
     * Tocco con la navigazione attiva (DESIGN-navigazione.md, sezioni 9, 10 e 11). Con la mappa sulla
     * lente ([layer] NAV o MANEUVER), sessione pronta ([ready]) e nessun turno o live ([busy]): il
     * pinch dell'indice (o il tocco singolo) chiede "Avvio Jarvis Live?" ([Action.ASK_START_LIVE],
     * richiesta di Marco del 15/12, 0.7.4) solo se la mappa si vede davvero ([mapVisible]: non la
     * lente nera fra due manovre vicine); il doppio tocco non fa niente. La mappa si chiude solo
     * col medio (Back di sistema, chiude la sessione), e torna alla manovra dopo come prima. Negli
     * altri casi come [decideTap] (con la live il pinch resta il microfono muto, il doppio tocco
     * chiude la live).
     */
    fun decideNavTap(
        tap: Tap, layer: LensLayer?, busy: Boolean, ready: Boolean, live: Boolean, state: HeadState,
        mapVisible: Boolean = true,
    ): Action {
        val onMap = layer == LensLayer.NAV || layer == LensLayer.MANEUVER
        if (onMap && ready && !busy) {
            return if (tap == Tap.SINGLE && mapVisible) Action.ASK_START_LIVE else Action.NONE
        }
        return decideTap(tap, live, state)
    }

    /**
     * Swipe con la navigazione attiva e la mappa sulla lente, senza turno né live: giù chiede
     * "Fermo la navigazione?" (fermarla davvero vuole un secondo gesto sul tasto "Ferma"); gli altri
     * versi non fanno niente (la mappa non ha pagine). Con [home] (menu Casa acceso) destra lo apre,
     * anche sulla lente nera fra due manovre. null = non è la mappa: decide [decide].
     */
    fun decideNavSwipe(
        direction: GlassesInput.Direction, layer: LensLayer?, busy: Boolean, ready: Boolean, home: Boolean = false,
    ): Action? {
        val onMap = layer == LensLayer.NAV || layer == LensLayer.MANEUVER
        if (!onMap || !ready || busy) return null
        return when {
            direction == GlassesInput.Direction.DOWN -> Action.ASK_STOP_NAV
            home && direction == GlassesInput.Direction.RIGHT -> Action.OPEN_HOME
            else -> Action.NONE
        }
    }

    /**
     * Back con la navigazione attiva. Dalla 0.7.3 il medio è l'unico modo di chiudere la mappa: di
     * solito chiude la sessione (Back di sistema, la ripresa lo vede come chiusura di chi indossa),
     * ma se il DAT lo consegnasse all'app come Back (consumeBack) la mappa deve chiudersi lo
     * stesso, non solo "DISMISS" (review della 0.7.3, punto 8). Con la mappa sulla lente ([layer]
     * NAV o MANEUVER), senza turno né live: [Action.HIDE_NAV]. null = non è la mappa: decide [decide].
     *
     * [dark] = sulla lente c'è solo il nero fra due manovre: come il medio che chiude la sessione,
     * [Action.RELEASE_DARK], anche con una live in silenzio (che continua). Con HIDE_NAV la mappa
     * sarebbe nascosta senza che Marco l'abbia mai vista, e con una live Back non farebbe niente: la
     * lente nera terrebbe gli occhiali senza modo di uscirne.
     */
    fun decideNavBack(layer: LensLayer?, busy: Boolean, live: Boolean, dark: Boolean = false): Action? {
        val onMap = layer == LensLayer.NAV || layer == LensLayer.MANEUVER
        if (onMap && dark) return Action.RELEASE_DARK
        return if (onMap && !busy && !live) Action.HIDE_NAV else null
    }

    /**
     * La sessione si è fermata da sola mentre serviva: è stato chi indossa gli occhiali e non una
     * caduta? Fase 0 (T8): la piega dà sempre SESSION_ENDED_BY_DEVICE con il link CONNECTED, e
     * CLOSED e DOFFED arrivano da 118 ms prima a 928 ms dopo l'errore, quindi a
     * [GlassesSession.WEARER_CHECK_DELAY_MS] (1,5 s) la cerniera dice già CLOSED (margine minimo
     * 572 ms). Il tocco prolungato sul touchpad NON chiude la sessione (apre Meta AI, invisibile per
     * il DAT). Le tre chiusure misurate con occhiali collegati, aperti e indossati sono
     * probabilmente il gesto di uscita della Neural Band (dito medio) o un'invocazione di Meta AI:
     * chiuderle pulite è giusto.
     *
     * Regola: occhiali collegati, aperti e indossati, oppure collegati e aperti con
     * SESSION_ENDED_BY_DEVICE se lo stato "indossati" non è noto. `worn == false` è decisivo
     * (DOFFED entro 224 ms dalla piega): mai chiusura da chi indossa, si riaggancia. Piegati,
     * scollegati o stato sconosciuto = riaggancio.
     */
    fun endedByWearer(lastError: String?, link: GlassesLinkState?, hingeOpen: Boolean?, worn: Boolean?): Boolean {
        if (worn == false) return false
        if (link != GlassesLinkState.CONNECTED || hingeOpen != true) return false
        return worn == true || (worn == null && lastError == "SESSION_ENDED_BY_DEVICE")
    }

    /**
     * Sessione PAUSED con la lente accesa, Inputs ACTIVE e card con pulsanti: con Inputs che
     * funziona un tocco dà Select e mai la pausa (T8), quindi i comandi non arrivano più (schema
     * di `app (3)` fase A: sessione vecchia presa in carico da Meta AI). Va riaperta.
     */
    fun pausedMeansBrokenInputs(lensShown: Boolean, inputsActive: Boolean, interactiveCard: Boolean): Boolean =
        lensShown && inputsActive && interactiveCard
}

/**
 * Tap singolo o doppio dai Select del touchpad (fase 0, T8: un doppio tap sono due Select a
 * 211-276 ms sull'orologio degli occhiali). Si confrontano i [GlassesInput.timestampMs] degli
 * occhiali, non l'orario d'arrivo sul telefono (il Bluetooth li può raggruppare).
 *
 * Il primo Select del touchpad resta in attesa: se ne arriva un secondo entro [windowMs] è un
 * DOPPIO, altrimenti chi lo usa, scaduto il tempo ([pendingDelayMs] sull'orologio del telefono),
 * chiama [expire] e il singolo parte. Il pinch della Neural Band (e ogni sorgente diversa dal
 * touchpad) è sempre singolo e subito, e non cancella un tocco del touchpad in attesa (come un
 * secondo tocco fuori finestra: ogni tocco singolo parte, nessuno si perde). Il terzo tocco di
 * una raffica dopo un doppio si scarta.
 * Non thread-safe: si usa dal loop unico dei comandi.
 */
class SelectClassifier(private val windowMs: Long = DOUBLE_WINDOW_MS) {

    /**
     * Card di conferma sulla lente: finestra del doppio tocco allargata a [CONFIRM_WINDOW_MS]. Lì
     * il tocco singolo conferma (apre il cancello) e il doppio annulla: un doppio tocco lento non
     * deve diventare un "sì" seguito da un tocco in più. Lo imposta chi mostra la conferma.
     */
    @Volatile var wide = false

    private val window: Long get() = if (wide) maxOf(windowMs, CONFIRM_WINDOW_MS) else windowMs

    sealed class Result {
        /** Tocco singolo da eseguire subito (band, tasto della card). */
        object Single : Result()
        /** Primo tocco del touchpad: aspettare [pendingDelayMs], poi [expire] con [token]. */
        data class Pending(val token: Long) : Result()
        /** Secondo tocco entro la finestra: doppio. */
        object Double : Result()
        /** Tocco in più subito dopo un doppio: scartato. */
        object Ignored : Result()
    }

    /** Tocchi del touchpad in attesa (ognuno scade da solo con [expire]). */
    private val waiting = mutableSetOf<Long>()
    private var lastToken: Long? = null
    private var lastTs = 0L
    private var lastDoubleTs: Long? = null
    private var nextToken = 1L

    /** Attesa sul telefono prima di dare per singolo un tocco del touchpad (finestra più margine di trasporto). */
    val pendingDelayMs: Long get() = window + TRANSPORT_MARGIN_MS

    fun onSelect(source: String, glassesTs: Long): Result {
        // Un tocco del touchpad in attesa resta: scade da solo e parte dopo il pinch (due gesti, due azioni)
        if (source != TOUCHPAD) return Result.Single
        val w = window
        lastDoubleTs?.let { if (glassesTs - it in 0..w) return Result.Ignored }
        val last = lastToken
        if (last != null && last in waiting && glassesTs - lastTs in 0..w) {
            waiting.remove(last)
            lastToken = null
            lastDoubleTs = glassesTs
            return Result.Double
        }
        // Un tocco precedente fuori finestra resta in attesa e parte col suo timer: due singoli
        val token = nextToken++
        waiting.add(token)
        lastToken = token
        lastTs = glassesTs
        return Result.Pending(token)
    }

    /** Tempo scaduto per [token]: true = era ancora in attesa, quindi è un tocco singolo. */
    fun expire(token: Long): Boolean = waiting.remove(token)

    /** Dimentica i tocchi in attesa (comandi spenti, service staccato). */
    fun reset() {
        waiting.clear()
        lastToken = null
        lastDoubleTs = null
    }

    companion object {
        /** Finestra del doppio tap sull'orologio degli occhiali (misurati 211-276 ms). */
        const val DOUBLE_WINDOW_MS = 380L
        /** Finestra del doppio tap con una conferma sulla lente ([wide]). */
        const val CONFIRM_WINDOW_MS = 600L
        /** Margine per il secondo Select in viaggio verso il telefono. */
        const val TRANSPORT_MARGIN_MS = 150L
        const val TOUCHPAD = "CAPTOUCH"
    }
}
