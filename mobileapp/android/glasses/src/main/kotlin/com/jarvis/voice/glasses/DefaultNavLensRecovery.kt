package com.jarvis.voice.glasses

/**
 * [NavLensRecovery] con la regola comune della sezione 2 di DESIGN-navigazione.md (compito 8 di N0),
 * corretta dopo P1 del 15/12 (sezione 9).
 *
 * 1. Lente caduta a navigazione attiva: la navigazione va avanti, la lente è "da riaprire".
 * 2. Non si riapre mentre gli occhiali sono piegati, tolti o scollegati, durante una chiamata,
 *    subito dopo un "Hey Meta" o durante una foto ([LensBlock]). Finito il blocco si aspettano
 *    ancora [AFTER_BLOCK_MS] (chiamata finita, occhiali riaperti e indossati: "nuova sessione dopo 2 s").
 * 3. Altrimenti si riapre dopo [WAIT_IN_WINDOW_MS] (2 s) se la manovra è vicina (finestra di
 *    manovra), [WAIT_OUT_OF_WINDOW_MS] (8 s) se no: il tempo di leggere una notifica o di sentire
 *    la risposta di Meta AI. Dentro la finestra si accetta di tagliare Meta AI: vince la manovra.
 * 4. Lente "contesa": se una riapertura viene richiusa entro [QUICK_CLOSE_MS] (10 s) due volte di
 *    fila da un'altra sessione, dalla lente spenta da fuori o da un errore, si smette per
 *    [CONTESTED_MS] (60 s), fino alla prossima finestra di manovra (quella che si apre dopo) o al
 *    cambio di manovra a finestra aperta. Le cadute fisiche ([LensLossCause.DEVICE]) azzerano il
 *    conto; la chiusura di chi indossa ([LensLossCause.WEARER]) non lo tocca: in P1 il medio della
 *    Neural Band (Back di sistema, chiude l'app sugli occhiali) contava come contesa e la mappa non
 *    è più tornata.
 * 5. Nascosta (chiusura di chi indossa, pinch o tocco sulla mappa, [onHideRequested]): fino alla
 *    prossima manovra ([onManeuver]). Nascosta fuori dalla finestra: torna quando la finestra si
 *    apre. Nascosta dentro la finestra: torna al cambio di manovra anche se la finestra resta
 *    aperta (P1: passi 15, 16 e arrivo tutti sotto i 300 m, la finestra non si è mai chiusa), oppure
 *    alla riapertura della finestra dopo almeno [REARM_CLOSED_MS] chiusa sullo stesso passo (una
 *    finestra che oscilla non la riporta, un tratto lungo sì).
 * 6. Arrivo: via nascosta e contesa, riapertura senza attesa ("Sei arrivato" dura 8 s), una volta
 *    sola: una chiusura di chi indossa dopo la comparsa (medio, "Chiudi") vale fino alla fine.
 *
 * 7. Sessione finita con la lente nera fra due manovre ([onDarkLost]): la lente era già spenta, quindi
 *    niente nascosta, contesa né attesa, chiunque l'abbia chiusa.
 *
 * "Riprendi lente" ([onResumeRequested]) toglie contesa e nascosta e riapre appena non c'è un blocco
 * (con `force` anche durante il blocco "Hey Meta", per [FORCE_MS]: una caduta dentro quel tempo,
 * cioè Meta AI che chiude la lente appena riaperta dopo "Hey Meta, avvia Jarvis", non annulla la
 * riapertura e non conta per la contesa; la chiusura di chi indossa sì); un turno o una live avviati da
 * Marco ([onUserOpen]) riaprono subito senza togliere "nascosta". Una lente mai caduta (prima
 * apertura, "solo manovre" che la riaccende) si apre subito.
 *
 * Con stato. I metodi sono sincronizzati: le cadute arrivano dal collector della sessione DAT, le
 * decisioni dal pilota della lente.
 */
class DefaultNavLensRecovery : NavLensRecovery {

    private var lostAt: Long? = null
    /** Ultima comparsa della lente e se veniva da una riapertura dopo una caduta. */
    private var shownAt: Long? = null
    private var shownAfterLoss = false
    /** Riaperture richiuse entro [QUICK_CLOSE_MS], di fila, per cause che contano. */
    private var strikes = 0
    private var contestedUntil: Long? = null
    /** Finestra di manovra e manovra correnti (ultime viste). */
    private var windowOpen = false
    private var currentKey: String? = null
    private var windowClosedAt: Long? = null
    private var hiddenFlag = false
    /** Manovra e finestra al momento del "nascondi". */
    private var hiddenKey: String? = null
    private var hiddenInWindow = false
    private var arrivedSeen = false
    private var lastBlockAt: Long? = null
    private var resumeNow = false
    /** Fino a quando il blocco "Hey Meta" non vale (richiesta da "Hey Meta, avvia Jarvis"). */
    private var forceUntil = 0L
    private var lastReopenResumed = false

