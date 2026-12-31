package com.jarvis.voice.mobile.glasses.remote

import android.util.Log

/**
 * Esegue i comandi del telecomando dentro il foreground service: controlli e avvio sul thread
 * principale, ack in HTTP su un altro thread, chiusura se il servizio risponde `keep:false` o
 * non risponde. Il filtro dei messaggi (firma, id, scadenza) lo fa prima [RemotePushGate]; la
 * scelta tra servizio già acceso, [WakeActivity] e notifica la fa [RemoteWake].
 *
 * Le dipendenze Android stanno dietro [Target] e alle lambda, così la logica si prova sulla JVM.
 */
class RemoteDispatcher(
    private val target: Target,
    /** Esegue sul thread principale (GlassesLink e i controller si usano da lì). */
    private val runOnMain: (() -> Unit) -> Unit,
    /** Esegue fuori dal thread principale (HTTP). */
    private val runIo: (() -> Unit) -> Unit,
    /**
     * Dove va l'esito: POST /phone/ack del servizio (true = il comando vale ancora; false o null
     * per la rete = da chiudere) oppure l'orologio per i comandi di "Jarvis occhiali" (fase 4).
     */
    private val ack: AckSink,
    /**
     * Rifiuto per microfono negato: si mostra la notifica "tocca per parlare". true = mostrata,
     * e l'ack diventa `tap_needed` (la lente dice di toccarla); false = notifiche spente.
     */
    private val onMicDenied: (RemotePush.Cmd) -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Ultimo comando avviato (solo thread principale): un `keep:false` lo chiude. */
    private var lastStartedId: String? = null

    /** Quello che serve dagli occhiali (in produzione GlassesLink, GlassesSdk e le preferenze). */
    interface Target {
        /** Interruttore "Telecomando attivo" nell'app. */
        fun remoteOn(): Boolean
        /** Foreground service con il tipo microphone. */
        fun micArmed(): Boolean
        /** [RemoteState.GLASSES_CONNECTED], [RemoteState.GLASSES_DISCONNECTED] o [RemoteState.GLASSES_UNKNOWN]. */
        fun glasses(): String
        /** Turno o live degli occhiali in corso. */
        fun busy(): Boolean
        /**
         * Avvia turno ([RemoteCmd.ASK]) o live ([RemoteCmd.LIVE]); false = service non attivo.
         * [fromWebApp] = comando delle Web App (telecomando), false = pulsante dell'orologio.
         */
        fun start(cmd: RemoteCmd, fromWebApp: Boolean): Boolean
        /**
         * Apre il menu Casa e aspetta che sia sulla lente, al più [waitMs] ([RemoteHome]).
         * Bloccante, fuori dal thread principale. null = aperto, altrimenti uno di [RemoteReason].
         */
        fun openHome(waitMs: Long): String?
        /** Chiude turno o live e la lente (come "Chiudi" sulla card). */
        fun stop()
    }

    /**
     * Un comando da eseguire (da qualunque thread).
     *  - [tapped]: Marco ha toccato la notifica "tocca per parlare". Parte anche oltre `exp`
     *    (è un suo gesto esplicito) e senza ack: il servizio ha già avuto `tap_needed`.
     *  - [checkGlasses]: solo con il processo già caldo; dopo un avvio da freddo il DAT non sa
     *    ancora degli occhiali, e la sessione aspetta comunque il loro collegamento.
     */
    fun dispatch(
        cmd: RemotePush.Cmd,
        meta: PushMeta?,
        tapped: Boolean = false,
        checkGlasses: Boolean = true,
        /** false per i comandi dell'orologio: l'interruttore "Telecomando attivo" vale per le Web App. */
        requireRemoteOn: Boolean = true,
    ) {
        if (cmd.cmd == RemoteCmd.CASA) return openHome(cmd, meta, tapped, checkGlasses, requireRemoteOn)
        runOnMain {
            val result = execute(cmd, tapped, checkGlasses, requireRemoteOn)
            if (tapped) return@runOnMain
            val reason = if (!result.ok && result.reason == RemoteReason.MIC_DENIED && onMicDenied(cmd)) {
                RemoteReason.TAP_NEEDED
            } else {
                result.reason
            }
            val started = result.ok && result.result == RemoteAck.RESULT_STARTED
            val out = if (result.ok) RemoteAck.ok(cmd.id, result.result!!, meta) else RemoteAck.fail(cmd.id, reason!!, meta)
            runIo {
                val keep = ack.send(out)
                if (started && keep != true) {
                    // Ack arrivato dopo che la lente ha detto "il telefono non risponde", oppure
                    // servizio irraggiungibile: niente microfono acceso senza che Marco lo sappia
                    runOnMain {
                        if (lastStartedId == cmd.id) {
                            lastStartedId = null
                            Log.w(TAG, "cmd ${cmd.id}: " + (if (keep == null) "ack non consegnato" else "keep:false") + ", chiuso")
                            target.stop()
                        }
                    }
                }
            }
        }
    }

    /**
     * `casa`: niente microfono e niente "occupato", il menu si apre sopra una live, un turno o la
     * mappa. L'ack parte quando il menu è davvero sulla lente. Un `keep:false` o un ack perso non
     * lo chiudono: non c'è un microfono acceso di nascosto, e Marco il menu lo vede.
     */
    private fun openHome(cmd: RemotePush.Cmd, meta: PushMeta?, tapped: Boolean, checkGlasses: Boolean, requireRemoteOn: Boolean) {
        runOnMain {
            val left = cmd.exp - clock()
            val no = when {
                !tapped && left <= 0 -> RemoteReason.EXPIRED
                requireRemoteOn && !target.remoteOn() -> RemoteReason.DISABLED
                checkGlasses && target.glasses() == RemoteState.GLASSES_DISCONNECTED -> RemoteReason.GLASSES_DISCONNECTED
                else -> null
            }
            runIo {
                val reason = no ?: target.openHome(if (tapped) HOME_TAPPED_MS else left + HOME_AFTER_EXP_MS)
                if (reason == null) Log.i(TAG, "cmd ${cmd.id} casa: menu sulla lente" + if (tapped) " (dalla notifica)" else "")
                else Log.w(TAG, "cmd ${cmd.id} casa: $reason")
                if (!tapped) {
                    ack.send(
                        if (reason == null) RemoteAck.ok(cmd.id, RemoteAck.RESULT_STARTED, meta)
                        else RemoteAck.fail(cmd.id, reason, meta)
                    )
                }
            }
        }
    }

    private data class Outcome(val ok: Boolean, val result: String? = null, val reason: String? = null)

    /** Decisione ed esecuzione, sul thread principale. */
    private fun execute(cmd: RemotePush.Cmd, tapped: Boolean, checkGlasses: Boolean, requireRemoteOn: Boolean): Outcome {
        // Stop sempre permesso: spegnere il microfono non è mai un rischio
        if (cmd.cmd == RemoteCmd.STOP) {
            target.stop()
            lastStartedId = null
            Log.i(TAG, "cmd ${cmd.id} stop: chiuso")
            return Outcome(true, result = RemoteAck.RESULT_STOPPED)
        }
        val reason = when {
            // Il thread principale può arrivare tardi: scaduto non parte più
            !tapped && cmd.exp <= clock() -> RemoteReason.EXPIRED
            requireRemoteOn && !target.remoteOn() -> RemoteReason.DISABLED
            target.busy() -> RemoteReason.BUSY
            !target.micArmed() -> RemoteReason.MIC_DENIED
            checkGlasses && target.glasses() == RemoteState.GLASSES_DISCONNECTED -> RemoteReason.GLASSES_DISCONNECTED
            !target.start(cmd.cmd, fromWebApp = requireRemoteOn) -> RemoteReason.MIC_DENIED
            else -> null
        }
        return if (reason == null) {
            lastStartedId = cmd.id
            Log.i(TAG, "cmd ${cmd.id} ${cmd.cmd.wire}: avviato" + if (tapped) " (dalla notifica)" else "")
            Outcome(true, result = RemoteAck.RESULT_STARTED)
        } else {
            Log.w(TAG, "cmd ${cmd.id} ${cmd.cmd.wire}: $reason")
            Outcome(false, reason = reason)
        }
    }

    companion object {
        private const val TAG = "RemoteDispatcher"
        /**
         * Attesa della lente per `casa` oltre `exp` (4 s dall'invio): 10 s in tutto, meno dei 12
         * che aspetta il servizio (CASA_ACK_TIMEOUT_S).
         */
        const val HOME_AFTER_EXP_MS = 6_000L
        /** Dalla notifica nessuno aspetta l'ack: stessa attesa, contata dal tocco. */
        const val HOME_TAPPED_MS = 10_000L
    }
}

/**
 * Destinazione dell'esito di un comando: il servizio glasses-remote (POST /phone/ack) oppure
 * l'orologio ([com.jarvis.voice.shared.wear.DataLayer.PATH_GLASSES_ACK]). Risponde come il
 * servizio: true = il comando vale ancora, false = da chiudere, null = esito non consegnato.
 */
fun interface AckSink {
    fun send(ack: RemoteAck): Boolean?
}
