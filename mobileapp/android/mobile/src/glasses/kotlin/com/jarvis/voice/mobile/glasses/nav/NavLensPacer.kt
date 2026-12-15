package com.jarvis.voice.mobile.glasses.nav

/**
 * Ritmo degli invii della mappa alla lente e ritardo stimato (DESIGN-navigazione.md, sezione 9).
 * Logica pura, test JVM. Tempi in `SystemClock.elapsedRealtime()`.
 *
 * P1 del 15/12: un fotogramma da 23-37 KiB impiegava 4-5 s col collegamento lento e 0,5-0,9 s con
 * quello veloce. Il pilota aspettava `1000 - durata dell'invio`, cioè niente: mandava di continuo,
 * la coda del DAT non si svuotava mai (il fotogramma scaduto a 5 s viene trasmesso lo stesso) e la
 * lente mostrava 300 m mentre il telefono ne diceva 80. Qui:
 *  - cadenza dalla mediana degli ultimi [Config.window] invii, timeout compresi: sotto
 *    [Config.fastP50Ms] due al secondo, sotto [Config.okP50Ms] uno al secondo, altrimenti uno ogni
 *    [Config.slowIntervalMs]; comunque mai meno di [Config.gapFactor] volte la mediana, contato
 *    dall'inizio dell'invio, e mai uno appena finito l'altro ([minGapMs]);
 *  - dopo un timeout (invio fallito dopo almeno [Config.timeoutMs]) [Config.pauseAfterTimeoutMs]
 *    senza invii, poi solo il fotogramma più recente (lo sceglie il pilota);
 *  - modalità ridotta ([reduced]) con [Config.reducedTimeouts] timeout di fila o mediana sopra
 *    [Config.reducedP50Ms]: fotogramma più piccolo e cadenza lenta; esce sotto
 *    [Config.reducedExitP50Ms] senza timeout;
 *  - ritardo stimato [latencyMs] (mediana degli invii riusciti, al più [Config.leadMaxMs]) per
 *    disegnare la posizione dove sarà quando il fotogramma arriva ([leadMs]);
 *  - sessione da ricreare ([shouldRecreate]) se la mediana resta sopra [Config.recreateP50Ms] per
 *    [Config.recreateAfterMs], al più [Config.recreateMax] volte e non più spesso di
 *    [Config.recreateCooldownMs].
 *
 * Soglie [NON VERIFICATO] fuori da P1, da tarare in P2. Un thread solo (il pilota della lente).
 */
class NavLensPacer(private val config: Config = Config()) {

    data class Config(
        val window: Int = 5,
        val fastP50Ms: Long = 500,
        val okP50Ms: Long = 1_000,
        val fastIntervalMs: Long = 500,
        val okIntervalMs: Long = 1_000,
        val slowIntervalMs: Long = 2_000,
        val gapFactor: Double = 1.25,
        val minGapMs: Long = 100,
        val timeoutMs: Long = 4_500,
        val pauseAfterTimeoutMs: Long = 3_000,
        val reducedP50Ms: Long = 1_500,
        val reducedExitP50Ms: Long = 1_200,
        val reducedTimeouts: Int = 2,
        val leadMaxMs: Long = 3_000,
        /** Ritardo iniziale senza misure: collegamento veloce, lento, sconosciuto. */
        val fastLinkLatencyMs: Long = 600,
        val slowLinkLatencyMs: Long = 3_000,
        val unknownLatencyMs: Long = 1_000,
        val recreateP50Ms: Long = 2_500,
        val recreateAfterMs: Long = 20_000,
        val recreateCooldownMs: Long = 120_000,
        val recreateMax: Int = 3,
        /** Misure minime per decidere ridotta o ricreazione. */
        val minSamples: Int = 3,
    )

    /** Ultimi invii (riusciti e timeout, con la loro durata) per la cadenza. */
    private val recent = ArrayDeque<Long>()
    /** Ultimi invii riusciti, per il ritardo. */
    private val recentOk = ArrayDeque<Long>()
    private var lastStartMs: Long? = null
    private var lastEndMs = 0L
    private var lastDurationMs = 0L
    private var pauseUntil = 0L
    private var timeoutsInRow = 0
    private var slowSince: Long? = null
    private var lastRecreateAt: Long? = null
    private var defaultLatencyMs = config.unknownLatencyMs

    /** Ricreazioni della sessione fatte in questa navigazione. */
    var recreations = 0
        private set

    /** Modalità ridotta in corso. */
    var reduced = false
        private set

    /** Timeout di fila (per i log). */
    val timeouts: Int get() = timeoutsInRow