    /**
     * L'ultima [NavRecoveryAction.Reopen] veniva da una richiesta esplicita ("Riprendi lente", "Hey
     * Meta", arrivo, turno o live): il chiamante non aspetta il collegamento veloce.
     */
    val reopenRequested: Boolean
        @Synchronized get() = lastReopenResumed

    /** Lente nascosta fino alla prossima manovra (per [NavLensInput.hiddenUntilWindow]). */
    val hidden: Boolean
        @Synchronized get() = hiddenFlag

    /** Contesa in corso a [nowMs]: la notifica offre "Riprendi lente". */
    @Synchronized
    fun contested(nowMs: Long): Boolean = contestedUntil?.let { nowMs < it } == true

    @Synchronized
    override fun onLensLost(nowMs: Long, cause: LensLossCause) {
        val quick = shownAfterLoss && shownAt?.let { nowMs - it < QUICK_CLOSE_MS } == true
        // Riapertura forzata ("Hey Meta, avvia Jarvis" con la mappa nascosta) ancora valida
        val forced = nowMs < forceUntil
        when (cause) {
            LensLossCause.DEVICE -> strikes = 0
            // Chi indossa ha chiuso: nascosta fino alla manovra dopo, mai contesa
            LensLossCause.WEARER -> {
                hide()
                forceUntil = 0L
            }
            // Meta AI che riprende la lente subito dopo la riapertura forzata: non è una contesa
            else -> if (forced) {
                strikes = 0
            } else if (quick) {
                strikes++
                if (strikes >= STRIKES_TO_CONTEST) {
                    contestedUntil = nowMs + CONTESTED_MS
                    strikes = 0
                }
            } else {
                strikes = 0
            }
        }
        lostAt = nowMs
        shownAt = null
        shownAfterLoss = false
        resumeNow = forced && cause != LensLossCause.WEARER
    }

    /**
     * Sessione finita mentre sulla lente c'era solo il nero (medio, Meta AI, un'altra app, sessione
     * inattiva chiusa dagli occhiali): per la navigazione non è cambiato niente. Non nasconde la
     * mappa e non conta per la contesa: torna alla prossima manovra con il solito anticipo, senza
     * l'attesa dopo una caduta. Con la riapertura forzata ("Hey Meta") ancora valida si riapre subito.
     */
    @Synchronized
    fun onDarkLost(nowMs: Long) {
        lostAt = null
        shownAt = null
        shownAfterLoss = false
        resumeNow = nowMs < forceUntil
    }

    @Synchronized
    override fun onLensShown(nowMs: Long) {
        shownAfterLoss = lostAt != null
        shownAt = nowMs
        lostAt = null
        lastBlockAt = null
        resumeNow = false
        // forceUntil resta: Meta AI può chiudere la lente appena riaperta (vedi onLensLost)
    }

    @Synchronized
    override fun onResumeRequested(nowMs: Long, force: Boolean) {
        contestedUntil = null
        unhide()
        strikes = 0
        resumeNow = true
        forceUntil = if (force) nowMs + FORCE_MS else 0L
    }

    /**
     * Marco ha appena avviato qualcosa che va sulla lente (turno, live, contenuto chiesto): niente
     * attesa né contesa, si riapre appena non c'è un blocco. La lente nascosta resta nascosta per
     * la navigazione.
     */
    @Synchronized
    fun onUserOpen(nowMs: Long) {
        contestedUntil = null
        strikes = 0
        resumeNow = true
    }

    @Synchronized
    override fun onHideRequested(nowMs: Long) {
        hide()
        resumeNow = false
        forceUntil = 0L
    }

