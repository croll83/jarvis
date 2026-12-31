package com.jarvis.voice.mobile.glasses.remote

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Come un comando arrivato da FCM raggiunge il foreground service, che per `ask` e `live` deve
 * avere il microfono (TELECOMANDO.md, 11.2 e 11.5). Da Android 14 un foreground service `microphone` non si crea da background, nemmeno con
 * un messaggio FCM ad alta priorità; si crea da un'activity visibile o dal tocco di una notifica.
 *
 *  - [Path.WARM]: il foreground service c'è già con il microfono (finestra calda, app aperta):
 *    il comando va subito al [RemoteDispatcher], niente schermo;
 *  - [Path.WAKE]: "Mostra sopra altre app" concesso, quindi l'avvio di un'activity da background
 *    è permesso: [WakeActivity] (sopra la schermata di blocco, schermo acceso) avvia il service,
 *    che ha il microfono perché l'app è visibile. Se il service non riceve il comando entro
 *    [WAKE_TIMEOUT_MS] (activity bloccata da One UI) si passa alla notifica;
 *  - [Path.TAP]: notifica "tocca per parlare": il service avviato dal tocco ha il microfono;
 *  - [Path.DIRECT]: solo `casa`, che il microfono non lo usa. Il service (tipo connectedDevice)
 *    parte direttamente da FCM, come per i contenuti della lente: niente schermo acceso. Se
 *    Android lo rifiuta (messaggio declassato a priorità normale) si passa a WAKE o a TAP.
 *
 * [handle] è bloccante (attende il service fino a [WAKE_TIMEOUT_MS]): si chiama dal thread di
 * `onMessageReceived`, che ha qualche secondo a disposizione e tiene vivo il processo.
 */
class RemoteWake(private val env: Env, private val claims: Claims = Claims()) {

    enum class Path { WARM, DIRECT, WAKE, TAP }

    enum class Outcome {
        /** Al service già acceso. */
        WARM,
        /** Il service avviato da FCM o da [WakeActivity] ha preso il comando. */
        WOKEN,
        /** Avvio non riuscito o service in ritardo: notifica di ripiego. */
        FELL_BACK,
        /** Niente "Mostra sopra altre app": notifica di ripiego. */
        TAP,
    }

    interface Env {
        /** Foreground service acceso, e con il microfono se [cmd] lo usa. */
        fun serviceReady(cmd: RemoteCmd): Boolean
        /** "Mostra sopra altre app" (Settings.canDrawOverlays). */
        fun canDrawOverlays(): Boolean
        /** Il comando al service già acceso. */
        fun dispatchWarm(cmd: RemotePush.Cmd)
        /** Avvia il service da background, senza microfono; false = Android l'ha rifiutato subito. */
        fun startService(cmd: RemotePush.Cmd): Boolean
        /** Avvia [WakeActivity]; false = Android l'ha rifiutata subito. */
        fun startWakeActivity(cmd: RemotePush.Cmd): Boolean
        /** Notifica "tocca per parlare" e ack `tap_needed`. */
        fun fallback(cmd: RemotePush.Cmd)
    }

    fun choose(cmd: RemoteCmd): Path = when {
        env.serviceReady(cmd) -> Path.WARM
        cmd == RemoteCmd.CASA -> Path.DIRECT
        env.canDrawOverlays() -> Path.WAKE
        else -> Path.TAP
    }

    fun handle(cmd: RemotePush.Cmd, timeoutMs: Long = WAKE_TIMEOUT_MS): Outcome = when (choose(cmd.cmd)) {
        Path.WARM -> {
            env.dispatchWarm(cmd)
            Outcome.WARM
        }
        Path.DIRECT -> {
            claims.expect(cmd.id)
            if (env.startService(cmd)) {
                claimed(cmd, claims.await(cmd.id, timeoutMs))
            } else {
                claims.abandon(cmd.id)
                if (env.canDrawOverlays()) viaActivity(cmd, timeoutMs) else viaTap(cmd)
            }
        }
        Path.WAKE -> viaActivity(cmd, timeoutMs)
        Path.TAP -> viaTap(cmd)
    }

    private fun viaActivity(cmd: RemotePush.Cmd, timeoutMs: Long): Outcome {
        claims.expect(cmd.id)
        return claimed(cmd, env.startWakeActivity(cmd) && claims.await(cmd.id, timeoutMs))
    }

    private fun viaTap(cmd: RemotePush.Cmd): Outcome {
        env.fallback(cmd)
        return Outcome.TAP
    }

    /** [ok] = il service ha preso il comando; altrimenti da qui in poi vale solo la notifica. */
    private fun claimed(cmd: RemotePush.Cmd, ok: Boolean): Outcome {
        if (ok) return Outcome.WOKEN
        claims.abandon(cmd.id)
        env.fallback(cmd)
        return Outcome.FELL_BACK
    }

    /** Il service ha ricevuto il comando da [WakeActivity]: vedi [Claims.claim]. */
    fun claim(id: String): Claims.Claim = claims.claim(id)

    /**
     * Passaggio tra il thread di FCM (che aspetta) e il service (che prende il comando). Un
     * comando lasciato alla notifica non parte più dall'activity, anche se il service arriva tardi:
     * Marco ha già la notifica e la lente dice "tocca la notifica".
     */
    class Claims(private val capacity: Int = 64) {
        enum class Claim {
            /** Atteso: il thread di FCM smette di aspettare, il comando si esegue. */
            EXPECTED,
            /** Già passato alla notifica: non si esegue. */
            ABANDONED,
            /** Mai visto da questo processo (processo ricreato): si esegue se non è scaduto. */
            UNKNOWN,
        }

        private val waiting = HashMap<String, CountDownLatch>()
        private val abandoned = LinkedHashSet<String>()

        @Synchronized
        fun expect(id: String) {
            // Seconda strada dopo un avvio rifiutato: il comando è di nuovo atteso
            abandoned.remove(id)
            waiting[id] = CountDownLatch(1)
        }

        /** true = il service l'ha preso entro [timeoutMs]. */
        fun await(id: String, timeoutMs: Long): Boolean {
            val latch = synchronized(this) { waiting[id] } ?: return false
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            synchronized(this) {
                waiting.remove(id)
                if (latch.count == 0L) return true
                markAbandoned(id)
                return false
            }
        }

        @Synchronized
        fun abandon(id: String) {
            waiting.remove(id)?.let { markAbandoned(id) }
        }

        @Synchronized
        fun claim(id: String): Claim {
            if (id in abandoned) return Claim.ABANDONED
            val latch = waiting[id] ?: return Claim.UNKNOWN
            latch.countDown()
            return Claim.EXPECTED
        }

        private fun markAbandoned(id: String) {
            abandoned.add(id)
            while (abandoned.size > capacity) abandoned.remove(abandoned.first())
        }
    }

    companion object {
        /** Dall'avvio (service o [WakeActivity]) al comando nel service; oltre, notifica di ripiego. */
        const val WAKE_TIMEOUT_MS = 2_500L
    }
}