    /**
     * Fine di un invio di un fotogramma di navigazione partito a [startMs], durato [durationMs].
     * true = la modalità ridotta è cambiata (per il log).
     */
    fun onSend(startMs: Long, durationMs: Long, ok: Boolean): Boolean {
        val d = durationMs.coerceAtLeast(0)
        lastStartMs = startMs
        lastEndMs = startMs + d
        lastDurationMs = d
        val timeout = !ok && d >= config.timeoutMs
        if (ok || timeout) push(recent, d)
        if (ok) {
            push(recentOk, d)
            timeoutsInRow = 0
        } else if (timeout) {
            timeoutsInRow++
            pauseUntil = lastEndMs + config.pauseAfterTimeoutMs
        }
        val p = p50()
        slowSince = if (p != null && recent.size >= config.minSamples && p >= config.recreateP50Ms) slowSince ?: startMs else null
        val wasReduced = reduced
        reduced = when {
            timeoutsInRow >= config.reducedTimeouts -> true
            p == null || recent.size < config.minSamples -> reduced
            p > config.reducedP50Ms -> true
            reduced && (p >= config.reducedExitP50Ms || timeoutsInRow > 0) -> true
            else -> false
        }
        return reduced != wasReduced
    }

    /** Mediana degli ultimi invii (timeout compresi), null senza misure. */
    fun p50(): Long? = median(recent)

    /** Periodo fra due fotogrammi, contato dall'inizio dell'invio. */
    fun intervalMs(): Long {
        val p = p50() ?: return config.okIntervalMs
        val target = when {
            p < config.fastP50Ms -> config.fastIntervalMs
            p < config.okP50Ms -> config.okIntervalMs
            else -> config.slowIntervalMs
        }
        return maxOf(target, (p * config.gapFactor).toLong())
    }

    /** Pausa minima dalla fine dell'ultimo invio: mai uno subito dietro l'altro. */
    fun minGapMs(): Long = maxOf(config.minGapMs, (lastDurationMs * (config.gapFactor - 1.0)).toLong())

    /** Primo istante in cui un fotogramma nuovo può partire (0 = subito, nessun invio finora). */
    fun nextSendAt(): Long {
        val start = lastStartMs ?: return 0L
        return maxOf(start + intervalMs(), lastEndMs + minGapMs(), pauseUntil)
    }

    /** Ritardo stimato fra l'inizio dell'invio e il fotogramma sulla lente. */
    fun latencyMs(): Long = (median(recentOk) ?: defaultLatencyMs).coerceIn(0, config.leadMaxMs)

    /**
     * Quanto avanti disegnare: ritardo più metà del periodo, così il fotogramma è giusto a metà del
     * tempo in cui resta sulla lente.
     */
    fun leadMs(): Long = latencyMs() + intervalMs() / 2

    /** Sessione da ricreare adesso? Il chiamante poi chiama [onRecreated]. */
    fun shouldRecreate(nowMs: Long): Boolean {
        val since = slowSince ?: return false
        if (recreations >= config.recreateMax) return false
        if (nowMs - since < config.recreateAfterMs) return false
        val last = lastRecreateAt
        return last == null || nowMs - last >= config.recreateCooldownMs
    }

    /** Sessione ricreata: misure da capo (collegamento e coda nuovi). */
    fun onRecreated(nowMs: Long) {
        lastRecreateAt = nowMs
        recreations++
        clearSamples()
    }

    /**
     * Il collegamento è cambiato (veloce = MEDIUM o HIGH, lento = LOW, null = non si sa): le misure
     * di prima non valgono più, il ritardo riparte da un valore per quel collegamento.
     */
    fun onLinkChanged(fast: Boolean?) {
        defaultLatencyMs = when (fast) {
            true -> config.fastLinkLatencyMs
            false -> config.slowLinkLatencyMs
            null -> config.unknownLatencyMs
        }
        clearSamples()
    }

    /** Fine navigazione. */
    fun reset() {
        clearSamples()
        lastRecreateAt = null
        recreations = 0
        defaultLatencyMs = config.unknownLatencyMs
    }

    private fun clearSamples() {
        recent.clear()
        recentOk.clear()
        lastStartMs = null
        lastEndMs = 0L
        lastDurationMs = 0L
        pauseUntil = 0L
        timeoutsInRow = 0
        slowSince = null
        reduced = false
    }

    private fun push(q: ArrayDeque<Long>, v: Long) {
        q.addLast(v)
        while (q.size > config.window) q.removeFirst()
    }

    private fun median(q: ArrayDeque<Long>): Long? {
        if (q.isEmpty()) return null
        val s = q.sorted()
        return s[(s.size - 1) / 2]
    }
}
