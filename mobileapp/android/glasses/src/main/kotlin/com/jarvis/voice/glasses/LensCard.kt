package com.jarvis.voice.glasses

import android.graphics.Bitmap
import com.jarvis.voice.shared.HeadState

/** Icona della card sulla lente (tradotta in IconName del DAT dal renderer). */
enum class LensIcon { NONE, READY, LISTENING, THINKING, SPEAKING, LIVE, MUTED, CAMERA, ERROR, CHECK }

/**
 * Contenuto di una card a tutto schermo sulla lente (600x600). Ogni invio sostituisce tutto lo
 * schermo. La card è SEMPRE interattiva (fase 0, T8: senza pulsanti non arrivano né Select né
 * Capture, e il tap dà la pausa di sistema): [actionLabel], se c'è, è il tasto dell'azione del
 * tocco singolo (con il fuoco iniziale, ActionRole.PRIMARY), [closeLabel] il tasto che chiude.
 * Il renderer non lascia mai la card senza pulsanti (vedi [LensStatus.closeLabelOf]).
 */
data class LensCard(
    val title: String,
    val body: String = "",
    val meta: String = "",
    val icon: LensIcon = LensIcon.NONE,
    val closeLabel: String = "Chiudi",
    /**
     * Tasto dell'azione non distruttiva (tocco singolo): "Ho finito", "Annulla", "Interrompi", "Muto",
     * "Riattiva". Vuoto = solo [closeLabel]. Senza Inputs è l'unico modo di farla dalla lente
     * (l'onClick arriva solo senza Inputs attiva, T8).
     */
    val actionLabel: String = "",
    /**
     * Testo intero di [body] prima del taglio a [LensStatus.MAX_BODY_CHARS]; vuoto = [body] è tutto.
     * Con i comandi degli occhiali (Nav su e giù) si legge a pagine, vedi [LensStatus.page].
     */
    val full: String = "",
    /**
     * Tipo di card (DESIGN-fase3-4.md, 6.4): [Kind.STATUS] = stato di Jarvis (default),
     * [Kind.CARD] = contenuto da leggere, [Kind.LIST] = elenco (righe "• voce", oppure pulsanti con
     * [selectable]), [Kind.CONFIRM] = conferma di un comando (Annulla e Conferma),
     * [Kind.NAV] e [Kind.NAV_STRIP] = navigazione (DESIGN-navigazione.md, 1.4), con [navFrame].
     */
    val kind: Kind = Kind.STATUS,
    /** Voci della lista ([Kind.LIST]); con [selectable] diventano pulsanti. */
    val items: List<String> = emptyList(),
    /** Lista con scelta: le voci sono pulsanti e il tocco ne sceglie una. */
    val selectable: Boolean = false,
    /** Pulsante col fuoco (ActionRole.PRIMARY): voce della lista (`items.size` = tasto in fondo), oppure [ConfirmFocus]. */
    val focus: Int = 0,
    /** Immagine (JPEG o PNG) del contenuto, decodificata e scalata a 320 px al momento del disegno. */
    val imageJpeg: ByteArray? = null,
    /** Chi ha prodotto la card: req_id dello strumento, id del contenuto, id della conferma, turno della live. */
    val tag: String = "",
    /** Icona del contenuto, valore di [LensContent.ICONS] (menu Casa: nome di `IconName`); vuoto = [icon]. */
    val iconKey: String = "",
    /**
     * Fotogramma della navigazione, solo per [Kind.NAV] (600x600 o 600x520 col tasto, anche per
     * la mappa piccola dei tratti dritti, disegnata nei primi 300 px con il nero sotto) e
     * [Kind.NAV_STRIP] (600x150, banda in alto con sotto [body] e i pulsanti della live).
     * Bitmap OPACA (l'SDK DAT la manda in JPEG 85 se opaca, in PNG circa tre volte più pesante se
     * ha anche un solo pixel trasparente) e già della misura giusta: il renderer la passa al DAT
     * così com'è, senza riquadro, padding né la scala a 320 px di [imageJpeg]. Chi la produce la
     * tiene ferma finché è in volo (due o tre bitmap a rotazione, mai ridisegnare quella mandata).
     */
    val navFrame: Bitmap? = null,
    /**
     * Numero del fotogramma di [navFrame], crescente. [LensCard] è una data class e il pilota della
     * lente manda solo se la card cambia: la Bitmap si confronta per riferimento e con bitmap
     * riusate due fotogrammi diversi risulterebbero uguali. È [navSeq] a farli diversi.
     */
    val navSeq: Long = 0,
    /**
     * [navFrame] è la mappa piccola dei tratti dritti (stessa misura della piena, nera sotto i
     * 300 px): per le misure del ritmo, separate fra piccola e piena. Il renderer non lo usa.
     */
    val navSmall: Boolean = false,
    /** Icona di ogni voce di [items], nomi di `IconName`; vuota o mancante = nessuna (menu Casa). */
    val itemIcons: List<String> = emptyList(),
    /**
     * Cosa fa ogni voce di [items] (menu Casa): non si disegna, serve a sapere quale riga e quale
     * operazione erano sulla lente al momento del tocco.
     */
    val itemKeys: List<String> = emptyList(),
    /** Voci spente (menu Casa): pulsante col solo bordo. Mancante = no. */
    val itemOff: List<Boolean> = emptyList(),
    /** Il tasto in fondo a una lista torna indietro (freccia) invece di chiudere. */
    val backLabel: Boolean = false,
) {
    /**
     * [NAV] e [NAV_STRIP] non passano da [LensEmphasis] (a 1 Hz il lampeggio sarebbe uno
     * sfarfallio) né dalle pagine di [LensStatus.page] per la parte immagine.
     */
    enum class Kind { STATUS, CARD, LIST, CONFIRM, NAV, NAV_STRIP }

    /** Card di navigazione: [Kind.NAV] o [Kind.NAV_STRIP]. */
    val isNav: Boolean get() = kind == Kind.NAV || kind == Kind.NAV_STRIP

    companion object {
        /** Tag delle card del menu Casa: `casa:<pagina>`, `casa:conf:<id>` (vedi [HomeCards]). */
        const val HOME_TAG_PREFIX = "casa:"
    }
}

