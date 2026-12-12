package com.jarvis.voice.mobile.glasses.remote

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * WebSocket persistente verso glasses-remote (`GET /phone`, Bearer), dentro Tailscale.
 *
 *  - all'apertura manda `hello` e l'ultimo stato;
 *  - lo stato si manda a ogni cambio, al più uno al secondo ([STATE_MIN_INTERVAL_MS]);
 *  - caduta di una connessione rimasta su almeno [STABLE_MS]: nuovo tentativo subito; altrimenti
 *    attesa crescente ([Backoff], 1-30 s); token rifiutato (401/403): ogni [AUTH_RETRY_MS];
 *  - [wake]: i timer (delay delle coroutine, ping di OkHttp) si fermano mentre la CPU dorme, a
 *    schermo spento in tasca. Per i primi [AWAKE_ATTEMPTS] tentativi si chiede un wakelock breve
 *    che copre l'attesa e la connessione, così la riconnessione avviene davvero;
 *  - [kick] (rete predefinita cambiata) ritenta subito se non è collegata; una connessione aperta
 *    resta (tra due IP tailnet la TCP sopravvive ai cambi Wi-Fi/LTE);
 *  - keepalive: lo decide il servizio (ping ogni 60 s, pong di OkHttp automatico: il pacchetto
 *    in arrivo sveglia il telefono). Il ping di OkHttp ([defaultClient]) serve solo a scoprire
 *    dal telefono un servizio sparito.
 *
 * Nessuna dipendenza Android oltre a Log: si prova con MockWebServer.
 */
