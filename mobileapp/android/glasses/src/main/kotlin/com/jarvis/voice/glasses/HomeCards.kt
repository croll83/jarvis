package com.jarvis.voice.glasses

/**
 * Card del menu Casa (DESIGN-casa-occhiali.md, sezione 9): da pagina, righe e fuoco a [LensCard].
 * Logica pura, come [NavPickCards]. Sono tutte liste con scelta, tranne la conferma: anche carico
 * ed errore, così il tasto in fondo e il fuoco funzionano allo stesso modo ovunque.
 *
 * Il corpo delle liste resta vuoto: non si disegna, e [LensEmphasis.needsFlash] lampeggia solo se
 * cambia il corpo.
 */
object HomeCards {

    /**
     * Una riga. [key] = cosa fa un pinch qui (id della riga e operazione, lo decide chi gestisce il
     * menu): finisce in [LensCard.itemKeys] e dice cosa c'era davvero sulla lente al momento del
     * tocco. [icon] = chiave di [LensContent.HOME_ICONS], vuota = nessuna icona.
     */
    data class Row(val key: String, val label: String, val icon: String = "")

    const val LABEL_MAX = 34
    const val NAME_MAX = 22
    const val STATE_MAX = 20
    const val TITLE_MAX = 40
    private const val SEP = " · "

    const val CLOSE = "Chiudi"
    const val BACK = "Indietro"
    const val RETRY = "Riprova"
    const val HINT = "Pinch sceglie, sinistra indietro"
    const val HINT_CONFIRM = "Pinch conferma, sinistra no"
    const val HINT_CONFIRM_NO_CONTROLS = "Tocca Conferma o Annulla"
    const val LOADING = "Leggo la casa…"

    /** Pagine speciali del tag: non sono pagine della vista. */
    const val PAGE_LOADING = "carico"
    const val PAGE_ERROR = "errore"
    private const val CONFIRM = "conf:"

    fun tag(page: String): String = LensCard.HOME_TAG_PREFIX + page
    fun confirmTag(id: String): String = LensCard.HOME_TAG_PREFIX + CONFIRM + id
    fun isHome(tag: String): Boolean = tag.startsWith(LensCard.HOME_TAG_PREFIX)
    fun isHome(card: LensCard?): Boolean = card != null && isHome(card.tag)

    /** "Lume · accesa": al più [LABEL_MAX] caratteri; se non ci sta si accorcia il nome, mai lo stato. */
    fun label(name: String, state: String): String {
        val s = NavPickCards.clip(state.trim(), STATE_MAX)
        if (s.isEmpty()) return NavPickCards.clip(name.trim(), LABEL_MAX)
        val room = minOf(NAME_MAX, LABEL_MAX - SEP.length - s.length)
        return NavPickCards.clip(name.trim(), room) + SEP + s
    }

    /**
     * Lista: [rows] sono tutte le righe, se ne vedono [HomeFocus.ROWS] da [first]. [focus] =
     * `rows.size` è il tasto in fondo, "Chiudi" alla radice ([root]) e "Indietro" altrove.
     */
    fun list(
        page: String, title: String, meta: String, rows: List<Row>, focus: Int, first: Int, root: Boolean, icon: String = "",
    ): LensCard {
        val f = focus.coerceIn(0, rows.size)
        val from = HomeFocus.first(first, f, rows.size)
        val seen = rows.drop(from).take(HomeFocus.ROWS)
        val pos = if (rows.size > HomeFocus.ROWS) "${minOf(f + 1, rows.size)}/${rows.size}" else ""
        return LensCard(
            title = NavPickCards.clip(title, TITLE_MAX),
            meta = listOf(meta, pos).filter { it.isNotEmpty() }.joinToString(SEP),
            closeLabel = if (root) CLOSE else BACK,
            kind = LensCard.Kind.LIST,
            items = seen.map { it.label },
            selectable = true,
            focus = if (f == rows.size) seen.size else f - from,
            tag = tag(page),
            iconKey = icon,
            itemIcons = seen.map { it.icon },
            itemKeys = seen.map { it.key },
            backLabel = !root,
        )
    }

    /** Conferma: in [house] sempre la casa, qui sbagliare costa. */
    fun confirm(id: String, question: String, house: String, focus: Int, controls: Boolean): LensCard = LensCard(
        title = question.trim().ifEmpty { "Confermi?" },
        body = house,
        meta = if (controls) HINT_CONFIRM else HINT_CONFIRM_NO_CONTROLS,
        icon = LensIcon.ERROR,
        kind = LensCard.Kind.CONFIRM,
        focus = focus,
        tag = confirmTag(id),
    )

    fun loading(title: String): LensCard =
        list(PAGE_LOADING, title, LOADING, emptyList(), focus = 0, first = 0, root = true, icon = ICON_HOME)

    /** Errore senza niente da mostrare: Riprova e Chiudi. */
    fun error(title: String, text: String, focus: Int): LensCard =
        list(PAGE_ERROR, title, text, listOf(Row(KEY_RETRY, RETRY)), focus, first = 0, root = true, icon = ICON_WARNING)

    const val KEY_RETRY = "riprova"

    // Chiavi delle icone, vedi LensContent.HOME_ICONS
    const val ICON_HOME = "casa"
    const val ICON_PAGE = "pagina"
    const val ICON_LIGHT = "luce"
    const val ICON_HEATER = "stufa"
    const val ICON_SCENE = "scenario"
    const val ICON_CLOSED = "chiuso"
    const val ICON_OPEN = "aperto"
    const val ICON_READING = "lettura"
    const val ICON_WARNING = "attenzione"
    const val ICON_BUSY = "attesa"
}