/** Stato di Jarvis (stesso controller del telefono) tradotto in una card per la lente. */
object LensStatus {

    /** Testo massimo sulla lente: una frase o poco più, il resto si legge sul telefono. */
    const val MAX_BODY_CHARS = 160

    /**
     * [live] = sessione live sul Voice Live Hub; [line] = ultima frase completata (transcript),
     * [lineFromUser] se l'ha detta l'utente. [error] = messaggio leggibile in stato ERROR.
     */
    /** Tasti della card: azione del tocco singolo. */
    const val ACTION_DONE = "Ho finito"
    const val ACTION_CANCEL = "Annulla"
    const val ACTION_STOP = "Interrompi"
    const val ACTION_MUTE = "Muto"
    const val ACTION_UNMUTE = "Riattiva"
    const val CLOSE = "Chiudi"

    fun card(
        state: HeadState,
        live: Boolean,
        line: String? = null,
        lineFromUser: Boolean = false,
        error: String? = null,
        tag: String = "",
        /** Ascolto di un comando veloce: il tocco annulla la richiesta. */
        cancels: Boolean = false,
    ): LensCard {
        if (live) {
            val meta = when (state) {
                HeadState.LISTENING -> "Ti ascolto"
                HeadState.THINKING -> "Sto pensando"
                HeadState.SPEAKING -> "Rispondo"
                else -> "In linea"
            }
            val text = line?.trim()?.takeIf { it.isNotEmpty() }
            val body = when {
                text == null -> "Parla quando vuoi"
                lineFromUser -> "Tu: $text"
                else -> text
            }
            return LensCard("Jarvis live", clip(body), meta, LensIcon.LIVE, full = fullOf(body), actionLabel = ACTION_MUTE, tag = tag)
        }
        return when (state) {
            HeadState.IDLE -> LensCard("Jarvis", "Pronto", "Avvia dal telefono, dalla notifica o dal tile", LensIcon.READY)
            HeadState.CONNECTING -> LensCard("Jarvis", "Mi collego...", icon = LensIcon.THINKING)
            HeadState.LISTENING -> LensCard("Jarvis", "Ti ascolto", "Parla pure", LensIcon.LISTENING,
                actionLabel = if (cancels) ACTION_CANCEL else ACTION_DONE)
            HeadState.THINKING -> LensCard("Jarvis", "Sto pensando", icon = LensIcon.THINKING, actionLabel = ACTION_STOP)
            HeadState.SPEAKING -> LensCard("Jarvis", "Rispondo", icon = LensIcon.SPEAKING, actionLabel = ACTION_STOP)
            HeadState.ERROR -> {
                val e = error?.trim()?.takeIf { it.isNotEmpty() } ?: "Qualcosa non va"
                LensCard("Jarvis", clip(e), icon = LensIcon.ERROR, full = fullOf(e))
            }
        }
    }

