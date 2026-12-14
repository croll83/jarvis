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
 * ufficiale BirdSpotter (DatGlassesVoiceRepository, commit ac96bd4): un errore di canale non
 * chiude il flusso delle invocazioni, quindi lo si chiude e se ne apre uno nuovo; l'attesa parte
 * da [FLOOR_MS] (chi parla aspetta) e raddoppia fino a [CEILING_MS] (un canale che non torna
 * costa poco). Gli errori della richiesta di init (versione senza Voice Invocation, componente
 * di Meta AI assente) non passano da soli: lì l'attesa sale fino a [INIT_CEILING_MS]. Un canale
 * arrivato in ascolto ([onListening]) riporta l'attesa al minimo, e un avvio a voce ricevuto come
 * intent ([kick]) taglia l'attesa in corso: Meta AI sta aspettando la risposta proprio su quel
 * canale. Dalla 0.6.7 la tagliano anche gli occhiali ricollegati ([kickOnLink]) e l'app tornata
 * in primo piano.
 *
 * Solo logica: testabile in JVM.
 */
class VoiceReopen(
    private val floorMs: Long = FLOOR_MS,
    private val ceilingMs: Long = CEILING_MS,
    private val initCeilingMs: Long = INIT_CEILING_MS,
) {
    private var nextMs = floorMs

    /**
     * Attesa prima della prossima riapertura; quella dopo raddoppia, fino a [ceilingMs] o, dopo
     * un errore di init ([initError]), fino a [initCeilingMs].
     */
    @Synchronized
    fun next(initError: Boolean = false): Long {
        val wait = nextMs.coerceAtMost(if (initError) initCeilingMs else ceilingMs)
        nextMs = (wait * 2).coerceAtMost(if (initError) initCeilingMs else ceilingMs)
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
        /**
         * Tetto dopo gli errori di init: 60 s (era 300 s fino alla 0.6.6, DIAGNOSI-066.md sezione 7).
         * Un "Hey Meta" detto durante l'attesa trova il canale chiuso; i [kick] la tagliano.
         */
        const val INIT_CEILING_MS = 60_000L

        /**
         * true = il collegamento degli occhiali appena cambiato ([wasConnected] prima, null = primo
         * valore, [connected] adesso) deve tagliare l'attesa: occhiali appena ricollegati.
         */
        fun kickOnLink(wasConnected: Boolean?, connected: Boolean): Boolean = connected && wasConnected == false

        /** true = un segnale adesso taglia davvero un'attesa: il canale sta aspettando di riaprire. */
        fun cutsWait(state: VoiceChannelState): Boolean = state == VoiceChannelState.REOPENING
    }
}

/**
 * Cosa fare dei nove `VoiceInvocationError` (guida voice-invocations del DAT 1.1, bytecode di
 * mwdat-core 1.1.1). Solo logica, sui nomi: testabile in JVM.
 */
object VoiceErrorPolicy {
    /**
     * Errori del canale: il flusso non riparte da solo, si chiude e se ne apre uno nuovo (come
     * BirdSpotter). Gli altri riguardano un solo messaggio (uno malformato viene scartato, una
     * risposta non partita) e il canale resta aperto: chiuderlo perderebbe le risposte ancora da
     * mandare sugli altri LaunchApp.
     */
    private val REOPEN = setOf(
        "CHANNEL_NOT_CONNECTED", "CHANNEL_ERROR", "FAIL_TO_SEND_INIT_REQUEST", "INIT_REQUEST_ERROR",
        "INVALID_SESSION_STATE",
    )

    /** Errori dell'init del canale: attesa lunga prima di riprovare ([VoiceReopen.next]). */
    private val INIT = setOf("FAIL_TO_SEND_INIT_REQUEST", "INIT_REQUEST_ERROR")

    /**
     * Errori che l'SDK manda quando una risposta non parte: `sendSuccess`/`sendFailure` tornano
     * true appena la risposta è presa in carico (AtomicBoolean di ResponseHandleImpl) e l'invio
     * vero è asincrono (AIActionsCoordinator.sendResponse). Senza canale l'SDK manda
     * CHANNEL_NOT_CONNECTED, con l'invio fallito FAIL_TO_SEND_MESSAGE.
     */
    private val DELIVERY = setOf("CHANNEL_NOT_CONNECTED", "FAIL_TO_SEND_MESSAGE")

    fun reopens(name: String): Boolean = name in REOPEN

    fun isInitError(name: String): Boolean = name in INIT

    /** true = [name], arrivato [sinceAnswerMs] dopo l'ultima risposta, dice che non è arrivata. */
    fun answerLost(name: String, sinceAnswerMs: Long): Boolean =
        name in DELIVERY && sinceAnswerMs in 0..DELIVERY_WINDOW_MS

    /** Finestra in cui un errore di invio si attribuisce all'ultima risposta. */
    const val DELIVERY_WINDOW_MS = 2_000L

    /** Prima di chiudere il canale si aspettano le risposte ancora da mandare, al più tanto. */
    const val PENDING_DRAIN_MS = 4_000L
}
