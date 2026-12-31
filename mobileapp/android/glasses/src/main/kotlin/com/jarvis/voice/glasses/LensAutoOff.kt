package com.jarvis.voice.glasses

/**
 * Spegnimento automatico della lente. Fase 0, T2 e T2b (12/12/2026): con una sessione display
 * aperta la lente NON si oscura e non si spegne mai da sola (la documentazione diceva 20 s e
 * 25 s), resta accesa a tempo indeterminato e consuma batteria. Quindi la spegne Jarvis: la lente
 * è accesa solo quando c'è qualcosa da mostrare.
 *  - Turno o live in corso ([update] con busy): accesa finché arrivano novità; dopo
 *    [Config.quietMs] senza novità si spegne e si riaccende alla novità successiva. Novità = la
 *    chiave di [update] cambia: nel turno la card (stato), nella live solo la frase del
 *    transcript, perché un VAD che oscilla col rumore cambierebbe di continuo la riga di stato.
 *  - A riposo: la risposta finale (o un errore) resta visibile [Config.afterTurnMs], poi si spegne.
 *    Se a riposo non c'è niente da mostrare (card null) dopo un contenuto del turno, si spegne subito:
 *    l'ultima card ("Rispondo", "Ti ascolto") non sarebbe più vera.
 *  - [dismiss] ("Chiudi", turno passato al telefono, prova della lente): spenta subito e niente
 *    riaccensione fino al prossimo ingresso dell'utente ([arm]).
 *  - [hide] (Back degli occhiali, mai arrivato in fase 0): spenta subito, si riaccende alla novità successiva;
 *    [extend] (scorrimento della card, swipe) fa ripartire il tempo.
 *
 * Solo la decisione: aprire, rimuovere il display o chiudere la sessione tocca a chi la usa.
 * Nessun tipo DAT né Android: testabile in JVM con un orologio finto.
 */
class LensAutoOff(
    private val config: () -> Config,
    private val clock: () -> Long,
) {
    data class Config(
        /** Quanto resta visibile la risposta finale dopo il ritorno a riposo. */
        val afterTurnMs: Long = DEFAULT_AFTER_TURN_MS,
        /** Turno o live: dopo quanto tempo senza novità la lente si spegne. */
        val quietMs: Long = DEFAULT_QUIET_MS,
    ) {
        companion object {
            /** Da secondi salvati nelle preferenze; valori fuori intervallo tornano al default. */
            fun ofSeconds(afterTurnS: Int, quietS: Int) = Config(
                afterTurnMs = (if (afterTurnS in AFTER_TURN_RANGE_S) afterTurnS * 1_000L else DEFAULT_AFTER_TURN_MS),
                quietMs = (if (quietS in QUIET_RANGE_S) quietS * 1_000L else DEFAULT_QUIET_MS),
            )
        }
    }

    private var content: LensCard? = null
    private var contentKey: Any? = null
    private var contentAt: Long? = null
    private var contentBusy = false
    private var dismissed = false
    /** Chiave nascosta da [hide]: la stessa novità non riaccende, una diversa sì. */
    private var hiddenKey: Any? = null
    private var hidden = false

    /**
     * Stato corrente da mostrare: [card] null = niente da mostrare, [busy] = turno o live in corso,
     * [key] = cosa conta come novità (default la card). true = novità (la lente va accesa e il
     * tempo riparte). Stessa chiave con una card diversa: la card si aggiorna (se la lente è
     * ancora accesa la si ridisegna) ma il tempo non riparte.
     */
    @Synchronized
    fun update(card: LensCard?, busy: Boolean, key: Any? = card): Boolean {
        if (dismissed) {
            clear()
            return false
        }
        if (card == null) {
            // A riposo senza risposta: l'ultima card del turno non vale più. Una risposta o un
            // errore già a riposo restano invece per il loro tempo.
            if (contentBusy || busy) clear()
            return false
        }
        if (contentAt != null && busy == contentBusy && key == contentKey) {
            content = card
            return false
        }
        if (hidden && key == hiddenKey) return false
        hidden = false
        hiddenKey = null
        content = card
        contentKey = key
        contentAt = clock()
        contentBusy = busy
        return true
    }

    /** Ingresso dell'utente (turno, live, tile): le card tornano a contare dopo un [dismiss]. */
    @Synchronized
    fun arm() {
        dismissed = false
        hidden = false
        hiddenKey = null
    }

    /** Spenta subito e niente riaccensione fino al prossimo [arm]. */
    @Synchronized
    fun dismiss() {
        dismissed = true
        hidden = false
        hiddenKey = null
        clear()
    }

    /**
     * Comando "nascondi" degli occhiali (Back): spenta subito, ma a differenza di
     * [dismiss] la novità successiva (chiave diversa) la riaccende. Niente da mostrare = no-op.
     */
    @Synchronized
    fun hide() {
        if (contentAt == null) return
        hiddenKey = contentKey
        hidden = true
        clear()
    }

    /**
     * Chi legge sta scorrendo la card (Nav su e giù): il tempo riparte da adesso, senza cambiare
     * la card. false = niente da mostrare.
     */
    @Synchronized
    fun extend(): Boolean {
        if (contentAt == null) return false
        contentAt = clock()
        return true
    }

    /** Istante in cui la lente va spenta; null = niente da mostrare. */
    @Synchronized
    fun offAt(): Long? {
        val at = contentAt ?: return null
        val c = config()
        return at + if (contentBusy) c.quietMs else c.afterTurnMs
    }

    /**
     * Prossima sveglia per lo spegnimento: [offAt] solo se è ancora nel futuro rispetto a [now].
     * Scaduto, null: [offAt] resta sull'istante passato finché non arriva una novità, e una sveglia
     * "fra 0 ms" rimessa a ogni giro faceva girare il pilota della lente senza sosta (P2 del 15/12:
     * con la navigazione circa 6000 giri al secondo dopo la prima live, 50.000 disegni all'arrivo).
     */
    @Synchronized
    fun nextWakeAt(now: Long = clock()): Long? = offAt()?.takeIf { it > now }

    /** Card da tenere sulla lente adesso; null = lente spenta. */
    @Synchronized
    fun current(now: Long = clock()): LensCard? {
        val off = offAt() ?: return null
        return if (now < off) content else null
    }

    private fun clear() {
        content = null
        contentKey = null
        contentAt = null
        contentBusy = false
    }

    companion object {
        const val DEFAULT_AFTER_TURN_MS = 8_000L
        const val DEFAULT_QUIET_MS = 15_000L

        val AFTER_TURN_RANGE_S = 3..60
        val QUIET_RANGE_S = 5..300

        /** Scelte proposte nelle impostazioni, in secondi. */
        val AFTER_TURN_CHOICES_S = listOf(5, 8, 12, 20)
        val QUIET_CHOICES_S = listOf(10, 15, 30, 60)

        /** Card di prova dell'onboarding: dopo questo tempo la lente si spegne anche senza risposta. */
        const val TEST_CARD_MS = 20_000L
    }
}
