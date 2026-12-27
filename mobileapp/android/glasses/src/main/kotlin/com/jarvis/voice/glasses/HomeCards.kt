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
     * tocco. [icon] = nome di un `IconName` del DAT, vuota = nessuna icona. [off] = luce spenta: il
     * pulsante ha solo il bordo, così le accese risaltano senza che cambi l'icona.
     */
    data class Row(val key: String, val label: String, val icon: String = "", val off: Boolean = false)

    const val LABEL_MAX = 34
    const val NAME_MAX = 22
    const val STATE_MAX = 20
    const val TITLE_MAX = 40
    private const val SEP = " · "

    const val CLOSE = "Chiudi"
    const val BACK = "Indietro"
    const val RETRY = "Riprova"
    const val HINT = "Pinch apre, sinistra torna o esce"
    const val HINT_CONFIRM = "Pinch conferma, sinistra no"
    const val HINT_CONFIRM_NO_CONTROLS = "Tocca Conferma o Annulla"
    const val CLOSE_QUESTION = "Chiudere Casa?"
    const val HINT_CLOSE = "Pinch chiude, sinistra no"
    const val HINT_CLOSE_NO_CONTROLS = "Tocca Chiudi o Annulla"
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
            itemOff = seen.map { it.off },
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

    /** Domanda prima di chiudere il menu dalla radice: Annulla e Chiudi. */
    fun confirmClose(id: String, title: String, focus: Int, controls: Boolean): LensCard = LensCard(
        title = title,
        meta = if (controls) HINT_CLOSE else HINT_CLOSE_NO_CONTROLS,
        kind = LensCard.Kind.CONFIRM,
        focus = focus,
        tag = confirmTag(id),
        iconKey = ICON_HOME,
        actionLabel = CLOSE,
    )

    fun loading(title: String): LensCard =
        list(PAGE_LOADING, title, LOADING, emptyList(), focus = 0, first = 0, root = true, icon = ICON_HOME)

    /** Errore senza niente da mostrare: Riprova, le altre case se si conoscono ([houses]) e Chiudi. */
    fun error(title: String, text: String, houses: List<Row>, focus: Int): LensCard =
        list(PAGE_ERROR, title, text, listOf(Row(KEY_RETRY, RETRY, ICON_RETRY)) + houses, focus, first = 0, root = true, icon = ICON_WARNING)

    const val KEY_RETRY = "riprova"

    // Icone fisse (nomi di IconName): quelle di stato, e i ripieghi se HomeIcons non conosce la mdi
    const val ICON_HOME = "HOUSE"
    const val ICON_PAGE = "CARET_RIGHT"
    const val ICON_ROOMS = "NINE_SQUARES_GRID"
    const val ICON_FAVORITES = "STAR"
    const val ICON_LIGHT = "LIGHT_BULB"
    const val ICON_SCENE = "PALETTE"
    const val ICON_CLOSED = "PADLOCK_CLOSED"
    const val ICON_OPEN = "PADLOCK_OPEN"
    const val ICON_READING = "I_CIRCLE"
    const val ICON_WARNING = "EXCLAMATION_TRIANGLE"
    const val ICON_BUSY = "CLOCK"
    const val ICON_RETRY = "TWO_ARROWS_CLOCKWISE"
}
