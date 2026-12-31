package com.jarvis.voice.glasses

/**
 * Fuoco della card di conferma sulla lente (DESIGN-fase3-4.md, 4.3): due pulsanti, "Annulla"
 * ([CANCEL]) e "Conferma" ([CONFIRM], fuoco iniziale). Con i comandi degli occhiali lo swipe sposta
 * il fuoco (sinistra = Annulla, destra = Conferma, su e giù lo scambiano), il tocco attiva il
 * pulsante col fuoco, il doppio tocco vale "no". Confermare chiede un solo gesto (un pinch o un
 * tocco, decisione di Marco del 14/12): la card compare solo per i comandi L3, che l'hub ha già
 * annunciato a voce, e annullare resta a un gesto (doppio tocco, oppure swipe su Annulla e tocco).
 * Solo la decisione, testabile in JVM.
 */
object ConfirmFocus {
    const val CANCEL = 0
    const val CONFIRM = 1
    const val INITIAL = CONFIRM

    fun onNav(focus: Int, direction: GlassesInput.Direction): Int = when (direction) {
        GlassesInput.Direction.LEFT -> CANCEL
        GlassesInput.Direction.RIGHT -> CONFIRM
        GlassesInput.Direction.UP, GlassesInput.Direction.DOWN -> if (focus == CANCEL) CONFIRM else CANCEL
    }

    /**
     * Dopo la comparsa della card sulla lente (non dall'arrivo della richiesta), per questo tempo un
     * tocco singolo dei comandi degli occhiali non vale come risposta: un pinch fatto per la card di
     * prima confermerebbe un comando mai letto. Prima della comparsa, o con un avviso davanti, il
     * tocco singolo non vale affatto (lo decide chi sa cosa c'è sulla lente).
     */
    const val ARM_MS = 800L

    /**
     * Dopo una risposta data con un gesto, per questo tempo un tocco singolo è l'eco di quel gesto
     * (pinch arrivato anche come onClick, secondo tocco di un doppio lento): si ignora invece di
     * diventare il tocco normale della live (microfono muto).
     */
    const val ECHO_MS = 1_000L

    /** Tocco singolo (Select): true = "sì" (fuoco su Conferma). */
    fun onSelect(focus: Int): Boolean = focus == CONFIRM

    /** Tocco singolo arrivato [sinceShownMs] dopo la comparsa della card (negativo = prima): troppo presto, si ignora. */
    fun tooEarly(sinceShownMs: Long): Boolean = sinceShownMs < ARM_MS

    /**
     * Il tocco singolo vale come risposta: la card è sulla lente adesso ([cardOnLens]: ultima card
     * mandata, sessione pronta, nessun avviso davanti), è comparsa a [shownAtMs] (0 = mai) e il
     * tocco è arrivato ([tapAtMs]) almeno [ARM_MS] dopo.
     */
    fun acceptsSingleTap(cardOnLens: Boolean, shownAtMs: Long, tapAtMs: Long): Boolean =
        cardOnLens && shownAtMs > 0L && !tooEarly(tapAtMs - shownAtMs)

    /** Doppio tocco: sempre "no". */
    fun onDoubleTap(): Boolean = false

    /** `source` di `confirm_reply` dal nome dell'InputSource; null = onClick del pulsante. */
    fun sourceOf(inputSource: String?): String = when (inputSource) {
        null -> "lens_click"
        "NEURAL_BAND" -> "neural_band"
        else -> "touchpad"
    }
}

/** Fuoco di una lista con scelta sulla lente: su e sinistra = voce precedente, giù e destra = successiva. */
object ListFocus {
    fun onNav(focus: Int, direction: GlassesInput.Direction, size: Int): Int {
        if (size <= 0) return 0
        val d = when (direction) {
            GlassesInput.Direction.UP, GlassesInput.Direction.LEFT -> -1
            GlassesInput.Direction.DOWN, GlassesInput.Direction.RIGHT -> 1
        }
        return (focus + d).coerceIn(0, size - 1)
    }
}
