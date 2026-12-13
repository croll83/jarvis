package com.jarvis.voice.glasses

/**
 * Fuoco della card di conferma sulla lente (DESIGN-fase3-4.md, 4.3): due pulsanti, "Annulla"
 * ([CANCEL], fuoco iniziale) e "Conferma" ([CONFIRM]). Con i comandi degli occhiali lo swipe sposta
 * il fuoco (sinistra = Annulla, destra = Conferma, su e giù lo scambiano), il tocco attiva il
 * pulsante col fuoco, il doppio tocco vale "no". Confermare chiede sempre due gesti. Solo la
 * decisione, testabile in JVM.
 */
object ConfirmFocus {
    const val CANCEL = 0
    const val CONFIRM = 1
    const val INITIAL = CANCEL

    fun onNav(focus: Int, direction: GlassesInput.Direction): Int = when (direction) {
        GlassesInput.Direction.LEFT -> CANCEL
        GlassesInput.Direction.RIGHT -> CONFIRM
        GlassesInput.Direction.UP, GlassesInput.Direction.DOWN -> if (focus == CANCEL) CONFIRM else CANCEL
    }

    /** Tocco singolo (Select): true = "sì" (fuoco su Conferma). */
    fun onSelect(focus: Int): Boolean = focus == CONFIRM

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