class RemoteLink(
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
    private val app: String,
    private val listener: Listener,
    private val backoff: Backoff = Backoff(),
    private val authRetryMs: Long = AUTH_RETRY_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Wakelock parziale per al massimo i millisecondi dati (no-op nei test). */
    private val wake: (Long) -> Unit = {},
    private val stableMs: Long = STABLE_MS,
) {
    enum class Status { OFF, CONNECTING, CONNECTED, WAITING, AUTH_FAILED }

    data class Endpoint(val url: String, val token: String)

    fun interface Listener {
        /** Messaggio JSON del servizio, sul thread di OkHttp. */
        fun onMessage(msg: JSONObject)
    }

    /** Attesa prima del tentativo numero n (da 0): raddoppia da [minMs] fino a [maxMs]. */
    class Backoff(private val minMs: Long = 1_000L, private val maxMs: Long = 30_000L) {
        fun delayFor(attempt: Int): Long {
            var d = minMs
            repeat(attempt.coerceIn(0, 20)) { d = (d * 2).coerceAtMost(maxMs) }
            return d.coerceAtMost(maxMs)
        }
    }

    private val lock = Any()
    private var endpoint: Endpoint? = null
    private var ws: WebSocket? = null
    /** Cresce a ogni connessione: i callback di una WebSocket vecchia non contano più. */
    private var generation = 0
    private var attempt = 0
    private var retryJob: Job? = null
    private var stateJob: Job? = null
    private var pendingState: String? = null
    private var sentState: String? = null
    private var sentStateAt = 0L
    /** Apertura della connessione attuale (0 = non aperta). */
    private var openedAt = 0L

    private val _status = MutableStateFlow(Status.OFF)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Collega (o ricollega con il nuovo endpoint); null = scollega e resta ferma. */
    fun configure(ep: Endpoint?) {
        synchronized(lock) {
            if (ep == endpoint && ep != null && _status.value != Status.OFF) return
            endpoint = ep?.takeIf { it.url.isNotBlank() && it.token.isNotBlank() }
            closeLocked("riconfigurato")
            attempt = 0
            if (endpoint == null) {
                _status.value = Status.OFF
            } else {
                connectLocked()
            }
        }
    }

    fun stop() = configure(null)

    /** Rete cambiata: se non è collegata ritenta subito, con l'attesa azzerata. */
    fun kick() {
        synchronized(lock) {
            if (endpoint == null) return
            if (_status.value == Status.WAITING || _status.value == Status.AUTH_FAILED) {
                retryJob?.cancel()
                retryJob = null
                attempt = 0
                connectLocked()
            }
        }
    }

    /** true se inviato (solo a WebSocket aperta). */
    fun send(msg: JSONObject): Boolean = synchronized(lock) {
        val w = ws ?: return false
        if (_status.value != Status.CONNECTED) return false
        w.send(msg.toString())
    }

    /** Stato da mandare: subito se l'ultimo è di più di un secondo fa, altrimenti allo scadere. */
    fun setState(state: JSONObject) {
        synchronized(lock) {
            pendingState = state.toString()
            flushStateLocked()
        }
    }

    // ── interno, sempre sotto lock ───────────────────────────────────────────

    private fun connectLocked() {
        val ep = endpoint ?: return
        val gen = ++generation
        openedAt = 0L
        _status.value = Status.CONNECTING
        val req = try {
            Request.Builder().url(ep.url).header("Authorization", "Bearer ${ep.token}").build()
        } catch (e: IllegalArgumentException) {
            // Si corregge dalle impostazioni, che riconfigurano: nessun tentativo automatico
            Log.w(TAG, "URL del telecomando non valido")
            _status.value = Status.OFF
            return
        }
        ws = client.newWebSocket(req, Callbacks(gen))
    }

    private fun closeLocked(reason: String) {
        retryJob?.cancel()
        retryJob = null
        stateJob?.cancel()
        stateJob = null
        generation++
        ws?.close(NORMAL_CLOSE, reason)
        ws = null
        sentState = null
    }

    private fun scheduleRetryLocked(auth: Boolean) {
        val n = attempt
        val wait = if (auth) authRetryMs else backoff.delayFor(attempt++)
        _status.value = if (auth) Status.AUTH_FAILED else Status.WAITING
        Log.i(TAG, "telecomando: nuovo tentativo tra $wait ms")
        // Token rifiutato: si aspetta di rado, niente wakelock. Server giù a lungo: dopo i primi
        // tentativi si lascia dormire il telefono (ci pensano kick e il risveglio successivo).
        if (!auth && n < AWAKE_ATTEMPTS) wake(wait + CONNECT_GRACE_MS)
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(wait)
            synchronized(lock) {
                retryJob = null
                if (endpoint != null && ws == null) connectLocked()
            }
        }
    }

    private fun flushStateLocked() {
        val s = pendingState ?: return
        val w = ws ?: return
        if (_status.value != Status.CONNECTED || s == sentState || stateJob != null) return
        val wait = sentStateAt + STATE_MIN_INTERVAL_MS - clock()
        if (wait > 0) {
            stateJob = scope.launch {
                delay(wait)
                synchronized(lock) {
                    stateJob = null
                    flushStateLocked()
                }
            }
            return
        }
        if (w.send(s)) {
            sentState = s
            sentStateAt = clock()
        }
    }

    private fun onDown(gen: Int, code: Int?, why: String) {
        synchronized(lock) {
            if (gen != generation) return
            ws = null
            stateJob?.cancel()
            stateJob = null
            sentState = null
            Log.w(TAG, "telecomando scollegato: $why")
            val wasStable = openedAt > 0 && clock() - openedAt >= stableMs
            openedAt = 0L
            if (endpoint == null) {
                _status.value = Status.OFF
                return
            }
            if (wasStable) {
                // Era su da un po': caduta di rete o riavvio del servizio. Subito, sveglio.
                attempt = 0
                wake(CONNECT_GRACE_MS)
                connectLocked()
                return
            }
            scheduleRetryLocked(auth = code == 401 || code == 403)
        }
    }

    private inner class Callbacks(private val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                if (gen != generation) {
                    webSocket.close(NORMAL_CLOSE, "superata")
                    return
                }
                attempt = 0
                openedAt = clock()
                _status.value = Status.CONNECTED
                webSocket.send(RemoteMsg.hello(app).toString())
                // Lo stato va subito: il servizio deve sapere com'è il telefono adesso
                sentStateAt = 0L
                flushStateLocked()
            }
            Log.i(TAG, "telecomando collegato")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            synchronized(lock) { if (gen != generation) return }
            val msg = try {
                JSONObject(text)
            } catch (e: Exception) {
                Log.w(TAG, "messaggio non JSON ignorato")
                return
            }
            listener.onMessage(msg)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
            onDown(gen, null, "chiusa ($code)")

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            onDown(gen, response?.code, response?.let { "HTTP ${it.code}" } ?: (t.javaClass.simpleName + ": " + t.message))
    }

    companion object {
        private const val TAG = "RemoteLink"
        private const val NORMAL_CLOSE = 1000
        const val STATE_MIN_INTERVAL_MS = 1_000L
        /** Token rifiutato: si riprova di rado (il token si corregge dalle impostazioni, che ricollegano). */
        const val AUTH_RETRY_MS = 5 * 60_000L
        /**
         * Ping del telefono ogni 90 s di CPU sveglia: solo per accorgersi di un servizio sparito.
         * La presenza del telefono la decide il servizio con i suoi ping (60 s, pong entro 30 s).
         */
        const val PING_INTERVAL_S = 90L
        /** Connessione rimasta su almeno tanto: alla caduta si ritenta subito, senza attesa. */
        const val STABLE_MS = 30_000L
        /** Tentativi coperti da un wakelock (attese 1+2+4+8+16 s, circa 30 s in tutto). */
        const val AWAKE_ATTEMPTS = 5
        /** Margine del wakelock oltre l'attesa: connessione TCP e upgrade WebSocket. */
        const val CONNECT_GRACE_MS = 10_000L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .pingInterval(PING_INTERVAL_S, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}
