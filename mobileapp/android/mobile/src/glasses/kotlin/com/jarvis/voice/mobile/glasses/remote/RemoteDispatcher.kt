package com.jarvis.voice.mobile.glasses.remote

import android.util.Log
import org.json.JSONObject

/**
 * Esegue i `cmd` del servizio glasses-remote: filtro ([RemoteCommandGate]), wakelock, controlli e
 * avvio sul thread principale, ack. Le dipendenze Android stanno dietro [Target] e alle lambda,
 * così la logica si prova sulla JVM.
 */
class RemoteDispatcher(
    private val target: Target,
    private val gate: RemoteCommandGate,
    /** Esegue sul thread principale (GlassesLink e i controller si usano da lì). */
    private val runOnMain: (() -> Unit) -> Unit,
    /** Wakelock parziale breve: il processo resta sveglio finché il turno parte. */
    private val wake: () -> Unit,
    private val ack: (JSONObject) -> Unit,
) {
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
        /** Avvia turno ([RemoteCmd.ASK]) o live ([RemoteCmd.LIVE]); false = service non attivo. */
        fun start(cmd: RemoteCmd): Boolean
        /** Chiude turno o live e la lente (come "Chiudi" sulla card). */
        fun stop()
    }

    /** Un messaggio `cmd` arrivato dal servizio (da qualunque thread). */
    fun onCmd(msg: JSONObject) {
        when (val v = gate.check(msg)) {
            RemoteCommandGate.Verdict.Drop -> Log.i(TAG, "cmd senza id valido o ripetuto: scartato")
            is RemoteCommandGate.Verdict.Reject -> {
                Log.w(TAG, "cmd ${v.id} rifiutato: ${v.reason}")
                ack(RemoteMsg.ackFail(v.id, v.reason))
            }
            is RemoteCommandGate.Verdict.Accept -> {
                wake()
                runOnMain { ack(execute(v.id, v.cmd)) }
            }
        }
    }

    /** Decisione ed esecuzione, sul thread principale. */
    private fun execute(id: String, cmd: RemoteCmd): JSONObject {
        // Stop sempre permesso: spegnere il microfono non è mai un rischio
        if (cmd == RemoteCmd.STOP) {
            target.stop()
            Log.i(TAG, "cmd $id stop: chiuso")
            return RemoteMsg.ackOk(id, RESULT_STOPPED)
        }
        val reason = when {
            !target.remoteOn() -> RemoteReason.DISABLED
            target.busy() -> RemoteReason.BUSY
            !target.micArmed() -> RemoteReason.MIC_NOT_ARMED
            target.glasses() == RemoteState.GLASSES_DISCONNECTED -> RemoteReason.GLASSES_DISCONNECTED
            !target.start(cmd) -> RemoteReason.MIC_NOT_ARMED
            else -> null
        }
        return if (reason == null) {
            Log.i(TAG, "cmd $id ${cmd.wire}: avviato")
            RemoteMsg.ackOk(id, RESULT_STARTED)
        } else {
            Log.w(TAG, "cmd $id ${cmd.wire}: $reason")
            RemoteMsg.ackFail(id, reason)
        }
    }

    companion object {
        private const val TAG = "RemoteDispatcher"
        const val RESULT_STARTED = "started"
        const val RESULT_STOPPED = "stopped"
    }
}