    /**
     * Manovra e finestra di manovra a [nowMs] (da ogni decisione dell'arbitro). [key] = manovra
     * corrente (null = non nota: resta l'ultima), [open] = finestra aperta, [arrived] = arrivati.
     * true = la lente era nascosta e non lo è più: il chiamante rifà la decisione dell'arbitro.
     */
    @Synchronized
    fun onManeuver(nowMs: Long, key: String?, open: Boolean, arrived: Boolean = false): Boolean {
        val opening = open && !windowOpen
        val keyChanged = key != null && currentKey != null && key != currentKey
        if (key != null) currentKey = key
        if (!open && windowOpen) windowClosedAt = nowMs
        windowOpen = open
        if (arrived) {
            // "Sei arrivato" una volta, anche nascosta o contesa; poi vale la scelta di chi indossa:
            // un medio (o "Chiudi") dopo la comparsa la nasconde davvero (P1 bis del 15/12: prima la
            // mappa tornava a ogni giro, "arrivo: la mappa nascosta torna" in ciclo)
            if (arrivedSeen) return false
            arrivedSeen = true
            contestedUntil = null
            strikes = 0
            resumeNow = true
            return unhide()
        }
        arrivedSeen = false
        // Contesa: finisce alla finestra che si apre o alla manovra nuova a finestra aperta
        if (opening || (keyChanged && open)) contestedUntil = null
        if (!hiddenFlag || !open) return false
        val otherManeuver = currentKey != hiddenKey
        val closedLongEnough = !hiddenInWindow ||
            (opening && windowClosedAt?.let { nowMs - it >= REARM_CLOSED_MS } == true)
        return if (otherManeuver || closedLongEnough) unhide() else false
    }

    /**
     * Solo la finestra (vecchia firma, senza manovra): come [onManeuver] con la manovra di prima.
     */
    @Synchronized
    fun onWindow(nowMs: Long, open: Boolean): Boolean = onManeuver(nowMs, null, open)

    @Synchronized
    override fun next(input: NavRecoveryInput): NavRecoveryAction {
        lastReopenResumed = false
        if (!input.navActive) return NavRecoveryAction.None
        val now = input.nowMs
        onManeuver(now, input.maneuverKey, input.maneuverWindow, input.arrived)
        if (input.lensUp) return NavRecoveryAction.None
        // Nascosta vale per la navigazione: una live o un contenuto che vogliono la lente la riaprono
        if (!input.wanted) return if (hiddenFlag) NavRecoveryAction.HiddenUntilWindow else NavRecoveryAction.None
        contestedUntil?.let { until ->
            if (now < until) return NavRecoveryAction.Contested(until)
            contestedUntil = null
        }
        block(input, now)?.let {
            lastBlockAt = now
            return NavRecoveryAction.Blocked(it)
        }
        if (resumeNow) {
            resumeNow = false
            lastReopenResumed = true
            return NavRecoveryAction.Reopen
        }
        val afterBlock = lastBlockAt?.plus(AFTER_BLOCK_MS) ?: 0L
        val lost = lostAt ?: return if (now >= afterBlock) NavRecoveryAction.Reopen else NavRecoveryAction.WaitUntil(afterBlock)
        val wait = if (input.maneuverWindow) WAIT_IN_WINDOW_MS else WAIT_OUT_OF_WINDOW_MS
        val at = maxOf(lost + wait, afterBlock)
        return if (now >= at) NavRecoveryAction.Reopen else NavRecoveryAction.WaitUntil(at)
    }

    @Synchronized
    override fun reset() {
        lostAt = null
        shownAt = null
        shownAfterLoss = false
        strikes = 0
        contestedUntil = null
        windowOpen = false
        currentKey = null
        windowClosedAt = null
        hiddenFlag = false
        hiddenKey = null
        hiddenInWindow = false
        arrivedSeen = false
        lastBlockAt = null
        resumeNow = false
        forceUntil = 0L
        lastReopenResumed = false
    }

    private fun hide() {
        hiddenFlag = true
        hiddenKey = currentKey
        hiddenInWindow = windowOpen
        windowClosedAt = null
    }

    /** true = era nascosta. */
    private fun unhide(): Boolean {
        val was = hiddenFlag
        hiddenFlag = false
        hiddenKey = null
        hiddenInWindow = false
        return was
    }

    private fun block(input: NavRecoveryInput, now: Long): LensBlock? = when {
        !input.glassesOpen -> LensBlock.FOLDED
        !input.linkConnected -> LensBlock.DISCONNECTED
        !input.donned -> LensBlock.DOFFED
        input.phoneCall -> LensBlock.PHONE_CALL
        input.capturing -> LensBlock.CAPTURE
        input.heyMetaGrace && now >= forceUntil -> LensBlock.HEY_META
        else -> null
    }

    companion object {
        const val WAIT_IN_WINDOW_MS = 2_000L
        const val WAIT_OUT_OF_WINDOW_MS = 8_000L
        const val AFTER_BLOCK_MS = 2_000L
        const val QUICK_CLOSE_MS = 10_000L
        const val STRIKES_TO_CONTEST = 2
        const val CONTESTED_MS = 60_000L
        /** Nascosta dentro la finestra: la stessa manovra la riporta solo dopo tanto a finestra chiusa. */
        const val REARM_CLOSED_MS = 20_000L
        /** "Hey Meta, avvia Jarvis" con la mappa nascosta: tanto senza il blocco "Hey Meta". */
        const val FORCE_MS = 10_000L
    }
}
