package com.jarvis.voice.mobile.glasses.nav

/**
 * Lente nera della navigazione ([NavPrefs.darkBetweenManeuvers], prova su strada del 16/12): quello
 * che non decide l'arbitro.
 *  - **Coda dopo la fine**: all'Idle la sessione si chiuderebbe subito e gli occhiali mostrerebbero la
 *    home di Meta. Se sulla lente c'era "Sei arrivato", o era già nera, resta nera per
 *    [Config.tailMs], poi si chiude. [NON VERIFICATO] che dopo la coda la home resti spenta: il log
 *    dice quando la coda finisce.
 *  - **Prima mappa dopo il nero**: la sessione è già aperta ma il collegamento è sceso a LOW, dove un
 *    fotogramma costa secondi. Di solito l'anticipo di [NavLinkPolicy] basta; senza (Hey Meta,
 *    ricalcolo, stima saltata) si aspetta il collegamento veloce al più [Config.mapHoldMs].
 *  - **Card nera non mandata**: si riprova dopo [Config.retryMs], e dopo [Config.maxFails] di fila si
 *    chiude la sessione come prima: meglio la home per 20 s che una mappa ferma sulla lente.
 *  - **Nero che non serve a nessuno** ([idle]): fermi da [Config.stillMs] (auto parcheggiata lontano
 *    dalla destinazione, navigazione dimenticata) o occhiali tolti da [Config.unwornMs]. Prima del
 *    nero a qualunque distanza la sessione era già chiusa; tenerla per ore toglierebbe tasto foto,
 *    touchpad e notifiche di Meta. Chiusa non si riapre per il nero, la mappa torna come sempre.
 *
 * Logica pura (test JVM), un thread solo (il pilota della lente). Tempi in `elapsedRealtime`.
 */
class NavDarkPolicy(private val config: Config = Config()) {

    data class Config(
        val tailMs: Long = 40_000L,
        val mapHoldMs: Long = 2_000L,
        /** Il collegamento veloce deve esserlo da tanto (il cambio costa mezzo secondo di scollegamento). */
        val linkStableMs: Long = 500L,
        val retryMs: Long = 1_000L,
        val maxFails: Int = 3,
        /** La mappa si ridisegna tanto prima di tornare sulla lente (tile da scaricare). */
        val drawLeadS: Int = 3,
        /** Fermi da tanto (meno di [stillM] metri di spostamento): la lente nera si lascia. Oltre una coda o un semaforo. */
        val stillMs: Long = 5 * 60_000L,
        val stillM: Int = 50,
        /** Occhiali tolti da tanto (un DOFFED di passaggio non conta). */
        val unwornMs: Long = 10_000L,
    )

    private var tailUntil: Long? = null
    private var holdSince: Long? = null
    private var fails = 0
    private var retryAt = 0L
    private var stillFrom: GeoPoint? = null
    private var stillSince: Long? = null
    private var unwornSince: Long? = null

    /** L'ultima risposta di [idle]: anche il collegamento veloce non si chiede in anticipo. */
    var idle = false
        private set

    // ── coda dopo la fine ──

    /**
     * Navigazione finita. [enabled] = preferenza accesa, "solo vicino alle manovre", non "Solo voce";
     * [lensUp] = sessione pronta; [arrivalShown] = sulla lente c'era "Sei arrivato"; [dark] = era
     * nera. Ritorna la fine della coda, null = nessuna coda.
     */
    fun onNavEnded(nowMs: Long, enabled: Boolean, lensUp: Boolean, arrivalShown: Boolean, dark: Boolean): Long? {
        tailUntil = if (enabled && lensUp && (arrivalShown || dark)) nowMs + config.tailMs else null
        return tailUntil
    }

    /**
     * Coda ancora valida. Finisce allo scadere o appena la sessione non è più pronta ([lensUp]): mai
     * riaprire, né riagganciare, una sessione per il nero.
     */
    fun tail(nowMs: Long, lensUp: Boolean): Boolean {
        val until = tailUntil ?: return false
        if (lensUp && nowMs < until) return true
        tailUntil = null
        return false
    }

    fun endTail() {
        tailUntil = null
    }

    // ── prima mappa dopo il nero ──

    /**
     * true = aspettare ancora prima di mandare la mappa. [fastSinceMs] = da quando il collegamento è
     * veloce (0 = non lo è); [possible] = il collegamento veloce si può avere (preferenza, non
     * rifiutato, non all'arrivo).
     */
    fun holdMap(nowMs: Long, fastSinceMs: Long, possible: Boolean): Boolean {
        if (!possible || (fastSinceMs > 0 && nowMs - fastSinceMs >= config.linkStableMs)) return false
        val since = holdSince ?: nowMs.also { holdSince = it }
        return nowMs - since < config.mapHoldMs
    }

    /** La mappa non serve più: la prossima volta l'attesa riparte da capo. */
    fun cancelHold() {
        holdSince = null
    }

    // ── nero che non serve a nessuno ──

    /**
     * Da chiamare a ogni giro con la lente nera fra due manovre: [worn] = occhiali indossati (null =
     * non si sa), [point] = posizione (null = nessuna: in un garage vale come fermi). true = lasciare
     * la sessione.
     */
    fun idle(nowMs: Long, worn: Boolean?, point: GeoPoint?): Boolean {
        unwornSince = if (worn == false) unwornSince ?: nowMs else null
        val from = stillFrom
        if (stillSince == null || (point != null && (from == null || NavModeRule.distanceM(from, point) > config.stillM))) {
            stillFrom = point
            stillSince = nowMs
        }
        idle = nowMs - (stillSince ?: nowMs) >= config.stillMs || unwornSince?.let { nowMs - it >= config.unwornMs } == true
        return idle
    }

    /** Serve di nuovo qualcosa sulla lente: al prossimo nero si riparte a contare. */
    fun notDark() {
        stillFrom = null
        stillSince = null
        unwornSince = null
        idle = false
    }

    // ── invii della card nera ──

    /** La card nera si può mandare adesso (dopo un invio fallito si aspetta). */
    fun canSendDark(nowMs: Long): Boolean = nowMs >= retryAt

    /** Invio della card nera fallito a [nowMs]; true = troppi di fila, chiudere la sessione. */
    fun onDarkFailed(nowMs: Long): Boolean {
        fails++
        retryAt = nowMs + config.retryMs
        if (fails < config.maxFails) return false
        fails = 0
        return true
    }

    /** Una card qualsiasi è arrivata sulla lente. */
    fun onShown() {
        fails = 0
        retryAt = 0L
        holdSince = null
    }

    /** Navigazione nuova. */
    fun reset() {
        tailUntil = null
        notDark()
        onShown()
    }

    companion object {
        /**
         * Tratto nero senza mappa da disegnare: la manovra è lontana ([untilOpenS] = secondi
         * all'apertura della finestra, null = ignoti) oltre l'anticipo con cui la mappa torna.
         */
        fun mapFar(untilOpenS: Int?, reopenLeadS: Int, drawLeadS: Int = Config().drawLeadS): Boolean =
            untilOpenS == null || untilOpenS > reopenLeadS + drawLeadS
    }
}