    /**
     * Cosa mostrare sulla lente (vedi [LensAutoOff]): null = niente, la lente si spegne. A riposo
     * c'è solo la risposta finale [answer] (del turno, o l'ultima frase della live appena chiusa);
     * il vecchio "Pronto" non si mostra più, perché una lente accesa senza motivo consuma batteria.
     */
    fun content(
        state: HeadState,
        live: Boolean,
        line: String? = null,
        lineFromUser: Boolean = false,
        error: String? = null,
        answer: String? = null,
        tag: String = "",
        cancels: Boolean = false,
    ): LensCard? {
        if (!live && state == HeadState.IDLE) {
            val a = answer?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return LensCard("Jarvis", clip(a), icon = LensIcon.CHECK, full = fullOf(a))
        }
        return card(state, live, line, lineFromUser, error, tag, cancels)
    }

    /**
     * Live col microfono spento dagli occhiali (tocco singolo): titolo e icona diversi, così il
     * cambio si vede; resta l'ultima frase. Il tasto riaccende.
     */
    fun muted(card: LensCard?): LensCard = LensCard(
        "Microfono spento",
        card?.body?.takeIf { it.isNotEmpty() } ?: "Jarvis non ti sente",
        "Tocca per riattivare, doppio tocco per chiudere",
        LensIcon.MUTED,
        full = card?.full ?: "",
        actionLabel = ACTION_UNMUTE,
    )

    /**
     * Fotogramma "vuoto" per far notare un aggiornamento (vedi [LensEmphasis]): niente testo né
     * icona, restano i pulsanti (la lente resta interattiva anche per quei 250 ms).
     */
    fun blank(card: LensCard): LensCard =
        card.copy(title = "", body = "", meta = "", icon = LensIcon.NONE, full = "", iconKey = "", imageJpeg = null)

    /**
     * Card di conferma (4.3): Conferma col fuoco iniziale, un pinch o un tocco conferma; Annulla
     * col doppio tocco o dopo uno swipe.
     */
    fun confirm(id: String, text: String, focus: Int = ConfirmFocus.INITIAL, controls: Boolean = true): LensCard = LensCard(
        title = "Confermi?",
        body = clip(text.trim().ifEmpty { "Comando da confermare" }),
        meta = if (controls) "Tocca o di' sì per confermare, doppio tocco annulla" else "Tocca Conferma, oppure di' sì",
        icon = LensIcon.ERROR,
        kind = LensCard.Kind.CONFIRM,
        focus = focus,
        tag = id,
    )

    /** Tag della domanda locale "Fermo la navigazione?". */
    const val NAV_STOP_TAG = "nav-stop"

    /**
     * Domanda locale dopo lo swipe giù sulla mappa (DESIGN-navigazione.md 1.8 e sezione 9): fuoco
     * iniziale su Annulla, "Ferma" con un secondo gesto. [focus] come [ConfirmFocus].
     */
    fun navStop(focus: Int = ConfirmFocus.CANCEL): LensCard = LensCard(
        title = "Fermo la navigazione?",
        body = "La voce e la mappa si fermano.",
        meta = "Pinch su Ferma per fermare, swipe per cambiare tasto",
        icon = LensIcon.ERROR,
        kind = LensCard.Kind.CONFIRM,
        actionLabel = NAV_STOP_ACTION,
        focus = focus,
        tag = NAV_STOP_TAG,
    )

    /** Tasto di conferma della domanda "Fermo la navigazione?". */
    const val NAV_STOP_ACTION = "Ferma"

    /**
     * Navigazione a voce (DESIGN-nav-voce.md 3.4.3): tag della lista dei risultati
     * (`navpick:<pick>`) e della conferma o del cambio di destinazione (`navgo:<pick>`).
     */
    const val NAV_PICK_TAG_PREFIX = "navpick:"
    const val NAV_GO_TAG_PREFIX = "navgo:"

    /** Tag della domanda locale "Avvio Jarvis Live?" (pinch sulla mappa, 0.7.4). */
    const val NAV_LIVE_TAG = "nav-live"

    /** Tasto di conferma della domanda "Avvio Jarvis Live?". */
    const val NAV_LIVE_ACTION = "Avvia"

    /**
     * Domanda locale dopo il pinch dell'indice sulla mappa (richiesta di Marco del 15/12, 0.7.4):
     * fuoco iniziale su Avvia, un pinch avvia la live (un gesto solo, come le conferme), lo swipe
     * sposta il fuoco su Annulla. La navigazione continua e la mappa diventa la banda della live.
     */
    fun navLive(focus: Int = ConfirmFocus.CONFIRM): LensCard = LensCard(
        title = "Avvio Jarvis Live?",
        body = "La navigazione continua, la mappa resta in alto.",
        meta = "Pinch su Avvia per avviare, swipe per cambiare tasto",
        icon = LensIcon.CHECK,
        kind = LensCard.Kind.CONFIRM,
        actionLabel = NAV_LIVE_ACTION,
        focus = focus,
        tag = NAV_LIVE_TAG,
    )

