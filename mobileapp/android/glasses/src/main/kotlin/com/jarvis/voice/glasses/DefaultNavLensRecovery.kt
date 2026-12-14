package com.jarvis.voice.glasses

/**
 * [NavLensRecovery] con la regola comune della sezione 2 di DESIGN-navigazione.md (compito 8 di N0).
 *
 * 1. Lente caduta a navigazione attiva: la navigazione va avanti, la lente è "da riaprire".
 * 2. Non si riapre mentre gli occhiali sono piegati, tolti o scollegati, durante una chiamata,
 *    subito dopo un "Hey Meta" o durante una foto ([LensBlock]). Finito il blocco si aspettano
 *    ancora [AFTER_BLOCK_MS] (chiamata finita, occhiali riaperti e indossati: "nuova sessione dopo 2 s").
 * 3. Altrimenti si riapre dopo [WAIT_IN_WINDOW_MS] (2 s) se la manovra è vicina (finestra di
 *    manovra), [WAIT_OUT_OF_WINDOW_MS] (8 s) se no: il tempo di leggere una notifica o di sentire
 *    la risposta di Meta AI. Dentro la finestra si accetta di tagliare Meta AI: vince la manovra.
 * 4. Lente "contesa": se una riapertura viene richiusa entro [QUICK_CLOSE_MS] (10 s) due volte di
 *    fila, si smette per [CONTESTED_MS] (60 s) o fino alla prossima finestra di manovra (quella
 *    che si apre dopo). Le cadute fisiche ([LensLossCause.DEVICE]: piega, occhiali tolti) non
 *    contano.
 * 5. Chiusa da chi indossa ([LensLossCause.WEARER]) o doppio tocco ([onHideRequested]): nascosta
 *    fino alla prossima finestra di manovra (quella che si apre dopo).
 *
 * "Riprendi lente" ([onResumeRequested]) toglie contesa e nascosta e riapre appena non c'è un blocco;
 * un turno o una live avviati da Marco ([onUserOpen]) riaprono subito senza togliere "nascosta".
 * Una lente mai caduta (prima apertura, "solo manovre" che la riaccende) si apre subito.
 *
 * Con stato. I metodi sono sincronizzati: le cadute arrivano dal collector della sessione DAT, le
 * decisioni dal pilota della lente.
 */
class DefaultNavLensRecovery : NavLensRecovery {

    private var lostAt: Long? = null
    /** Ultima comparsa della lente e se veniva da una riapertura dopo una caduta. */
    private var shownAt: Long? = null
    private var shownAfterLoss = false
    /** Riaperture richiuse entro [QUICK_CLOSE_MS], di fila. */
    private var strikes = 0
    private var contestedUntil: Long? = null
    /** Contesa o nascosta valgono fino alla prossima finestra: serve vederla chiusa prima. */
    private var windowOpen = false
    private var hiddenFlag = false
    private var lastBlockAt: Long? = null
    private var resumeNow = false

    /** Lente nascosta fino alla prossima finestra di manovra (per [NavLensInput.hiddenUntilWindow]). */
    val hidden: Boolean
        @Synchronized get() = hiddenFlag

    /** Contesa in corso a [nowMs]: la notifica offre "Riprendi lente". */
    @Synchronized
    fun contested(nowMs: Long): Boolean = contestedUntil?.let { nowMs < it } == true

    @Synchronized
    override fun onLensLost(nowMs: Long, cause: LensLossCause) {
        if (cause == LensLossCause.WEARER) hiddenFlag = true
        val quick = shownAfterLoss && shownAt?.let { nowMs - it < QUICK_CLOSE_MS } == true
        when {
            cause == LensLossCause.DEVICE -> strikes = 0
            quick -> {
                strikes++
                if (strikes >= STRIKES_TO_CONTEST) {
                    contestedUntil = nowMs + CONTESTED_MS
                    strikes = 0
                }
            }
            else -> strikes = 0
        }
        lostAt = nowMs
        shownAt = null
        shownAfterLoss = false
        resumeNow = false
    }

    @Synchronized
    override fun onLensShown(nowMs: Long) {
        shownAfterLoss = lostAt != null
        shownAt = nowMs
        lostAt = null
        lastBlockAt = null
        resumeNow = false
    }

    @Synchronized
    override fun onResumeRequested(nowMs: Long) {
        contestedUntil = null
        hiddenFlag = false
        strikes = 0
        resumeNow = true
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
        hiddenFlag = true
        resumeNow = false
    }

    /**
     * Stato della finestra di manovra a [nowMs]. Alla sua apertura (da chiusa) finiscono lente
     * nascosta e contesa. true = la lente era nascosta e non lo è più: il chiamante rifà la
     * decisione dell'arbitro.
     */
    @Synchronized
    fun onWindow(nowMs: Long, open: Boolean): Boolean {
        val opening = open && !windowOpen
        windowOpen = open
        if (!opening) return false
        contestedUntil = null
        if (!hiddenFlag) return false
        hiddenFlag = false
        return true
    }

    @Synchronized
    override fun next(input: NavRecoveryInput): NavRecoveryAction {
        if (!input.navActive) return NavRecoveryAction.None
        val now = input.nowMs
        onWindow(now, input.maneuverWindow)
        if (input.lensUp) return NavRecoveryAction.None
        // Nascosta vale per la navigazione: una live o un contenuto che vogliono la lente la riaprono
        if (!input.wanted) return if (hiddenFlag) NavRecoveryAction.HiddenUntilWindow else NavRecoveryAction.None
        contestedUntil?.let { until ->
            if (now < until) return NavRecoveryAction.Contested(until)
            contestedUntil = null
        }
        block(input)?.let {
            lastBlockAt = now
            return NavRecoveryAction.Blocked(it)
        }
        if (resumeNow) {
            resumeNow = false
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
        hiddenFlag = false
        lastBlockAt = null
        resumeNow = false
    }

    private fun block(input: NavRecoveryInput): LensBlock? = when {
        !input.glassesOpen -> LensBlock.FOLDED
        !input.linkConnected -> LensBlock.DISCONNECTED
        !input.donned -> LensBlock.DOFFED
        input.phoneCall -> LensBlock.PHONE_CALL
        input.capturing -> LensBlock.CAPTURE
        input.heyMetaGrace -> LensBlock.HEY_META
        else -> null
    }

    companion object {
        const val WAIT_IN_WINDOW_MS = 2_000L
        const val WAIT_OUT_OF_WINDOW_MS = 8_000L
        const val AFTER_BLOCK_MS = 2_000L
        const val QUICK_CLOSE_MS = 10_000L
        const val STRIKES_TO_CONTEST = 2
        const val CONTESTED_MS = 60_000L
    }
}
