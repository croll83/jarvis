package com.jarvis.voice.mobile.glasses.nav

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.jarvis.voice.glasses.GlassesSdk
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

/**
 * Una riga `JarvisNav` ogni 10 s durante la navigazione (DESIGN-navigazione.md, compito 11 e misure
 * M1-M5): stato e passo, età del NavInfo e buco massimo, età e precisione del fix, tile, invii
 * alla lente con tempi p50/p95, batteria e temperatura degli occhiali e del telefono, tipi del
 * foreground service, istruzioni a voce. MAI coordinate: solo distanze, età, precisione.
 *
 * Le righe vanno in logcat (tag `JarvisNav`) e in un buffer in memoria ([lines]) che la schermata
 * di debug esporta con la condivisione di Android. Nello stesso buffer vanno gli eventi della
 * navigazione ([event], via [NavLog]): istruzioni a voce, invii alla lente con il peso del JPEG,
 * decisioni della ripresa, passi del motore. Passano da `Log.println`, che R8 non toglie: la
 * release (l'unica build che la chiave Google accetta) perde `Log.v/d/i` per `proguard-rules.pro`,
 * e senza questo le misure di N0 sparirebbero proprio lì.
 *
 * Chi alimenta: il motore ([onNavInfo]), il servizio ([onForegroundType]), la lente
 * ([recordLensSend], da GlassesLink dopo ogni `sendContent` di un fotogramma di navigazione).
 */
object NavMetrics {

    private const val TAG = "JarvisNav"
    const val PERIOD_MS = 10_000L
    private const val MAX_LINES = 3_000   // due ore di righe periodiche più gli eventi

    /** Contatori di una finestra di 10 s (logica pura, testata in JVM). */
    class Window {
        var navInfos = 0
        /** Posizioni agganciate arrivate dall'SDK (simulatore compreso) nella finestra. */
        var fixes = 0
        var maxGapMs = 0L
        var lastNavInfoMs = 0L
        val sendMs = ArrayList<Long>()
        var sendFailed = 0
        /** Durata degli invii falliti (il timeout del DAT è 5 s): entrano nei percentili. */
        val failedMs = ArrayList<Long>()
        /** Scarto fra rimanente stimato e vero, in metri ([NavPredictionCheck]). */
        val predErrM = ArrayList<Int>()

        fun navInfo(nowMs: Long) {
            if (lastNavInfoMs > 0) maxGapMs = maxOf(maxGapMs, nowMs - lastNavInfoMs)
            lastNavInfoMs = nowMs
            navInfos++
        }

        fun send(ms: Long, ok: Boolean) {
            if (ok) {
                sendMs.add(ms)
            } else {
                sendFailed++
                failedMs.add(ms)
            }
        }

        fun predError(m: Int) {
            predErrM.add(m)
        }

        /** Nuova finestra: i contatori ripartono, l'ultimo NavInfo resta (età e buchi a cavallo). */
        fun roll() {
            navInfos = 0
            fixes = 0
            maxGapMs = 0L
            sendMs.clear()
            sendFailed = 0
            failedMs.clear()
            predErrM.clear()
        }
    }

    /** Percentile "nearest rank" (p in 0..100), null se vuoto. */
    fun percentile(values: List<Long>, p: Int): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val rank = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    /** Parte della riga che dipende solo dallo stato di navigazione (pura, testata). */
    fun stateFields(state: NavState, fix: NavFix?, nowMs: Long): String = buildString {
        when (state) {
            is NavState.Idle -> append("stato=idle")
            is NavState.Routing -> append("stato=routing modo=${state.travelMode.name.lowercase()} sim=${state.simulated.b()}")
            is NavState.Arrived -> append("stato=arrivato da=${(nowMs - state.atMs) / 1000}s")
            is NavState.Error -> append("stato=errore errore=${state.error.name.lowercase()}")
            is NavState.Guiding -> {
                append("stato=${if (state.rerouting) "ricalcolo" else "guida"}")
                append(" modo=${state.travelMode.name.lowercase()} sim=${state.simulated.b()}")
                append(" passo=${state.step?.stepNumber ?: "-"} manovra=${state.step?.maneuver?.name ?: "-"}")
                append(" alla_manovra=${state.distanceToStepM ?: "-"}m/${state.timeToStepS ?: "-"}s")
                append(" rimasti=${state.remainingDistanceM ?: "-"}m/${state.remainingTimeS ?: "-"}s")
                append(" navinfo_eta=${(nowMs - state.updatedAtMs) / 100 / 10.0}s")
                append(" percorso_v=${state.route?.version ?: "-"} punti=${state.route?.remaining?.size ?: 0}")
                append(" da_avvio=${(nowMs - state.startedAtMs) / 1000}s")
                state.reroutedAtMs?.let { append(" da_ricalcolo=${(nowMs - it) / 1000}s") }
            }
        }
        if (fix == null) {
            append(" fix=-")
        } else {
            append(" fix_eta=${(nowMs - fix.atMs) / 100 / 10.0}s")
            append(" prec=${fix.accuracyM?.let { "%.0f".format(Locale.ROOT, it) } ?: "-"}m")
            append(" vel=${fix.speedMps?.let { "%.1f".format(Locale.ROOT, it) } ?: "-"}m/s")
            append(" agganciato=${fix.snapped.b()}")
        }
    }

