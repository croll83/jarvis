package com.jarvis.voice.glasses

/**
 * Aggiornamenti della lente che si notano. Una card che cambia solo il testo (stessa intestazione,
 * stessa icona: la frase nuova della live, la risposta che arriva) si perde facilmente con la lente
 * a lato del campo visivo (Marco, fase 0). Prima di una card così si manda per [FLASH_MS] la stessa
 * card senza testo né icona ([LensStatus.blank]): il lampeggio richiama l'occhio. Se cambiano
 * titolo o icona (ascolto, penso, microfono spento, errore) il cambio si vede già e il lampeggio
 * non serve. Solo la decisione: testabile in JVM.
 */
object LensEmphasis {

    /** Durata del fotogramma vuoto prima della card nuova. */
    const val FLASH_MS = 250L

    /**
     * true = prima di [next] va un fotogramma vuoto. [shown] = card ora sulla lente (null = lente
     * appena accesa: l'accensione si nota da sola). [novelty] = contenuto nuovo per
     * [LensAutoOff.update] (non basta un cambio di stato del VAD); [userScroll] = cambio di pagina
     * chiesto dall'utente, che sta già guardando.
     */
    fun needsFlash(shown: LensCard?, next: LensCard, novelty: Boolean, userScroll: Boolean): Boolean {
        if (shown == null || !novelty || userScroll) return false
        if (next.title != shown.title || next.icon != shown.icon) return false
        return next.body != shown.body
    }
}
