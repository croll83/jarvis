package com.jarvis.voice.mobile.glasses

/**
 * Ingresso in attesa del service col microfono (tile, pulsanti della home durante il riarmo) e
 * sua convivenza con l'azione della notifica. Solo logica, per la JVM.
 *
 * Il problema: il tocco di "Occhiali: parla" o "Occhiali: live" riarma il service, il riarmo fa
 * partire l'ingresso in attesa e subito dopo arriva l'ingresso della notifica, che a turno o live
 * in corso vale come un tocco e chiuderebbe quello appena partito. Quindi:
 *  - un avvio riuscito, da qualunque ingresso, scarta quello in attesa ([onStarted]);
 *  - l'ingresso della notifica che arriva entro [echoMs] da un avvio dell'attesa, con turno o live
 *    in corso, è la stessa intenzione e non fa niente ([notificationIsEcho]).
 * Sincronizzata: gli ingressi arrivano dal thread principale e dal loop dei comandi.
 */
class PendingStart<M : Any>(
    private val ttlMs: Long,
    private val echoMs: Long,
    private val clock: () -> Long,
) {
    private var pending: Pair<M, Long>? = null
    private var startedFromPendingAt: Long? = null

    /** Ingresso da avviare appena c'è il service col microfono. */
    @Synchronized
    fun park(mode: M) {
        pending = mode to clock()
    }

    /**
     * Ingresso in attesa da avviare adesso (null = nessuno, o scaduto); lo toglie dall'attesa. Se
     * [ready] dice che non è ancora il momento resta in attesa.
     */
    @Synchronized
    fun take(ready: (M) -> Boolean = { true }): M? {
        val (mode, at) = pending ?: return null
        if (!ready(mode)) return null
        pending = null
        val now = clock()
        if (now - at >= ttlMs) return null
        startedFromPendingAt = now
        return mode
    }

    /** Un turno o una live sono partiti: l'ingresso in attesa non serve più. */
    @Synchronized
    fun onStarted() {
        pending = null
    }

    /**
     * L'azione della notifica arriva con [busy] (turno o live in corso): true = è l'eco di un
     * ingresso in attesa appena avviato dal riarmo, da non trattare come un tocco.
     */
    @Synchronized
    fun notificationIsEcho(busy: Boolean): Boolean {
        val at = startedFromPendingAt ?: return false
        return busy && clock() - at < echoMs
    }
}