    /**
     * Parte della riga della finestra: NavInfo, invii alla lente (p50 e p95 con i falliti dentro: un
     * timeout vale i suoi 5 s, non sparisce dalla mediana come nel log di P1) e scarto della stima
     * della posizione (pura, testata).
     */
    fun windowFields(w: Window): String = buildString {
        append("navinfo=${w.navInfos} fix_n=${w.fixes} buco_max=${w.maxGapMs / 100 / 10.0}s")
        append(" lente=${w.sendMs.size}/${w.sendFailed}ko")
        val all = w.sendMs + w.failedMs
        append(" p50=${percentile(all, 50) ?: "-"}ms p95=${percentile(all, 95) ?: "-"}ms")
        if (w.predErrM.isNotEmpty()) {
            val e = w.predErrM.map { it.toLong() }
            append(" pred_err=${percentile(e, 50)}/${percentile(e, 95)}m")
        }
    }

    /** Rimanente al momento di una riga, per la velocità media della finestra dopo. */
    data class Progress(val remainingM: Int, val atMs: Long)

    /**
     * Velocità lungo il percorso nella finestra (0.7.4, per la simulazione lenta del P2 del 15/12):
     * `media` = metri di rimanente consumati dall'ultima riga diviso il tempo, `eta_media` =
     * rimanente diviso tempo rimanente dell'SDK (la velocità che l'SDK si aspetta per il resto, col
     * traffico). `vel` del fix basso con `eta_media` alto vuol dire simulatore o telefono rallentati;
     * tutti e due bassi, percorso lento per l'SDK (traffico). `media=-` dopo un ricalcolo (il
     * rimanente cresce) o alla prima riga. Pura, testata.
     */
    fun progressFields(prev: Progress?, state: NavState, nowMs: Long): String {
        val g = state as? NavState.Guiding ?: return ""
        val rem = g.remainingDistanceM ?: return ""
        val media = prev?.let { p ->
            val dt = nowMs - p.atMs
            val dm = p.remainingM - rem
            if (dt >= 1_000 && dm >= 0) "%.1f".format(Locale.ROOT, dm * 1000.0 / dt) else null
        } ?: "-"
        val eta = g.remainingTimeS?.takeIf { it > 0 }?.let { "%.1f".format(Locale.ROOT, rem.toDouble() / it) } ?: "-"
        return " media=${media}m/s eta_media=${eta}m/s"
    }

