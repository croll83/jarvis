package com.jarvis.voice.glasses

import com.jarvis.voice.shared.HeadState

/**
 * Stato del controller degli occhiali tradotto, frame per frame, in cosa mostrare sulla lente.
 * Ricorda il turno: a riposo la card è la risposta finale (l'ultima risposta dello storico
 * arrivata durante il turno, oppure l'ultima frase della live appena chiusa); niente risposta =
 * niente card. Senza tipi del telefono né Android: lo storico arriva come identità dell'ultimo
 * elemento ([lastTurn]) più il testo della risposta.
 *
 * Errori a riposo: la WebSocket resta aperta 10 minuti dopo il turno, e un cambio di rete o un
 * riavvio dell'orchestrator portano il controller in ERROR senza che l'utente abbia fatto niente.
 * Quell'errore NON accende la lente: conta solo se chiude un turno o segue un ingresso
 * dell'utente ([userInput]) entro [errorWindowMs].
 */
class LensFrames(
    private val clock: () -> Long,
    private val errorWindowMs: () -> Long,
) {
    /**
     * [card] null = niente da mostrare; [busy] = turno o live in corso; [key] = cosa conta come
     * novità per [LensAutoOff.update]: nella live solo la frase del transcript (il cambio
     * "Ti ascolto"/"Rispondo" aggiorna la card ma non tiene accesa la lente), altrove la card.
     */
    data class Frame(val card: LensCard?, val busy: Boolean, val key: Any?)

    private var wasBusy = false
    private var sawBusy = false
    private var wasLive = false
    private var mark: Any? = null
    /** Fine dell'ultimo turno o ultimo ingresso dell'utente: apre la finestra degli errori. */
    private var activityAt: Long? = null

    /** Ingresso dell'utente (tap, tile, notifica): un errore immediato va mostrato. */
    @Synchronized
    fun userInput() {
        activityAt = clock()
    }

    @Synchronized
    fun next(
        state: HeadState,
        live: Boolean,
        line: String?,
        lineFromUser: Boolean,
        error: String?,
        lastTurn: Any?,
        lastAnswer: String?,
        lineTag: String = "",
        cancels: Boolean = false,
    ): Frame {
        val busy = live || (state != HeadState.IDLE && state != HeadState.ERROR)
        if (busy && !wasBusy) {
            mark = lastTurn
            wasLive = false
            sawBusy = true
        }
        if (!busy && wasBusy) activityAt = clock()
        if (live) wasLive = true
        wasBusy = busy
        val answer = when {
            busy || !sawBusy -> null
            wasLive -> line?.let { if (lineFromUser) "Tu: $it" else it }
            else -> lastAnswer?.takeIf { lastTurn !== mark }
        }
        val idleError = !busy && state == HeadState.ERROR
        val errorOfTurn = activityAt?.let { clock() - it < errorWindowMs() } == true
        val card = if (idleError && !errorOfTurn) null
        else LensStatus.content(state, live, line, lineFromUser, error, answer, if (live && !lineFromUser) lineTag else "", cancels)
        val key: Any? = if (live) Triple("live", line, lineFromUser) else card
        return Frame(card, busy, key)
    }
}
