package com.jarvis.voice.glasses

/**
 * Card della navigazione avviata a voce (DESIGN-nav-voce.md 3.4.3): lista dei risultati, conferma
 * "Navigazione verso ..." e "Cambio destinazione?". Logica pura, testi già pronti (distanze e
 * mezzi li formatta l'app). Tag `navpick:<pick>` per la lista, `navgo:<pick>` per la conferma: il
 * tag non cambia col mezzo, così la comparsa sulla lente (armamento del pinch) si conta una volta.
 */
object NavPickCards {

    /** Una voce della lista: [distance] già formattata ("350 m"), vuota se ignota. */
    data class Item(val n: Int, val name: String, val address: String, val distance: String)

    const val CLOSE = "Chiudi"
    const val START = "Avvia"
    const val CHANGE = "Cambia"
    const val TITLE_MAX = 40
    const val NAME_IN_ITEM = 22
    const val ITEM_MAX = 34
    const val NAME_IN_TITLE = 28

    const val HINT_LIST = "Swipe per scorrere, pinch per scegliere"
    const val HINT_LIST_NO_CONTROLS = "Tocca un risultato"
    const val HINT_CONFIRM = "Pinch avvia · swipe cambia mezzo · medio annulla"
    const val HINT_CONFIRM_NO_CONTROLS = "Tocca Avvia o Annulla"

    fun listTag(pick: String): String = LensStatus.NAV_PICK_TAG_PREFIX + pick
    fun goTag(pick: String): String = LensStatus.NAV_GO_TAG_PREFIX + pick

    /** Id della scelta dal tag di una delle sue card, null = non è una card della scelta. */
    fun pickOf(tag: String): String? = when {
        tag.startsWith(LensStatus.NAV_PICK_TAG_PREFIX) -> tag.removePrefix(LensStatus.NAV_PICK_TAG_PREFIX)
        tag.startsWith(LensStatus.NAV_GO_TAG_PREFIX) -> tag.removePrefix(LensStatus.NAV_GO_TAG_PREFIX)
        else -> null
    }.takeIf { !it.isNullOrEmpty() }

    fun isListTag(tag: String): Boolean = tag.startsWith(LensStatus.NAV_PICK_TAG_PREFIX)
    fun isGoTag(tag: String): Boolean = tag.startsWith(LensStatus.NAV_GO_TAG_PREFIX)

    /**
     * Lista dei risultati ([LensCard.Kind.LIST] con scelta). Il corpo (indirizzo e distanza della
     * voce col fuoco) va anche in testa al meta: [GlassesSession] non disegna il corpo delle liste
     * con scelta, e le voci dei pulsanti sono corte.
     */
    fun list(pick: String, query: String, items: List<Item>, focus: Int, controls: Boolean): LensCard {
        val f = focus.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val line = items.getOrNull(f)?.let { detail(it.address, it.distance) }.orEmpty()
        val hint = if (controls) HINT_LIST else HINT_LIST_NO_CONTROLS
        return LensCard(
            title = clip(capitalize(query.trim()), TITLE_MAX),
            body = line,
            meta = if (line.isEmpty()) hint else "$line\n$hint",
            icon = LensIcon.NONE,
            closeLabel = CLOSE,
            kind = LensCard.Kind.LIST,
            items = items.map(::itemLabel),
            selectable = true,
            focus = f,
            tag = listTag(pick),
            iconKey = "posto",
        )
    }

    /** "1 Farmacia Centrale · 350 m": nome al più 22 caratteri, tutto al più 34. */
    fun itemLabel(item: Item): String {
        val base = "${item.n} ${clip(item.name.trim(), NAME_IN_ITEM)}"
        val full = if (item.distance.isEmpty()) base else "$base · ${item.distance}"
        return if (full.length <= ITEM_MAX) full else full.take(ITEM_MAX)
    }

    /**
     * Conferma "Navigazione verso <nome>": pinch avvia (fuoco fisso su Avvia), swipe cambia mezzo,
     * medio o doppio tocco annullano. [minutes] null = stima ignota.
     */
    fun confirm(pick: String, name: String, address: String, modeLabel: String, minutes: Int?, distance: String, controls: Boolean): LensCard =
        LensCard(
            title = "Navigazione verso ${clip(name.trim(), NAME_IN_TITLE)}",
            body = body(modeLabel, minutes, distance, address),
            meta = if (controls) HINT_CONFIRM else HINT_CONFIRM_NO_CONTROLS,
            icon = LensIcon.CHECK,
            kind = LensCard.Kind.CONFIRM,
            actionLabel = START,
            focus = ConfirmFocus.CONFIRM,
            tag = goTag(pick),
        )

    /** "Cambio destinazione?" con la navigazione in corso verso [current]. */
    fun replace(
        pick: String, name: String, modeLabel: String, minutes: Int?, distance: String, current: String, controls: Boolean,
    ): LensCard = LensCard(
        title = "Cambio destinazione?",
        body = "Verso ${clip(name.trim(), NAME_IN_TITLE)}, ${modeLabel.lowercaseFirst()}" +
            summary(minutes, distance).let { if (it.isEmpty()) "" else " · $it" } +
            "\nOra: verso ${clip(current.trim(), NAME_IN_TITLE)}",
        meta = if (controls) HINT_CONFIRM else HINT_CONFIRM_NO_CONTROLS,
        icon = LensIcon.CHECK,
        kind = LensCard.Kind.CONFIRM,
        actionLabel = CHANGE,
        focus = ConfirmFocus.CONFIRM,
        tag = goTag(pick),
    )

    private fun body(modeLabel: String, minutes: Int?, distance: String, address: String): String {
        val s = summary(minutes, distance)
        val first = if (s.isEmpty()) modeLabel else "$modeLabel · $s"
        val addr = address.trim()
        return LensStatus.clip(if (addr.isEmpty()) first else "$first\n$addr")
    }

    /** "circa 6 min · 350 m", senza le parti ignote. */
    private fun summary(minutes: Int?, distance: String): String =
        listOfNotNull(minutes?.let { "circa $it min" }, distance.takeIf { it.isNotEmpty() }).joinToString(" · ")

    private fun detail(address: String, distance: String): String =
        listOf(address.trim(), distance).filter { it.isNotEmpty() }.joinToString(" · ")

    private fun capitalize(s: String): String = if (s.isEmpty()) s else s.substring(0, 1).uppercase() + s.substring(1)

    private fun String.lowercaseFirst(): String = if (isEmpty()) this else substring(0, 1).lowercase() + substring(1)

    /** Taglia a [max] caratteri con i puntini (tre caratteri compresi). */
    fun clip(s: String, max: Int): String = if (s.length <= max) s else s.take(max - 3).trimEnd() + "..."
}
