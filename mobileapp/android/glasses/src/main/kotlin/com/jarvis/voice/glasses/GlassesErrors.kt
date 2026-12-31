package com.jarvis.voice.glasses

/**
 * Errori del DAT spiegati in italiano semplice, per nome (i nomi degli enum DeviceSessionError,
 * RegistrationError e DisplayError dell'SDK 1.1.1). Nessun tipo DAT qui: testabile in JVM.
 */
object GlassesErrors {

    fun session(name: String): String = when (name) {
        "CAPABILITY_DENIED" ->
            "Meta non ha abilitato questa funzione per il tuo account. Controlla Developer Mode e account di test, poi riprova."
        "NO_ELIGIBLE_DEVICE" ->
            "Nessun paio di occhiali disponibile: accendili, indossali e controlla in Meta AI che siano collegati."
        "DEVICE_DISCONNECTED" -> "Gli occhiali si sono scollegati dal telefono."
        "SESSION_ENDED_BY_DEVICE" ->
            "Gli occhiali hanno chiuso la sessione: gesto di uscita della Neural Band, \"Hey Meta\", un'altra app oppure occhiali piegati."
        "SESSION_ALREADY_EXISTS" -> "C'è già una sessione aperta con gli occhiali: chiudila e riprova."
        "SESSION_ALREADY_STOPPED", "SESSION_IDLE" -> "La sessione con gli occhiali non è attiva: riprova."
        "THERMAL_CRITICAL", "THERMAL_EMERGENCY" -> "Gli occhiali sono troppo caldi: toglili e lasciali raffreddare."
        "PEAK_POWER_SHUTDOWN" -> "Gli occhiali hanno chiuso per un picco di consumo: riprova tra poco."
        "BATTERY_CRITICAL" -> "La batteria degli occhiali è quasi scarica: mettili in carica."
        "DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED" ->
            "Il componente DAT sugli occhiali va installato o aggiornato: Meta AI, Developer Mode, Install (occhiali indossati, batteria sopra il 10%)."
        "DWA_UNAVAILABLE", "DWA_OUT_OF_STU_RANGE" ->
            "Il componente DAT sugli occhiali non risponde o non è compatibile: reinstallalo da Meta AI con gli occhiali indossati."
        "INSUFFICIENT_SDK_VERSION" ->
            "Firmware degli occhiali o app Meta AI troppo vecchi: aggiorna gli occhiali (versione 130 o successiva) e Meta AI."
        "NOT_REGISTERED" ->
            "Jarvis non è registrata in Meta AI. Rifai la registrazione: in Developer Mode resta registrata una sola app di terze parti."
        "CAPABILITY_ALREADY_ADDED", "CAPABILITY_NOT_FOUND" -> "La lente era in uno stato inatteso: riprova."
        else -> "Errore degli occhiali ($name)."
    }

    /**
     * Errori di sessione dopo cui NON si riprova da soli: servono un intervento (aggiornamento,
     * registrazione, permessi) o una pausa (caldo, batteria). Gli altri (scollegati, chiusi,
     * piegati) passano dal riaggancio automatico.
     */
    fun isTerminal(name: String): Boolean = name in TERMINAL

    /**
     * Errori di createSession che passano da soli in poco tempo: NO_ELIGIBLE_DEVICE subito dopo la
     * registrazione o l'accensione, con il link ancora CONNECTING (fase 0, T1). Vedi [ConnectRetry].
     */
    fun isRetryableOpen(name: String): Boolean = name == "NO_ELIGIBLE_DEVICE"

    private val TERMINAL = setOf(
        "CAPABILITY_DENIED", "THERMAL_CRITICAL", "THERMAL_EMERGENCY", "PEAK_POWER_SHUTDOWN",
        "BATTERY_CRITICAL", "DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED", "DWA_UNAVAILABLE",
        "DWA_OUT_OF_STU_RANGE", "INSUFFICIENT_SDK_VERSION", "NOT_REGISTERED",
    )

