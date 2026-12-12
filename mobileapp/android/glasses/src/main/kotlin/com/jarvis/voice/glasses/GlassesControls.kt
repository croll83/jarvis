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
    /** Doppio tocco sul touchpad o pinch della Neural Band. */
    data class Select(override val source: String, override val timestampMs: Long) : GlassesInput()
    /** Indietro: nei doc 1.1 non arriva ancora dagli occhiali veri. */
    data class Back(override val source: String, override val timestampMs: Long) : GlassesInput()
    /** Tasto di cattura (fotocamera): con Inputs attivo non scatta la foto di Meta. */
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
 * tocca a chi la usa (GlassesLink).
 *
 * Mappatura:
 *  - tasto di cattura (pressione breve o lunga) = "guarda". Oggi non può guardare davvero: la
 *    fotocamera degli occhiali non c'è ([GlassesCamera.IMPLEMENTED] false), l'offer non dichiara
 *    `video` e quindi l'hub non dichiara a Gemini lo strumento `guarda` (session.py, solo con
 *    `channel.video_allowed`). In live si avvisa sulla lente ("Fotocamera non ancora collegata"),
 *    a riposo parte una live normale; durante un turno classico niente (log). Quando arriverà la
 *    fotocamera serve un messaggio `look` dedicato nell'hub, che chiami `_take_frame` con una nota
 *    di sistema sua: il messaggio `announce` NON va bene (l'hub lo incornicia come "annuncio da
 *    dare adesso" e Gemini lo leggerebbe ad alta voce);
 *  - Select (doppio tocco, pinch) = azione della card: nel turno come il tap sul volto (ho finito
 *    di parlare, oppure smetti di parlare), nella live chiude la live, a riposo chiude la risposta;
 *  - Nav su e giù = scorre il testo della card a pagine; Nav destra e sinistra, Back = nascondi;
 *  - Drag e tasto azione ignorati.
 */
object GlassesControls {

    enum class Action {
        /** Live in corso: "guarda" non disponibile (niente fotocamera), avviso sulla lente. */
        NO_CAMERA,
        /** A riposo: aprire una live normale (senza fotocamera non si può guardare). */
        START_LIVE,
        /** Come il tap sul volto (turno classico: flush o stop della voce). */
        TAP,
        /** Chiudere live o turno e la sessione, come il tasto "Chiudi". */
        CLOSE,
        /** Nascondere la card: a riposo chiude la sessione, in corso aspetta la novità successiva. */
        DISMISS,
        PAGE_PREV,
        PAGE_NEXT,
        NONE,
    }

    /** Avviso sulla lente quando si preme il tasto di cattura in live senza fotocamera. */
    const val NO_CAMERA_NOTICE = "Fotocamera non ancora collegata"

    /** Tra due pressioni del tasto di cattura: una pressione ripetuta non apre due live. */
    const val CAPTURE_DEBOUNCE_MS = 3_000L

    fun decide(input: GlassesInput, live: Boolean, state: HeadState): Action {
        val idle = !live && (state == HeadState.IDLE || state == HeadState.ERROR)
        return when (input) {
            is GlassesInput.Capture -> when {
                input.press == GlassesInput.CapturePress.DOUBLE_PRESS -> Action.NONE
                live -> Action.NO_CAMERA
                idle -> Action.START_LIVE
                else -> Action.NONE
            }
            is GlassesInput.Select -> when {
                live -> Action.CLOSE
                idle -> Action.DISMISS
                state == HeadState.CONNECTING -> Action.NONE
                else -> Action.TAP
            }
            is GlassesInput.Nav -> when (input.direction) {
                GlassesInput.Direction.UP -> Action.PAGE_PREV
                GlassesInput.Direction.DOWN -> Action.PAGE_NEXT
                GlassesInput.Direction.LEFT, GlassesInput.Direction.RIGHT -> Action.DISMISS
            }
            is GlassesInput.Back -> Action.DISMISS
            is GlassesInput.ActionButton, is GlassesInput.Drag -> Action.NONE
        }
    }

    /**
     * La sessione si è fermata da sola mentre serviva: è stato chi indossa gli occhiali (tocco
     * prolungato sul touchpad, "Hey Meta", un'altra app) e non una caduta? Non misurato sugli
     * occhiali veri (T8 della lab, fase "piega e riapri"), quindi la regola è stretta: occhiali
     * ancora collegati, aperti e indossati, oppure collegati e aperti con SESSION_ENDED_BY_DEVICE se
     * lo stato "indossati" non è noto. Allora la live si chiude pulita invece di riagganciare.
     * Piegati, scollegati, tolti o stato sconosciuto = riaggancio, come nella 0.5.0.
     */
    fun endedByWearer(lastError: String?, link: GlassesLinkState?, hingeOpen: Boolean?, worn: Boolean?): Boolean {
        if (link != GlassesLinkState.CONNECTED || hingeOpen != true) return false
        return worn == true || (worn == null && lastError == "SESSION_ENDED_BY_DEVICE")
    }
}

/**
 * Select e tasto della card possono arrivare entrambi per lo stesso tocco (con Inputs attivo non è
 * documentato se l'onClick della lente scatta ancora): il secondo, se di tipo diverso ed entro
 * [windowMs], si scarta.
 */
class SelectDedupe(private val clock: () -> Long, private val windowMs: Long = WINDOW_MS) {
    enum class Kind { SELECT, CLICK }

    private var last: Kind? = null
    private var lastAt = 0L

    /** true = da eseguire; false = gemello dell'altro tipo appena eseguito. */
    @Synchronized
    fun accept(kind: Kind): Boolean {
        val now = clock()
        val prev = last
        if (prev != null && prev != kind && now - lastAt < windowMs) return false
        last = kind
        lastAt = now
        return true
    }

    companion object {
        const val WINDOW_MS = 800L
    }
}