    /** Tipi del foreground service in breve: mic, dev, loc. */
    fun fgsTypes(type: Int): String {
        if (type == 0) return "-"
        val out = ArrayList<String>()
        if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) out.add("mic")
        if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE != 0) out.add("dev")
        if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0) out.add("loc")
        return out.joinToString("+").ifEmpty { "t$type" }
    }

    private fun Boolean.b() = if (this) 1 else 0

    // ── runtime ───────────────────────────────────────────────────────────

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val window = Window()
    private val buffer = ArrayDeque<String>()
    @Volatile private var fgsType = 0
    @Volatile private var ctx: Context? = null
    @Volatile private var voice: NavAudioPolicy? = null

    /**
     * Stato della lente per la riga (GlassesLink): collegamento, cadenza, ritardo stimato, modalità
     * ridotta. null = niente.
     */
    @Volatile var lensStatus: (() -> String?)? = null
    private var running = false
    /** Rimanente all'ultima riga (thread principale), per [progressFields]. */
    private var lastProgress: Progress? = null
    /** Tempo di CPU del processo all'ultima riga (ms), per [cpuField]. */
    private var lastCpuMs = -1L
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.ITALY)

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            emit()
            main.postDelayed(this, PERIOD_MS)
        }
    }

    /** Inizio della guida (motore, thread principale). */
    fun start(context: Context, voicePolicy: NavAudioPolicy?) {
        ctx = context.applicationContext
        voice = voicePolicy
        if (running) return
        running = true
        lastProgress = null
        lastCpuMs = -1L
        synchronized(lock) {
            window.roll()
            window.lastNavInfoMs = 0L
        }
        main.postDelayed(tick, PERIOD_MS)
    }

    /** Fine della navigazione: un'ultima riga e stop. */
    fun stop() {
        if (!running) return
        emit()
        running = false
        main.removeCallbacks(tick)
        voice = null
    }

    /** Una posizione agganciata arrivata dall'SDK (thread qualsiasi). */
    fun onFix() = synchronized(lock) { window.fixes++ }

    /**
     * Tempo di CPU del processo nella finestra (0.7.4, review punto 3): `cpu=Nms` su 10 s. Con il
     * ciclo stretto del pilota della 0.7.3 sarebbe vicino a 10.000 (un core pieno) o oltre; normale
     * qualche centinaio. Pura, testata: [nowCpuMs] e [prevCpuMs] da `Process.getElapsedCpuTime`.
     */
    fun cpuField(prevCpuMs: Long, nowCpuMs: Long): String =
        if (prevCpuMs < 0 || nowCpuMs < prevCpuMs) " cpu=-" else " cpu=${nowCpuMs - prevCpuMs}ms"

    /** Un NavInfo arrivato (thread principale). */
    fun onNavInfo(nowMs: Long = SystemClock.elapsedRealtime()) = synchronized(lock) { window.navInfo(nowMs) }

    /**
     * Un `sendContent` di un fotogramma di navigazione finito (GlassesLink, dopo l'invio): durata
     * dall'inizio dell'invio e riuscita. Thread qualsiasi.
     */
    fun recordLensSend(ms: Long, ok: Boolean) = synchronized(lock) { window.send(ms, ok) }

    /** Scarto in metri fra il rimanente stimato per un istante e quello vero (renderer). */
    fun recordPredError(m: Int) = synchronized(lock) { window.predError(m) }

    /** Tipo accettato dal foreground service (DatGlassesBridge.onForegroundType). */
    fun onForegroundType(type: Int) {
        fgsType = type
    }

    /** Righe registrate finora (le più vecchie oltre due ore sono scartate), per l'esportazione. */
    fun lines(): List<String> = synchronized(lock) { buffer.toList() }

    private fun emit() {
        val c = ctx ?: return
        val engine = Nav.engine(c)
        val now = SystemClock.elapsedRealtime()
        val st = engine.state.value
        val line = buildString {
            append(stateFields(st, engine.location.value, now))
            append(progressFields(lastProgress, st, now))
            lastProgress = (st as? NavState.Guiding)?.remainingDistanceM?.let { Progress(it, now) }
            val cpu = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(-1L)
            append(cpuField(lastCpuMs, cpu))
            lastCpuMs = cpu
            append(' ')
            synchronized(lock) {
                append(windowFields(window))
                window.roll()
            }
            runCatching { lensStatus?.invoke() }.getOrNull()?.let { append(' ').append(it) }
            val t = runCatching { Nav.tiles(c).stats() }.getOrNull()
            if (t != null) append(" tile=${t.requests}r/${t.cacheHits}h/${t.downloaded}d/${t.failed}f/${t.bytes / 1024}KB/${t.sessions}s")
            val g = GlassesSdk.firstGlasses()
            append(" occhiali=${g?.let { "${it.batteryPct}%${if (it.charging) "+" else ""}/${it.thermal.ifEmpty { "-" }}" } ?: "-"}")
            append(" telefono=${phoneBattery(c)}")
            append(" fgs=${fgsTypes(fgsType)}")
            voice?.let { append(" istruzioni=${it.instructions} ultima=${it.lastInstructionMs}ms") }
        }
        Log.println(Log.INFO, TAG, line)
        append(line)
    }

    /**
     * Evento della navigazione da tenere anche in release: logcat (`Log.println`, non tolto da R8)
     * e buffer esportabile, con il tag di chi scrive. MAI coordinate né nomi di luoghi o vie.
     * Thread qualsiasi.
     */
    fun event(tag: String, message: String) {
        Log.println(Log.INFO, tag, message)
        append("$tag $message")
    }

    private fun append(text: String) {
        synchronized(lock) {
            buffer.addLast("${stamp.format(Date())} $text")
            while (buffer.size > MAX_LINES) buffer.removeFirst()
        }
    }

    /** Batteria, temperatura e stato termico del telefono (M3). */
    private fun phoneBattery(c: Context): String = runCatching {
        val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (c.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus.toString()
        } else "-"
        "${if (pct >= 0) "$pct%" else "-"}/${if (temp != Int.MIN_VALUE) "%.1f".format(Locale.ROOT, temp / 10f) else "-"}C/t$thermal"
    }.getOrDefault("-")
}

/**
 * Log informativi della navigazione: come `Log.i`, ma sopravvivono a R8 e finiscono anche nel log
 * esportabile ([NavMetrics.event]). Per gli avvisi resta `Log.w` (R8 non lo toglie).
 */
object NavLog {
    fun i(tag: String, message: String) = NavMetrics.event(tag, message)
}