    fun registration(name: String): String = when (name) {
        "META_AI_NOT_INSTALLED" -> "L'app Meta AI non è installata sul telefono."
        "UNAUTHORIZED" ->
            "Meta AI ha rifiutato la registrazione: controlla Developer Mode, verifica dell'identità e account di test collegato."
        "FAILED_TO_REGISTER" ->
            "Registrazione non riuscita. Riapri Meta AI, controlla che gli occhiali siano collegati e riprova."
        "FAILED_TO_UNREGISTER" -> "Annullamento della registrazione non riuscito: riprova da Meta AI."
        "ALREADY_REGISTERED" -> "Jarvis risulta già registrata."
        "ALREADY_UNREGISTERED" -> "Jarvis risulta già non registrata."
        else -> "Errore di registrazione ($name)."
    }

    fun display(name: String): String = when (name) {
        "DEVICE_DISCONNECTED" -> "Gli occhiali si sono scollegati mentre arrivava la card."
        "INVALID_SESSION_STATE" -> "La lente non è pronta (sessione in pausa o chiusa): riprova."
        "RENDERING_FAILED" -> "La lente non è riuscita a disegnare la card."
        else -> "La lente non ha accettato il contenuto ($name)."
    }

    /**
     * Errori della capability Inputs (InputsError dell'SDK 1.1.1) e del suo addInputs
     * (DeviceSessionError). Senza comandi restano il tasto della card e i comandi del telefono.
     */
    fun inputs(name: String): String = when (name) {
        "PERMISSION_DENIED", "CAPABILITY_DENIED" ->
            "Meta non permette a Jarvis di ricevere i comandi degli occhiali (Inputs è Beta: serve la Developer Mode)."
        "CONNECTION_CLOSED", "DEVICE_DISCONNECTED" ->
            "Comandi degli occhiali interrotti: tornano alla prossima apertura della lente."
        "ACTIVATION_TIMEOUT" -> "Gli occhiali non hanno attivato i comandi entro 10 secondi."
        "ACTIVATION_FAILED" -> "Gli occhiali hanno rifiutato i comandi: forse il firmware non li supporta."
        "COMMUNICATION_ERROR" -> "Errore di comunicazione sui comandi degli occhiali."
        "UNAVAILABLE" -> "Comandi degli occhiali non disponibili in questa versione del DAT."
        else -> "Comandi degli occhiali non disponibili ($name)."
    }

    /**
     * Errori del canale delle invocazioni vocali ("Hey Meta, apri Jarvis", VoiceInvocationError
     * dell'SDK 1.1.1, nove valori). Dopo uno qualunque il canale si chiude e si riapre (vedi
     * [VoiceReopen]).
     */
    fun voice(name: String): String = when (name) {
        "CHANNEL_NOT_CONNECTED" -> "Canale \"Hey Meta\" non collegato: occhiali spenti o lontani dal telefono."
        "CHANNEL_ERROR" -> "Errore generico del canale \"Hey Meta\"."
        "FAIL_TO_SEND_INIT_REQUEST" -> "Il canale \"Hey Meta\" non è riuscito a presentarsi agli occhiali."
        "INIT_REQUEST_ERROR" ->
            "Gli occhiali hanno rifiutato il canale \"Hey Meta\": controlla che la versione del canale Beta abbia Voice Invocation."
        "FAIL_TO_SEND_MESSAGE" -> "La risposta a Meta AI non è partita."
        "INVALID_ACTION_MESSAGE_PROTO" -> "Meta AI ha mandato un'invocazione malformata: ignorata."
        "UNKNOWN_MESSAGE_TYPE" -> "Meta AI ha mandato un messaggio sconosciuto: forse il DAT va aggiornato."
        "ACTION_FAILED" -> "L'invocazione vocale non è andata a buon fine."
        "INVALID_SESSION_STATE" -> "Canale \"Hey Meta\" in uno stato non valido."
        else -> "Errore del canale \"Hey Meta\" ($name)."
    }

    fun permission(name: String): String = when (name) {
        "NO_DEVICE", "NO_DEVICE_WITH_CONNECTION" -> "Occhiali non collegati: accendili e riprova."
        "META_AI_NOT_INSTALLED" -> "L'app Meta AI non è installata sul telefono."
        "REQUEST_IN_PROGRESS" -> "C'è già una richiesta di permesso aperta in Meta AI."
        "REQUEST_TIMEOUT" -> "Meta AI non ha risposto in tempo: riprova."
        else -> "Richiesta di permesso non riuscita ($name)."
    }
}
