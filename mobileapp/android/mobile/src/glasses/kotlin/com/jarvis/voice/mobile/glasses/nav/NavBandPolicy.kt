package com.jarvis.voice.mobile.glasses.nav

/**
 * Misura della mappa sulla lente (decisione di Marco del 15/12, come la mappa nativa di Meta): nei
 * tratti dritti la mappa piccola ([NavFrameMode.small], disegnata nei primi 300 px), vicino alla
 * svolta la mappa piena.
 * Logica pura, test JVM. Tempi in `SystemClock.elapsedRealtime()`.
 *
 * Due segnali, uno basta per la piena: la finestra di manovra dell'arbitro (`ManeuverWindow`: dalla
 * 0.7.3 aperta a 20 s dalla manovra, entro 60/300/800 m, fino al passaggio della manovra più 3 s,
 * manovre vicine fuse; primi 10 s dopo avvio e ricalcolo, ricalcolo in corso; è quella
 * dell'ultima decisione, cioè del giro prima) e la manovra in arrivo del pilota ([update] `soon`:
 * la finestra si apre entro 3 s, avvio e ricalcolo; fino alla 0.7.2 40 s o 450 m, che in città con
 * manovre ogni 150-350 m tenevano la mappa sempre piena). Così il fotogramma pieno è già pronto
 * quando la finestra si apre (la lente riaperta lì non mostra prima la piccola) e il rilascio della
 * finestra per un contenuto in coda non stringe la mappa vicino alla svolta (review di `e1b17576`,
 * punti 1 e 5). GlassesLink la usa con [Config.shrinkAfterMs] di 1 s:
 *  - uno dei due: piena SUBITO (la svolta non aspetta);
 *  - finestra chiusa: piccola solo dopo [Config.shrinkAfterMs] di finestra chiusa di fila E almeno
 *    [Config.minFullMs] di mappa piena, così una finestra che si apre e si chiude per un secondo
 *    (distanza a cavallo della soglia, rilascio della finestra per un contenuto in coda) non fa
 *    saltare la misura avanti e indietro;
 *  - spenta ([update] con `enabled` falso), fuori dalla guida (calcolo, errore, arrivo: "Sei
 *    arrivato" vuole la card piena): sempre piena.
 * Alla prima risposta di una navigazione con la finestra chiusa (lente riaperta a metà di un
 * rettilineo) si parte piccoli senza attesa.
 *
 * Il DAT non ha animazioni né aggiornamenti parziali (ogni `sendContent` sostituisce lo schermo):
 * il cambio è un fotogramma solo. Per non farlo sembrare un salto la banda in alto (freccia,
 * distanza, via) resta identica nei primi 150 px delle due misure e cambia solo la mappa sotto.
 */
class NavBandPolicy(private val config: Config = Config()) {

    data class Config(
        val shrinkAfterMs: Long = 4_000L,
        val minFullMs: Long = 8_000L,
    )

    private var small: Boolean? = null
    private var fullSince = 0L
    private var closedSince: Long? = null

    /** Cambi di misura da [reset] (per i log e i test). */
    var changes = 0
        private set

    /**
     * true = mappa piccola adesso. [window] = finestra di manovra aperta (ultima decisione
     * dell'arbitro); [soon] = manovra in arrivo (anticipa la finestra); [guiding] = guida in corso
     * (non calcolo, errore, arrivo).
     */
    fun update(nowMs: Long, enabled: Boolean, guiding: Boolean, window: Boolean, soon: Boolean = false): Boolean {
        val near = window || soon
        if (!near) closedSince = closedSince ?: nowMs else closedSince = null
        val before = small
        val now = when {
            !enabled || !guiding || near -> false
            before == null -> true
            before -> true
            else -> nowMs - (closedSince ?: nowMs) >= config.shrinkAfterMs && nowMs - fullSince >= config.minFullMs
        }
        if (!now && before != false) fullSince = nowMs
        if (before != null && before != now) changes++
        small = now
        return now
    }

    /** Ultima risposta (false prima della prima). */
    val current: Boolean get() = small == true

    /** Fine o inizio di una navigazione. */
    fun reset() {
        small = null
        fullSince = 0L
        closedSince = null
        changes = 0
    }
}