    /** Tag della card della live per una frase del modello del turno [turn] (vedi [LensEmphasis]). */
    fun turnTag(turn: Int): String = "turn:$turn"

    /** Tasto di chiusura mai vuoto: senza pulsanti la lente non dà più comandi (T8). */
    fun closeLabelOf(card: LensCard): String = card.closeLabel.ifEmpty { CLOSE }

    /** Card di prova dell'onboarding ("Prova la lente"). */
    fun welcome(): LensCard = LensCard(
        "Jarvis",
        "Benvenuto! Se leggi questo messaggio, la lente funziona.",
        "Conferma sul telefono",
        LensIcon.CHECK,
    )

    /** Testo intero solo se il taglio lo accorcia: le card corte restano identiche a prima. */
    private fun fullOf(text: String): String = if (text.length <= MAX_BODY_CHARS) "" else text

    /** Numero di pagine di [card] (1 se il testo sta tutto in [LensCard.body]). */
    fun pageCount(card: LensCard): Int = if (card.full.isEmpty()) 1 else pages(card.full).size

    /**
     * Pagina [index] (da 0, limitata all'intervallo valido) di una card lunga: il corpo diventa quel
     * pezzo e il meta dice "pagina n di m". Una card corta torna com'è.
     */
    fun page(card: LensCard, index: Int): LensCard {
        if (card.full.isEmpty()) return card
        val all = pages(card.full)
        if (all.size <= 1) return card
        val i = index.coerceIn(0, all.size - 1)
        val pos = "${i + 1}/${all.size}"
        return card.copy(body = all[i], meta = if (card.meta.isEmpty()) pos else "${card.meta} · $pos")
    }

    /** Pezzi di al più [MAX_BODY_CHARS] caratteri, tagliati su un confine di parola quando si può. */
    fun pages(text: String): List<String> {
        val out = mutableListOf<String>()
        var rest = text.trim()
        while (rest.length > MAX_BODY_CHARS) {
            val cut = rest.take(MAX_BODY_CHARS)
            val space = cut.lastIndexOf(' ')
            val n = if (space > MAX_BODY_CHARS / 2) space else MAX_BODY_CHARS
            out += rest.take(n).trimEnd()
            rest = rest.drop(n).trimStart()
        }
        if (rest.isNotEmpty() || out.isEmpty()) out += rest
        return out
    }

    /** Taglia a [max] caratteri (di solito [MAX_BODY_CHARS]) su un confine di parola, con i puntini. */
    fun clip(text: String, max: Int = MAX_BODY_CHARS): String {
        if (text.length <= max) return text
        val cut = text.take(max - 3)
        val space = cut.lastIndexOf(' ')
        return (if (space > max / 2) cut.take(space) else cut).trimEnd() + "..."
    }

    // ── navigazione (DESIGN-navigazione.md 1.4 e 1.5) ──

    /** Testo della live sotto la banda della navigazione ([LensCard.Kind.NAV_STRIP]): circa due righe. */
    const val NAV_STRIP_BODY_CHARS = 100

    /** Tasto della mappa piena fino alla 0.7.2 (tolto nella 0.7.3: la mappa si chiude col medio). */
    const val NAV_HIDE = "Nascondi"

    /**
     * Banda della navigazione [strip] (fotogramma 600x150) con sotto il testo e i tasti della card
     * della live o del turno [live]. Stessa bitmap e stesso [LensCard.navSeq] della banda: due
     * composizioni uguali sono la stessa card e il pilota non le rimanda.
     */
    fun navStrip(strip: LensCard, live: LensCard): LensCard = strip.copy(
        kind = LensCard.Kind.NAV_STRIP,
        title = live.title,
        body = clip(live.body, NAV_STRIP_BODY_CHARS),
        meta = live.meta,
        icon = live.icon,
        actionLabel = live.actionLabel,
        closeLabel = live.closeLabel,
        full = "",
        tag = live.tag,
        iconKey = live.iconKey,
        imageJpeg = null,
    )

    /** Conferma fuori dalla finestra di manovra: la riga della navigazione ("Tra 300 m a destra") nel meta. */
    fun withNavLine(confirm: LensCard, navLine: String): LensCard =
        if (navLine.isBlank()) confirm else confirm.copy(meta = if (confirm.meta.isEmpty()) navLine else "$navLine · ${confirm.meta}")
}
