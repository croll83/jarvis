package com.jarvis.voice.mobile.glasses.remote

import android.content.Context
import android.os.Build
import android.util.Log
import com.jarvis.voice.mobile.glasses.GlassesPrefs
import com.jarvis.voice.shared.audio.LiveAudioRouting
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Diario remoto dell'app (DIAGNOSI-066.md, sezione 7): eventi brevi verso glasses-remote, al posto
 * di adb. Così un rifiuto di Meta AI si riconosce dall'assenza di `launch_app` all'ora annotata da
 * Marco, e un avviso "Microfono bloccato" dal motivo della rotta.
 *
 * Trasporto: POST /phone/diary sullo stesso canale del telecomando (porta privata in Tailscale,
 * `Authorization: Bearer <PHONE_TOKEN>`), solo con il token del telefono impostato; formato in
 * [DiaryBuffer] (glasses-remote `diary.py`). Pacchetti di al più [DiaryBuffer.MAX_BYTES] e 50
 * eventi, non più di uno ogni [FLUSH_DELAY_MS] (il servizio ne accetta 12 al minuto); senza rete
 * si riprova con attesa crescente fino a [RETRY_MAX_MS], con 429 dopo il `retry_s` del servizio.
 * La coda resta in memoria ed è limitata ([DiaryBuffer.MAX_EVENTS], i più vecchi si perdono e si
 * contano). Un pacchetto rifiutato (400) si butta; un servizio senza diario (404) o un token
 * rifiutato fermano gli invii per [PAUSE_MS]. Il diario non dipende da "Telecomando attivo" (che
 * vale per le Web App, come i comandi dell'orologio): basta il token del telefono.
 *
 * Mai coordinate, token o trascrizioni: chi chiama passa solo stati, nomi di errori, durate e le
 * nostre frasi fisse per Meta AI; [DiaryBuffer.clean] scarta comunque le chiavi vietate.
 *
 * Eventi (campo `k`, campi in `d`):
 *  - `app`: avvio del processo (version, code, sdk, boot = identificativo casuale del processo);
 *  - `voice_channel`: stato del canale delle invocazioni (state); `voice_error`: errore (name,
 *    reopens, init); `voice_reopen`: attesa prima di riaprire (wait_ms, init); `voice_kick`:
 *    attesa tagliata (reason: intent, glasses_connected, foreground); `voice_answer_lost`;
 *    `voice_retry`: riepilogo delle cadute ripetute con lo stesso errore (name, muted = giri non
 *    scritti, total = giri di fila), dopo i primi tre scritti per intero ([com.jarvis.voice.glasses.DropDigest]);
 *  - `meta_intent`: intent con `source=meta-smart-glasses` (activity, locked, history, channel,
 *    registration, glasses);
 *  - `launch_app`: LaunchApp dal canale (inv = numero dell'invocazione, attempt, joined);
 *  - `voice_answer`: risposta a Meta AI (inv, ok, reply, accepted, pending_reply, ms);
 *  - `voice_outcome`: esito del tentativo (attempt, outcome, ms);
 *  - `start`: ingresso degli occhiali (mode, via, started);
 *  - `live_audio`: modo audio e dispositivo di comunicazione all'ingresso della live;
 *  - `route`: transizione della rotta sorvegliata (health, prev, cause, model, why, mode, comm,
 *    capture, forward).
 */
object RemoteDiary {
    private const val TAG = "RemoteDiary"
    /** Come RE_APP di glasses-remote. */
    private val APP = Regex("^[A-Za-z0-9._+-]{1,40}$")
    /** Raccolta degli eventi vicini e distanza minima fra due invii (12 al minuto sul servizio). */
    const val FLUSH_DELAY_MS = 5_000L
    const val RETRY_MIN_MS = 30_000L
    const val RETRY_MAX_MS = 10 * 60_000L
    /** Servizio senza /phone/diary o token rifiutato: niente invii per tanto. */
    const val PAUSE_MS = 30 * 60_000L
    private const val MIN_BYTES = 1_024

    private val buffer = DiaryBuffer(System::currentTimeMillis)
    /** Identifica il processo nell'evento `app` (`seq` riparte da 1 a ogni avvio). */
    private val boot: String = ByteArray(6).also { SecureRandom().nextBytes(it) }
        .let { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.w(TAG, "coroutine: ${e.message}") }
    )
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val started = AtomicBoolean(false)
    @Volatile private var appCtx: Context? = null
    @Volatile private var version = "unknown"
    @Volatile private var maxBytes = DiaryBuffer.MAX_BYTES
    @Volatile private var pausedUntil = 0L

    /** Dopo [init] (il ciclo degli invii parte lì). */
    private val prefs: GlassesPrefs by lazy { GlassesPrefs(appCtx!!) }
    private val api: RemoteApi by lazy { RemoteApi(RemoteApi.defaultClient(), ::endpoint) }

    /** Idempotente: versione dell'app, evento `app` e invii. Gli eventi di prima restano in coda. */
    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        appCtx = ctx
        val info = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        version = info?.versionName?.takeIf { APP.matches(it) } ?: "unknown"
        @Suppress("DEPRECATION")
        val code = info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong() }
        log("app", "version" to version, "code" to code, "sdk" to Build.VERSION.SDK_INT, "boot" to boot)
        scope.launch { loop() }
    }

    /** Un evento (da qualunque thread). Campi: vedi l'elenco sopra; [DiaryBuffer.clean] li filtra. */
    fun log(ev: String, vararg fields: Pair<String, Any?>) {
        val n = buffer.add(ev, fields.toMap())
        Log.d(TAG, "#$n $ev ${fields.joinToString { "${it.first}=${it.second}" }}")
        kicks.trySend(Unit)
    }

    /** Transizione della rotta della live ([LiveAudioRouting]). */
    fun route(ch: LiveAudioRouting.HealthChange) = log(
        "route",
        "health" to ch.health, "prev" to ch.previous, "cause" to ch.cause, "model" to ch.modelPlaying,
        "why" to ch.why, "mode" to ch.mode, "comm" to ch.comm, "capture" to ch.capture, "forward" to ch.forwardMic,
    )

    /** Modo audio e dispositivo di comunicazione all'ingresso della live. */
    fun liveAudio(info: LiveAudioRouting.EnterInfo) = log(
        "live_audio",
        "route" to info.route, "mode_before" to info.modeBefore, "mode" to info.mode, "comm" to info.comm,
        "on_sco" to info.onSco, "sco_available" to info.scoAvailable, "watched" to info.watched,
    )

    /** Esito di un invio: cosa fa il ciclo dopo. */
    private sealed interface Next {
        /** Pacchetto consegnato (o buttato perché rifiutato): il prossimo dopo [FLUSH_DELAY_MS]. */
        data object Sent : Next
        /** Niente da fare adesso (coda vuota, nessun token, invii in pausa): si aspetta un evento. */
        data object Idle : Next
        /** Rete giù o servizio in errore: si riprova con attesa crescente. */
        data object Retry : Next
        /** 429: si riprova dopo [ms]. */
        data class After(val ms: Long) : Next
    }

    private suspend fun loop() {
        var wait = RETRY_MIN_MS
        while (scope.isActive) {
            kicks.receive()
            // Raccoglie gli eventi vicini (un avvio a voce ne fa una decina in un secondo)
            delay(FLUSH_DELAY_MS)
            while (buffer.size > 0) {
                when (val n = sendOne()) {
                    Next.Sent -> {
                        wait = RETRY_MIN_MS
                        delay(FLUSH_DELAY_MS)
                    }
                    Next.Idle -> break
                    Next.Retry -> {
                        delay(wait)
                        wait = (wait * 2).coerceAtMost(RETRY_MAX_MS)
                    }
                    is Next.After -> delay(n.ms)
                }
            }
        }
    }

    private fun sendOne(): Next {
        if (System.currentTimeMillis() < pausedUntil || endpoint() == null) return Next.Idle
        val b = buffer.batch(maxBytes, version) ?: return Next.Idle
        return when (val r = api.diary(b.json)) {
            RemoteApi.DiaryPost.Ok -> {
                buffer.confirm(b)
                Next.Sent
            }
            RemoteApi.DiaryPost.Unauthorized -> {
                Log.w(TAG, "token rifiutato: diario fermo per ${PAUSE_MS / 60_000} minuti")
                pause()
            }
            is RemoteApi.DiaryPost.Later -> {
                Log.i(TAG, "glasses-remote chiede di aspettare ${r.retryS} s: ${buffer.size} eventi in coda")
                Next.After(r.retryS * 1_000L)
            }
            is RemoteApi.DiaryPost.Rejected -> when {
                r.code == 413 && maxBytes > MIN_BYTES -> {
                    maxBytes = (maxBytes / 2).coerceAtLeast(MIN_BYTES)
                    Log.w(TAG, "pacchetto troppo grande: scendo a $maxBytes byte")
                    Next.Sent
                }
                r.code == 404 -> {
                    Log.w(TAG, "glasses-remote senza /phone/diary: diario fermo per ${PAUSE_MS / 60_000} minuti")
                    pause()
                }
                else -> {
                    // 400: ripeterlo non serve (glasses-remote lo dice nel suo log, con il motivo)
                    Log.w(TAG, "pacchetto rifiutato (HTTP ${r.code}): ${b.count} eventi buttati")
                    buffer.confirm(b)
                    Next.Sent
                }
            }
            is RemoteApi.DiaryPost.Failed -> {
                Log.i(TAG, "diario non inviato (${r.why}): ${buffer.size} eventi in coda")
                Next.Retry
            }
        }
    }

    /**
     * Niente invii per [PAUSE_MS]: la coda si svuota (gli eventi persi si contano). Il limite dei
     * pacchetti torna pieno: un glasses-remote senza diario risponde 413 a tutto oltre 2 KiB prima
     * del 404, e dopo il suo aggiornamento i pacchetti resterebbero piccoli per sempre.
     */
    private fun pause(): Next {
        buffer.clear()
        maxBytes = DiaryBuffer.MAX_BYTES
        pausedUntil = System.currentTimeMillis() + PAUSE_MS
        return Next.Idle
    }

    private fun endpoint(): RemoteApi.Endpoint? {
        if (appCtx == null) return null
        val p = prefs
        val token = p.remoteToken
        return if (token.isBlank()) null else RemoteApi.Endpoint(p.remoteUrl, token)
    }
}
