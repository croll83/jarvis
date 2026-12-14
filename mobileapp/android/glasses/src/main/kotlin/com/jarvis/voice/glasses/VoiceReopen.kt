package com.jarvis.voice.glasses

/** Stato del canale delle invocazioni vocali ("Hey Meta, apri Jarvis"), senza tipi DAT. */
enum class VoiceChannelState {
    /** DAT non ancora inizializzato (manca il permesso Bluetooth). */
    OFF,
    /** Jarvis non registrata in Meta AI: Meta AI manda le invocazioni solo alle app registrate. */
    WAITING_REGISTRATION,
    /** Canale in apertura (SessionState.STARTING). */
    STARTING,
    /** In ascolto delle invocazioni (SessionState.STARTED). */
    LISTENING,
    /** Nessun paio di occhiali collegato (SessionState.STOPPED): il canale si riaggancia da solo. */
    NO_DEVICE,
    /** Canale caduto per un errore: si riapre dopo l'attesa di [VoiceReopen]. */
    REOPENING,
}

/**
 * Attese tra una riapertura e l'altra del canale delle invocazioni vocali. Come l'esempio
 * ufficiale BirdSpotter (DatGlassesVoiceRepository, commit ac96bd4): un errore sul canale non
 * chiude il flusso delle invocazioni, quindi lo si chiude e se ne apre uno nuovo; l'attesa parte
 * da [FLOOR_MS] (chi parla aspetta) e raddoppia fino a [CEILING_MS] (un canale che non torna
 * costa poco). Un canale arrivato in ascolto ([onListening]) riporta l'attesa al minimo, e un
 * avvio a voce ricevuto come intent ([kick]) taglia l'attesa in corso: Meta AI sta aspettando la
 * risposta proprio su quel canale.
 *
 * Solo logica: testabile in JVM.
 */
class VoiceReopen(
    private val floorMs: Long = FLOOR_MS,
    private val ceilingMs: Long = CEILING_MS,
) {
    private var nextMs = floorMs

    /** Attesa prima della prossima riapertura; quella dopo raddoppia. */
    @Synchronized
    fun next(): Long {
        val wait = nextMs
        nextMs = (nextMs * 2).coerceAtMost(ceilingMs)
        return wait
    }

    /** Canale in ascolto: la prossima caduta riparte dall'attesa minima. */
    @Synchronized
    fun onListening() {
        nextMs = floorMs
    }

    /** Avvio a voce in arrivo: anche la riapertura dopo questa parte dall'attesa minima. */
    @Synchronized
    fun kick() {
        nextMs = floorMs
    }

    companion object {
        const val FLOOR_MS = 500L
        const val CEILING_MS = 30_000L
    }
}
