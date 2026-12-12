package com.jarvis.voice.glasses

/**
 * Apertura della sessione quando gli occhiali non sono ancora pronti. Misura della fase 0 (T1,
 * 12/12/2026): subito dopo la registrazione il link è ancora CONNECTING e createSession risponde
 * NO_ELIGIBLE_DEVICE; circa 0,5 s dopo il link è CONNECTED (arrivano batteria e firmware) e la
 * sessione parte in 134 ms. Quindi:
 *  1. si aspetta un paio di occhiali idonei ([eligible]) per al più [DEVICE_WAIT_MS];
 *  2. createSession si ripete su NO_ELIGIBLE_DEVICE con attesa breve e crescente ([backoff]),
 *     per al più [RETRY_WINDOW_MS].
 * Nessun tipo DAT qui: testabile in JVM con un orologio finto.
 */
object ConnectRetry {

    /** Attesa massima del link CONNECTED prima di provare comunque createSession. */
    const val DEVICE_WAIT_MS = 8_000L

    /** Finestra dei tentativi di createSession su NO_ELIGIBLE_DEVICE. */
    const val RETRY_WINDOW_MS = 6_000L

    /** Attese tra un tentativo e l'altro: la prima copre il mezzo secondo misurato in T1. */
    private val BACKOFF_MS = longArrayOf(250, 500, 1_000, 1_500)

    /** Occhiali su cui una sessione può partire: link CONNECTED e non piegati (cerniera ignota = va bene). */
    fun eligible(g: GlassesInfo): Boolean = g.link == GlassesLinkState.CONNECTED && g.hingeOpen != false

    fun anyEligible(devices: Collection<GlassesInfo>): Boolean = devices.any(::eligible)

    /** Attesa dopo il tentativo numero [attempt] (da 0): 250, 500, 1000, poi 1500 ms. */
    fun backoff(attempt: Int): Long = BACKOFF_MS[attempt.coerceIn(0, BACKOFF_MS.size - 1)]

    /** Esito di un tentativo. */
    sealed interface Attempt<out T> {
        data class Ok<T>(val value: T) : Attempt<T>
        /** Errore transitorio (occhiali non ancora collegati): si riprova se c'è tempo. */
        data class Retry(val reason: String) : Attempt<Nothing>
        /** Errore definitivo: niente altri tentativi. */
        data class Fail(val reason: String) : Attempt<Nothing>
    }

    /**
     * Esegue [block] finché non dà [Attempt.Ok] o [Attempt.Fail], o finché la prossima attesa
     * uscirebbe da [windowMs]: in quel caso torna l'ultimo [Attempt.Retry]. [onWait] riceve
     * numero del tentativo fallito e attesa, prima di [sleep].
     */
    suspend fun <T> retry(
        windowMs: Long,
        clock: () -> Long,
        sleep: suspend (Long) -> Unit,
        onWait: (attempt: Int, waitMs: Long) -> Unit = { _, _ -> },
        block: suspend (attempt: Int) -> Attempt<T>,
    ): Attempt<T> {
        val deadline = clock() + windowMs
        var n = 0
        while (true) {
            val r = block(n)
            if (r !is Attempt.Retry) return r
            val wait = backoff(n)
            if (clock() + wait > deadline) return r
            onWait(n, wait)
            sleep(wait)
            n++
        }
    }
}
