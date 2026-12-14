package com.jarvis.voice.glasses

/**
 * Aggiornamenti della lente che si notano. Una card che cambia solo il testo (stessa intestazione,
 * stessa icona: la frase nuova della live, la risposta che arriva) si perde facilmente con la lente
 * a lato del campo visivo (Marco, fase 0). Prima di una card così si manda per [FLASH_MS] la stessa
 * card senza testo né icona ([LensStatus.blank]): il lampeggio richiama l'occhio. Se cambiano
 * titolo o icona (ascolto, penso, microfono spento, errore) il cambio si vede già e il lampeggio
 * non serve. Mai per le card di navigazione ([LensCard.isNav]). Solo la decisione: testabile in JVM.
 */
object LensEmphasis {

    /** Durata del fotogramma vuoto prima della card nuova. */
    const val FLASH_MS = 250L

    /**
     * true = prima di [next] va un fotogramma vuoto. [shown] = card ora sulla lente (null = lente
     * appena accesa: l'accensione si nota da sola). [novelty] = contenuto nuovo per
     * [LensAutoOff.update] (non basta un cambio di stato del VAD); [userScroll] = cambio di pagina
     * chiesto dall'utente, che sta già guardando. [continuation] = la card nuova continua la frase
     * del modello dello stesso turno (frasi per la lente, C1): chi legge segue già, niente lampeggio.
     */
    fun needsFlash(shown: LensCard?, next: LensCard, novelty: Boolean, userScroll: Boolean, continuation: Boolean = false): Boolean {
        if (shown == null || !novelty || userScroll || continuation) return false
        // Navigazione: un fotogramma al secondo, il lampeggio sarebbe uno sfarfallio (DESIGN-navigazione.md 1.4)
        if (next.isNav || shown.isNav) return false
        if (next.title != shown.title || next.icon != shown.icon) return false
        return next.body != shown.body
    }

    /** Due card della live con le frasi del modello dello stesso turno ([LensStatus.turnTag]). */
    fun isContinuation(shown: LensCard?, next: LensCard): Boolean =
        shown != null && next.tag.startsWith("turn:") && shown.tag == next.tag
}
