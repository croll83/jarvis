package com.jarvis.voice.mobile.glasses.remote

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.android.gms.wearable.Wearable
import com.google.firebase.messaging.FirebaseMessaging
import com.jarvis.voice.glasses.GlassesLinkState
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.LensContent
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.GlassesPrefs
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavGuidance
import com.jarvis.voice.mobile.glasses.nav.NavOutcome
import com.jarvis.voice.mobile.glasses.nav.NavRequest
import com.jarvis.voice.mobile.glasses.nav.NavVoiceFlow
import com.jarvis.voice.mobile.service.JarvisForegroundService
import com.jarvis.voice.shared.HeadState
import com.jarvis.voice.shared.protocol.LiveWake
import com.jarvis.voice.shared.wear.DataLayer
import com.jarvis.voice.shared.wear.WatchGlasses
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Telecomando degli occhiali (build "glasses"), a livello di processo (TELECOMANDO.md, sezione 11).
 * Niente connessione persistente e niente servizio sempre acceso:
 *
 *  - il servizio glasses-remote sveglia il telefono con un messaggio FCM ad alta priorità
 *    ([JarvisMessagingService] -> [onPush]), firmato con una chiave derivata dal token del
 *    telefono ([RemotePush]);
 *  - un comando `ask`/`live` va al foreground service già acceso, oppure lo fa nascere con il
 *    microfono da [WakeActivity] ("Mostra sopra altre app"), oppure diventa la notifica "tocca
 *    per parlare" ([RemoteWake]); poi [RemoteDispatcher] chiama [GlassesLink.start] come la
 *    notifica di Jarvis e manda l'ack in HTTP ([RemoteApi], porta privata in Tailscale);
 *  - il comando `casa` apre il menu Casa sulla lente senza microfono: il service nasce direttamente
 *    da FCM con il tipo connectedDevice, e a menu chiuso si ferma dopo [NO_TURN_GRACE_MS];
 *  - il foreground service avviato dal telecomando resta acceso per la "finestra calda" dopo
 *    l'ultimo turno, poi si ferma da solo; avviato dall'app resta acceso finché Jarvis è in
 *    primo piano, poi torna anche lui alla finestra calda (niente servizio né notifica permanenti);
 *  - ogni messaggio FCM ad alta priorità produce qualcosa di visibile (notifica del service,
 *    "tocca per parlare" o un avviso breve e silenzioso), altrimenti Android e FCM declassano
 *    i messaggi successivi (TELECOMANDO.md 11.1, V7 e V8);
 *  - mentre il service è acceso lo stato (microfono, occhiali, modalità) va al servizio, al più
 *    uno al secondo, e ogni [STATE_KEEPALIVE_MS] durante un turno o una live;
 *  - abbinamento: la richiesta arriva come notifica (FCM `pair`), i dettagli li scarica
 *    [PairApproveActivity] dal servizio; avvisi del servizio in una notifica di riepilogo;
 *  - "mostra sugli occhiali" (fase 4, FCM `show`): il contenuto si scarica in tailnet e va sulla
 *    lente con [LensShowDispatcher], anche avviando il foreground service (tipo connectedDevice);
 *  - pulsante "Jarvis occhiali" dell'orologio ([onWatchCommand]): stessi percorsi WARM, WAKE e TAP
 *    del telecomando, esito all'orologio invece che al servizio.
 */
object RemoteControl {
    private const val TAG = "RemoteControl"
    private const val WAKE_MS = 15_000L
    /** Il FID si rimanda almeno ogni tanto, anche se non cambia (manage-tokens di Firebase). */
    const val FID_REFRESH_MS = 7L * 24 * 3600 * 1000
    /** Service avviato dal telecomando senza nessun turno partito: si ferma presto. */
    private const val NO_TURN_GRACE_MS = 15_000L
    /** Passo del controllo della finestra calda a CPU sveglia (i delay non contano il sonno). */
    private const val WARM_TICK_MS = 30_000L
    private const val WARM_ALARM_TAG = "jarvis:remote-warm"
    private const val STATE_MIN_INTERVAL_MS = 1_000L
    /** Stato rimandato durante un turno o una live: il servizio considera vecchio uno stato oltre 30 s. */
    private const val STATE_KEEPALIVE_MS = 20_000L
    /**
     * Ack dal thread di FCM: si aspetta al più questo, poi l'invio continua da solo. Il thread
     * di FCM è uno solo: uno stop non deve restare in coda dietro un ack lento.
     */
    private const val PUSH_ACK_WAIT_MS = 800L
    /** App in background: attesa prima di rendere il service alla finestra calda. */
    private const val HIDDEN_DEBOUNCE_MS = 1_000L
    /** Notifica "tocca per parlare": dopo un minuto sparisce. */
    private const val TAP_TIMEOUT_MS = 60_000L

    private const val CHANNEL_PAIR = "jarvis_remote_pair"
    /** Avvisi del servizio: importanza bassa, nessun suono (chi conosce l'hostname non fa squillare il telefono). */
    private const val CHANNEL_ALERT = "jarvis_remote_alerts"
    /** Comandi da toccare (ripiego) e prova: importanza alta. */
    private const val CHANNEL_CMD = "jarvis_remote_cmd"
    /** Avviso breve e silenzioso per i comandi che non hanno altro di visibile. */
    private const val CHANNEL_NOTICE = "jarvis_remote_notice"
    private const val NOTICE_TIMEOUT_MS = 15_000L
    private const val NOTIF_PAIR = 7101
    private const val NOTIF_ALERT = 7102
    private const val NOTIF_TAP = 7104
    private const val NOTIF_TEST = 7105
    private const val NOTIF_NOTICE = 7106
    private const val MAX_WATCH_SINKS = 16
    /** Service nato solo per un contenuto della lente: si ferma subito dopo. */
    private const val LENS_ONLY_GRACE_MS = 1_000L
    private const val EXTRA_SHOW_ID = "lens_show_id"
    private const val EXTRA_SHOW_AT = "lens_show_at"
    private const val EXTRA_SHOW_PRIO = "lens_show_prio"
    private const val EXTRA_SHOW_LAT = "lens_show_lat"

    private lateinit var appCtx: Context
    private val prefs: GlassesPrefs by lazy { GlassesPrefs(appCtx) }
    private val main = Handler(Looper.getMainLooper())
    /** Processo: HTTP e lavori brevi. Mai cancellato. */
    private val io = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.w(TAG, "coroutine: ${e.message}") }
    )

    private val api: RemoteApi by lazy { RemoteApi(RemoteApi.defaultClient(), ::endpoint) }
    private val gate = RemotePushGate(System::currentTimeMillis)
    private val wakeLock: PowerManager.WakeLock by lazy {
        (appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:remote-cmd")
            .also { it.setReferenceCounted(false) }
    }

    private val dispatcher: RemoteDispatcher by lazy {
        RemoteDispatcher(
            target = LinkTarget,
            runOnMain = { block -> main.post(block) },
            runIo = { block -> io.launch { block() } },
            ack = { a -> sendAck(a) },
            onMicDenied = { cmd -> showTapNotification(cmd) },
        )
    }

    private val wake: RemoteWake by lazy { RemoteWake(WakeEnv) }

    /** Esiti dei comandi dell'orologio, per id (ultimi [MAX_WATCH_SINKS]): [sendAck] li manda lì. */
    private val watchSinks = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, AckSink>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AckSink>?) = size > MAX_WATCH_SINKS
        }
    )

    private val showDispatcher: LensShowDispatcher by lazy { LensShowDispatcher(ShowEnv) }
    /** Contenuti per la lente in lavorazione (scaricamento, apertura): il service non va fermato. */
    private val _lensShowBusy = MutableStateFlow(0)
    /** Contenuti passati al foreground service che sta nascendo: se muore prima, ack `fgs_denied`. */
    private val pendingShows = java.util.concurrent.ConcurrentHashMap<String, PushMeta>()
    /** Il service è nato da un contenuto per la lente: finito quello, si ferma subito. */
    @Volatile private var lensOnlyStart = false

    // ── foreground service ──────────────────────────────────────────────────
    private var serviceScope: CoroutineScope? = null
    /** Avvii del service visti da onServiceCreate: il primo decide chi lo possiede. */
    private var starts = 0
    /**
     * Il service segue la finestra calda: nato da un comando del telecomando, oppure dell'app
     * ma con Jarvis non più in primo piano. false = app in primo piano, resta acceso.
     */
    private val _owned = MutableStateFlow(false)
    @Volatile private var ranTurn = false
    /** Activity di Jarvis avviate (visibili): a zero il service torna alla finestra calda. */
    private var startedActivities = 0

    /** Il foreground service acceso è del telecomando: si fermerà dopo la finestra calda. */
    val serviceOwnedByRemote: Boolean get() = _owned.value

    /** Totali degli avvisi mostrati nella notifica di riepilogo (si azzerano quando sparisce). */
    private val alertTotals = linkedMapOf<String, Int>()
    private var alertsSince = 0L

    private val _enabled = MutableStateFlow(false)
    /** Interruttore "Telecomando attivo". */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** Ultimo contatto con glasses-remote. */
    data class Contact(val at: Long, val ok: Boolean, val why: String)

    private val _contact = MutableStateFlow<Contact?>(null)
    val contact: StateFlow<Contact?> = _contact.asStateFlow()

    private val _pairRequest = MutableStateFlow<PairRequest?>(null)
    /** Richiesta di abbinamento in attesa dell'approvazione (scaricata dal servizio). */
    val pairRequest: StateFlow<PairRequest?> = _pairRequest.asStateFlow()

    private val _devices = MutableStateFlow<List<PairedDevice>?>(null)
    /** Occhiali abbinati secondo il servizio (null = lista non ancora ricevuta). */
    val devices: StateFlow<List<PairedDevice>?> = _devices.asStateFlow()

    private val _fidSentAt = MutableStateFlow(0L)
    /** Ultimo invio riuscito del FID al servizio (0 = mai). */
    val fidSentAt: StateFlow<Long> = _fidSentAt.asStateFlow()

    /** Ricalcolo dello stato quando cambia una preferenza che non è un flow (HFP). */
    private val prefsTick = MutableStateFlow(0)

    fun init(context: Context) {
        if (!::appCtx.isInitialized) {
            appCtx = context.applicationContext
            RemoteDiary.init(appCtx)
            _enabled.value = prefs.remoteEnabled
            _fidSentAt.value = prefs.remoteFidSentAt
            (appCtx as? Application)?.registerActivityLifecycleCallbacks(ActivityCounter)
        }
    }

    /**
     * Jarvis non è più in primo piano: un service dell'app torna alla finestra calda e si ferma
     * dopo [GlassesPrefs.remoteWarmMin] minuti a riposo. Così l'app aperta per un controllo non
     * lascia un servizio e una notifica permanenti (TELECOMANDO.md 11.13, punto 2).
     */
    private object ActivityCounter : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            startedActivities++
        }

        override fun onActivityStopped(activity: Activity) {
            startedActivities = (startedActivities - 1).coerceAtLeast(0)
            // Rotazione o apertura del Fold: l'activity torna subito
            if (startedActivities == 0 && !activity.isChangingConfigurations) {
                main.postDelayed({ if (startedActivities == 0) onAppHidden() }, HIDDEN_DEBOUNCE_MS)
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    private fun onAppHidden() {
        if (!GlassesLink.attached.value || _owned.value) return
        Log.i(TAG, "Jarvis in background: il foreground service torna alla finestra calda")
        ranTurn = true
        _owned.value = true
    }

    /**
     * Avvio del processo ([FcmInitProvider]), anche da freddo per un messaggio FCM: auto-init di
     * FCM secondo l'interruttore, FID rimandato se l'ultimo invio ha più di [FID_REFRESH_MS].
     */
    fun onProcessStart(context: Context) {
        init(context)
        if (!FirebaseInit.ready || !prefs.remoteEnabled || prefs.remoteToken.isBlank()) return
        val fid = prefs.remoteFid
        if (fid.isEmpty()) {
            registerFcm()
        } else if (System.currentTimeMillis() - prefs.remoteFidSentAt > FID_REFRESH_MS) {
            io.launch { uploadFid(fid) }
        }
    }

    // ── FCM ─────────────────────────────────────────────────────────────────

    /**
     * onRegistered: FID nuovo o confermato da FCM. Bloccante (thread di Firebase): finito il
     * callback il processo può essere congelato, quindi l'invio avviene qui.
     */
    fun onFid(context: Context, fid: String) {
        init(context)
        if (fid.isBlank()) return
        val changed = fid != prefs.remoteFid
        prefs.remoteFid = fid
        if (changed) {
            prefs.remoteFidSentAt = 0L
            _fidSentAt.value = 0L
        }
        if (prefs.remoteToken.isBlank()) return
        uploadFid(fid)
    }

    /** Auto-init di FCM acceso e registrazione: [onFid] arriva da [JarvisMessagingService]. */
    private fun registerFcm() {
        if (!FirebaseInit.ready) return
        runCatching {
            val fm = FirebaseMessaging.getInstance()
            fm.isAutoInitEnabled = true
            fm.register()
        }.onFailure { Log.w(TAG, "registrazione FCM non avviata: ${it.message}") }
    }

    private fun uploadFid(fid: String): Boolean {
        val r = api.registerFid(fid, appVersion(), prefs.remoteEnabled)
        note(r, "FID")
        if (r is RemoteApi.Result.Ok) {
            val now = System.currentTimeMillis()
            prefs.remoteFidSentAt = now
            _fidSentAt.value = now
            return true
        }
        return false
    }

    /**
     * Messaggio FCM, sul thread di Firebase (uno solo per tutti i messaggi). Bloccante al più
     * per l'attesa del service di [RemoteWake] (2,5 s) più [PUSH_ACK_WAIT_MS] per un ack: finito
     * onMessageReceived il processo può essere congelato, ma uno stop in coda non deve aspettare
     * troppo.
     */
    fun onPush(context: Context, data: Map<String, String>, meta: PushMeta, receivedAt: Long = System.currentTimeMillis()) {
        init(context)
        val token = prefs.remoteToken
        if (token.isBlank()) {
            Log.w(TAG, "messaggio FCM senza token del telefono: ignorato")
            return
        }
        when (val v = gate.check(data, RemotePush.pushKey(token))) {
            is RemotePushGate.Verdict.Drop -> Log.w(TAG, "messaggio FCM scartato: ${v.why}")
            is RemotePushGate.Verdict.Reject -> {
                Log.w(TAG, "messaggio ${v.id} rifiutato: ${v.reason} (prio ${meta.prio}, ${meta.latMs} ms)")
                if (data["t"] == "show") {
                    showNotice("Contenuto per gli occhiali arrivato in ritardo: non mostrato.")
                    ackShowFromPush(ShowAck.fail(v.id, ShowAck.EXPIRED))
                    return
                }
                showNotice(
                    if (v.reason == RemoteReason.EXPIRED) {
                        "Comando arrivato in ritardo" + (meta.latMs?.let { " ($it ms)" } ?: "") + ": non eseguito."
                    } else {
                        "Comando non riconosciuto: aggiorna Jarvis."
                    }
                )
                ackFromPush(RemoteAck.fail(v.id, v.reason, meta))
            }
            is RemotePushGate.Verdict.Accept -> when (val m = v.msg) {
                is RemotePush.Cmd -> onCmd(m, meta)
                is RemotePush.Pair -> onPairPush(m)
                is RemotePush.Alert -> onAlert(m.kind, m.n)
                is RemotePush.Test -> onTest(m, meta)
                is RemotePush.Show -> onShow(m, meta, receivedAt)
            }
        }
    }

    private fun onCmd(cmd: RemotePush.Cmd, meta: PushMeta) {
        wake()
        Log.i(TAG, "cmd ${cmd.id} ${cmd.cmd.wire}: prio ${meta.prio}, ${meta.latMs} ms da FCM")
        if (cmd.cmd == RemoteCmd.STOP) {
            // Messaggio ad alta priorità: sempre qualcosa di visibile (V7)
            showNotice("Stop dagli occhiali.")
            if (GlassesLink.attached.value) {
                dispatcher.dispatch(cmd, meta)
            } else {
                // Niente service, niente turno: già fermo
                ackFromPush(RemoteAck.ok(cmd.id, RemoteAck.RESULT_STOPPED, meta))
            }
            return
        }
        if (!prefs.remoteEnabled) {
            showNotice("Telecomando spento sul telefono: comando ignorato.")
            ackFromPush(RemoteAck.fail(cmd.id, RemoteReason.DISABLED, meta))
            return
        }
        if (cmd.cmd == RemoteCmd.CASA && !prefs.home) {
            // Si sa già: inutile accendere il service
            showNotice("Casa sugli occhiali è spenta nelle impostazioni: comando ignorato.")
            ackFromPush(RemoteAck.fail(cmd.id, RemoteReason.HOME_OFF, meta))
            return
        }
        pendingMeta[cmd.id] = meta
        val outcome = wake.handle(cmd)
        pendingMeta.remove(cmd.id)
        Log.i(TAG, "cmd ${cmd.id}: $outcome")
    }

    /** Meta dei comandi in attesa del service, per l'ack di [WakeEnv.fallback]. */
    private val pendingMeta = java.util.concurrent.ConcurrentHashMap<String, PushMeta>()

    private object WakeEnv : RemoteWake.Env {
        override fun serviceReady(cmd: RemoteCmd) =
            GlassesLink.attached.value && (cmd == RemoteCmd.CASA || GlassesLink.micArmed.value)
        override fun canDrawOverlays() = Settings.canDrawOverlays(appCtx)
        override fun dispatchWarm(cmd: RemotePush.Cmd) {
            val fromWatch = watchSinks.containsKey(cmd.id)
            // La notifica del service c'è già, ma non è nuova: un avviso breve per FCM (V7)
            if (!fromWatch) showNotice(
                when (cmd.cmd) {
                    RemoteCmd.LIVE -> "Live dagli occhiali."
                    RemoteCmd.CASA -> "Casa dagli occhiali."
                    else -> "Turno dagli occhiali."
                }
            )
            dispatcher.dispatch(cmd, pendingMeta[cmd.id], requireRemoteOn = !fromWatch)
        }
        override fun startService(cmd: RemotePush.Cmd): Boolean = try {
            ContextCompat.startForegroundService(appCtx, RemoteIntents.service(appCtx, cmd, pendingMeta[cmd.id], tapped = false))
            true
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException (messaggio declassato) o SecurityException
            Log.w(TAG, "cmd ${cmd.id}: foreground service non avviato da FCM: ${e.javaClass.simpleName} ${e.message}")
            false
        }
        override fun startWakeActivity(cmd: RemotePush.Cmd): Boolean = try {
            appCtx.startActivity(WakeActivity.intent(appCtx, cmd, pendingMeta[cmd.id], fromWatch = watchSinks.containsKey(cmd.id)))
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "WakeActivity non avviata: ${e.message}")
            false
        }

        override fun fallback(cmd: RemotePush.Cmd) {
            // Notifiche spente: la lente non deve dire "tocca la notifica" se la notifica non c'è
            val shown = showTapNotification(cmd)
            val reason = if (shown) RemoteReason.TAP_NEEDED else RemoteReason.NOTIFICATIONS_OFF
            ackFromPush(RemoteAck.fail(cmd.id, reason, pendingMeta[cmd.id]))
        }
    }

    /**
     * POST /phone/ack: true = il comando vale ancora, false = chiuderlo, null = non consegnato. I
     * comandi dell'orologio rispondono all'orologio ([watchSinks]).
     */
    private fun sendAck(a: RemoteAck): Boolean? {
        watchSinks.remove(a.id)?.let { return it.send(a) }
        val r = api.ack(a)
        note(r, "ack")
        return r.valueOrNull()
    }

    /**
     * Ack di un comando non eseguito, dal thread di FCM: si aspetta al più [PUSH_ACK_WAIT_MS],
     * poi il thread passa al messaggio dopo e l'invio finisce da solo (il wakelock di [wake]
     * tiene sveglia la CPU).
     */
    private fun ackFromPush(a: RemoteAck) {
        val done = CountDownLatch(1)
        io.launch {
            try {
                sendAck(a)
            } finally {
                done.countDown()
            }
        }
        if (!done.await(PUSH_ACK_WAIT_MS, TimeUnit.MILLISECONDS)) {
            Log.i(TAG, "ack ${a.id} ancora in corso: il thread di FCM passa oltre")
        }
    }

    // ── foreground service ──────────────────────────────────────────────────

    fun onServiceCreate(s: LifecycleService) {
        init(s)
        starts = 0
        _owned.value = false
        ranTurn = false
        serviceScope?.let { it.coroutineContext[Job]?.cancel() }
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.w(TAG, "service: ${e.message}") }
        )
        serviceScope = scope
        scope.launch { postStates() }
        scope.launch { warmWindow() }
    }

    fun onServiceDestroy() {
        serviceScope?.let { it.coroutineContext[Job]?.cancel() }
        serviceScope = null
        _owned.value = false
        if (!::appCtx.isInitialized) return
        // Service morto prima di prendere i contenuti (startForeground rifiutato): l'esito si sa subito
        for (id in pendingShows.keys.toList()) {
            val meta = pendingShows.remove(id) ?: continue
            io.launch { note(api.ackShow(ShowAck.fail(id, ShowAck.FGS_DENIED).with(meta)), "ack del contenuto") }
        }
        _lensShowBusy.value = 0
        if (prefs.remoteToken.isNotBlank()) {
            val on = prefs.remoteEnabled
            io.launch { note(api.state(RemoteState.closed(on)), "stato") }
        }
    }

    /**
     * onStartCommand del foreground service (thread principale). Comandi del telecomando: da
     * [WakeActivity] (attesi dal thread di FCM) o dalla notifica di ripiego (`tapped`). Il primo
     * avvio decide chi possiede il service: il telecomando (si ferma dopo la finestra calda) o
     * l'app (resta acceso finché Jarvis è in primo piano, poi finestra calda, vedi [onAppHidden]).
     * Mai START_STICKY: un riavvio automatico da background non avrebbe il microfono, e il
     * telecomando non ha più bisogno di un service sempre acceso.
     */
    fun onServiceStart(s: LifecycleService, intent: Intent?): Int {
        init(s)
        val first = starts++ == 0
        if (first) lensOnlyStart = intent?.action == JarvisForegroundService.ACTION_LENS_SHOW
        if (intent?.action != RemoteIntents.ACTION_REMOTE_CMD) {
            if (intent != null && _owned.value) Log.i(TAG, "service riaperto dall'app: acceso finché Jarvis è in primo piano")
            if (intent != null) _owned.value = startedActivities == 0
            return Service.START_NOT_STICKY
        }
        if (first) _owned.value = true
        val p = RemoteIntents.parse(intent) ?: return Service.START_NOT_STICKY
        if (p.tapped) {
            NotificationManagerCompat.from(appCtx).cancel(NOTIF_TAP)
            dispatcher.dispatch(p.cmd, p.meta, tapped = true, checkGlasses = false, requireRemoteOn = !p.fromWatch)
            return Service.START_NOT_STICKY
        }
        when (wake.claim(p.cmd.id)) {
            RemoteWake.Claims.Claim.ABANDONED ->
                Log.w(TAG, "cmd ${p.cmd.id}: arrivato dopo il ripiego sulla notifica, non eseguito")
            // UNKNOWN: processo ricreato nel frattempo; il dispatcher ricontrolla la scadenza
            else -> dispatcher.dispatch(p.cmd, p.meta, checkGlasses = false, requireRemoteOn = !p.fromWatch)
        }
        return Service.START_NOT_STICKY
    }

    /**
     * Stato al servizio mentre il foreground service è acceso, al più uno al secondo. Durante un
     * turno o una live lo stato si rimanda ogni [STATE_KEEPALIVE_MS] anche se non cambia: oltre
     * 30 s il servizio lo considera vecchio, e la pagina nasconderebbe Stop a metà di una live.
     */
    private suspend fun postStates() {
        var lastSent = 0L
        stateFlow().distinctUntilChanged().collectLatest { st ->
            if (prefs.remoteToken.isBlank()) return@collectLatest
            val wait = lastSent + STATE_MIN_INTERVAL_MS - SystemClock.elapsedRealtime()
            if (wait > 0) delay(wait)
            while (true) {
                lastSent = SystemClock.elapsedRealtime()
                withContext(Dispatchers.IO) { note(api.state(st), "stato") }
                if (st.mode == "idle") break
                delay(STATE_KEEPALIVE_MS)
            }
        }
    }

    /**
     * Finestra calda: service del telecomando (o dell'app non più in primo piano), fermo dopo
     * [GlassesPrefs.remoteWarmMin] minuti a riposo ([NO_TURN_GRACE_MS] se nessun turno è
     * partito). A riposo vuol dire niente turno o live né degli occhiali né del telefono, e
     * nessuna navigazione (DESIGN-navigazione.md, compito 12: la navigazione conta come lavoro in
     * corso, il service tiene la sessione con gli occhiali per la lente).
     */
    private suspend fun warmWindow() {
        val c = GlassesLink.controller
        val phone = JarvisRuntime.controller
        val lens = combine(GlassesLink.lensContentActive, _lensShowBusy) { shown, pending -> shown || pending > 0 }
        // Navigazione attiva = occupato, e un suo cambio rifà il conto
        val nav = Nav.engine(appCtx).state.map { NavGuidance.isActive(it) }.distinctUntilChanged()
        combine(c.state, c.liveHub, phone.state, phone.liveHub, _owned) { _, _, _, _, owned ->
            anyBusy() to owned
        }.combine(lens) { (busy, owned), onLens -> Triple(busy, owned, onLens) }
            .combine(nav) { (busy, owned, onLens), navigating -> Triple(busy || navigating, owned, onLens) }
            .distinctUntilChanged().collectLatest { (busy, owned, onLens) ->
                if (busy) {
                    ranTurn = true
                    return@collectLatest
                }
                // Contenuto sulla lente (o in arrivo): il service serve alla sessione con gli occhiali
                if (onLens) return@collectLatest
                if (!owned) return@collectLatest
                // Service nato solo per un contenuto della lente: finito quello, si ferma subito
                val grace = when {
                    ranTurn -> prefs.remoteWarmMin * 60_000L
                    lensOnlyStart -> LENS_ONLY_GRACE_MS
                    else -> NO_TURN_GRACE_MS
                }
                awaitElapsed(grace)
                if (_owned.value && !anyBusy() && !lensBusy()) {
                    Log.i(TAG, "finestra calda finita: foreground service fermato")
                    main.post { if (_owned.value && !anyBusy() && !lensBusy()) JarvisForegroundService.stop(appCtx) }
                }
            }
    }

    private fun lensBusy(): Boolean = GlassesLink.lensContentActive.value || _lensShowBusy.value > 0

    // ── D: "mostra sugli occhiali" ──────────────────────────────────────────

    /**
     * FCM `show` (thread di Firebase): preferenza spenta = ack `disabled`; service già acceso =
     * direttamente al [LensShowDispatcher]; altrimenti foreground service con [JarvisForegroundService.ACTION_LENS_SHOW]
     * (tipo connectedDevice: senza microfono si avvia anche da background con un FCM ad alta
     * priorità, da verificare su Android 17, F9). Rifiutato da Android = ack `fgs_denied`.
     */
    private fun onShow(m: RemotePush.Show, meta: PushMeta, receivedAt: Long) {
        wake()
        Log.i(TAG, "contenuto per la lente ${m.id}: prio ${meta.prio}, ${meta.latMs} ms da FCM")
        // prefs di RemoteControl: da freddo (processo nato per FCM) GlassesLink non è inizializzato.
        // Il tipo del contenuto si sa solo dopo lo scaricamento: `disabled` subito solo se sono
        // spente sia "Contenuti di Jarvis sulla lente" sia "Navigazione a voce" (DESIGN-nav-voce.md 3.3.2)
        if (!prefs.lensFromJarvis && !prefs.navVoice) {
            ackShowFromPush(ShowAck.fail(m.id, ShowAck.DISABLED).with(meta))
            return
        }
        _lensShowBusy.update { it + 1 }
        if (GlassesLink.attached.value) {
            io.launch { runShow(m.id, receivedAt, meta) }
            return
        }
        val i = Intent(appCtx, JarvisForegroundService::class.java)
            .setAction(JarvisForegroundService.ACTION_LENS_SHOW)
            .putExtra(EXTRA_SHOW_ID, m.id)
            .putExtra(EXTRA_SHOW_AT, receivedAt)
            .putExtra(EXTRA_SHOW_PRIO, meta.prio)
        meta.latMs?.let { i.putExtra(EXTRA_SHOW_LAT, it) }
        try {
            pendingShows[m.id] = meta
            ContextCompat.startForegroundService(appCtx, i)
        } catch (e: RuntimeException) {
            pendingShows.remove(m.id)
            // ForegroundServiceStartNotAllowedException (IllegalStateException) o SecurityException
            Log.w(TAG, "contenuto ${m.id}: foreground service non avviato: ${e.javaClass.simpleName} ${e.message}")
            _lensShowBusy.update { (it - 1).coerceAtLeast(0) }
            ackShowFromPush(ShowAck.fail(m.id, ShowAck.FGS_DENIED).with(meta))
        }
    }

    /** onStartCommand del foreground service con [JarvisForegroundService.ACTION_LENS_SHOW]. */
    fun onLensShowIntent(service: LifecycleService, intent: Intent) {
        init(service)
        val id = intent.getStringExtra(EXTRA_SHOW_ID)?.takeIf { RemotePushGate.SHOW_ID.matches(it) } ?: run {
            _lensShowBusy.update { (it - 1).coerceAtLeast(0) }
            return
        }
        pendingShows.remove(id)
        val at = intent.getLongExtra(EXTRA_SHOW_AT, System.currentTimeMillis())
        val meta = intent.getStringExtra(EXTRA_SHOW_PRIO)?.let {
            PushMeta(it, if (intent.hasExtra(EXTRA_SHOW_LAT)) intent.getLongExtra(EXTRA_SHOW_LAT, 0L) else null)
        }
        io.launch { runShow(id, at, meta) }
    }

    private fun runShow(id: String, receivedAt: Long, meta: PushMeta?) {
        try {
            showDispatcher.run(id, receivedAt, meta)
        } finally {
            _lensShowBusy.update { (it - 1).coerceAtLeast(0) }
        }
    }

    private fun ackShowFromPush(a: ShowAck) {
        val done = CountDownLatch(1)
        io.launch {
            try {
                note(api.ackShow(a), "ack del contenuto")
            } finally {
                done.countDown()
            }
        }
        done.await(PUSH_ACK_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    private object ShowEnv : LensShowDispatcher.Env {
        override fun enabled() = prefs.lensFromJarvis
        override fun navEnabled() = prefs.navVoice
        override fun nav(req: NavRequest, show: NavVoiceFlow.Show): NavOutcome =
            NavVoiceFlow.get(appCtx).run(req, show.lensWaitMs, show)
        override fun fetch(id: String) = api.fetchShow(id)
        override fun glasses(): LensShowDispatcher.GlassesView {
            val all = GlassesSdk.devices.value.values
            val g = GlassesSdk.firstGlasses()
            return LensShowDispatcher.GlassesView(
                known = all.isNotEmpty(),
                connected = all.any { it.link != GlassesLinkState.DISCONNECTED },
                hingeOpen = g?.hingeOpen,
                worn = g?.worn,
            )
        }
        override fun show(content: LensContent, id: String, waitMs: Long) = GlassesLink.pushContent(content, id, waitMs)
        override fun ack(ack: ShowAck) = note(api.ackShow(ack), "ack del contenuto")
    }

    // ── E: pulsante "Jarvis occhiali" dell'orologio ──────────────────────────

    /**
     * Comando dall'orologio ([DataLayer.PATH_GLASSES], thread del WearableListenerService): come un
     * comando del telecomando con `exp` = ora + 4 s (percorsi WARM, WAKE e TAP di [RemoteWake]),
     * esito all'orologio. L'interruttore "Telecomando attivo" non conta: vale per le Web App.
     * Bloccante al più per l'attesa di [RemoteWake].
     */
    fun onWatchCommand(context: Context, nodeId: String, payload: ByteArray) {
        init(context)
        val c = WatchGlasses.parseCommand(payload)
        if (c == null) {
            Log.w(TAG, "comando dell'orologio non valido")
            return
        }
        val cmd = RemoteCmd.of(c.cmd) ?: return
        wake()
        Log.i(TAG, "comando dell'orologio ${c.id} ${c.cmd}")
        val sink = AckSink { a -> sendToWatch(nodeId, a); true }
        val rc = RemotePush.Cmd(c.id, cmd, System.currentTimeMillis() + WatchGlasses.CMD_TTL_MS)
        if (cmd == RemoteCmd.STOP) {
            if (GlassesLink.attached.value) {
                watchSinks[c.id] = sink
                dispatcher.dispatch(rc, null, requireRemoteOn = false)
            } else {
                sink.send(RemoteAck.ok(c.id, RemoteAck.RESULT_STOPPED, null))
            }
            return
        }
        watchSinks[c.id] = sink
        val outcome = wake.handle(rc)
        Log.i(TAG, "comando dell'orologio ${c.id}: $outcome")
    }

    private fun sendToWatch(nodeId: String, a: RemoteAck) {
        val ack = if (a.ok) WatchGlasses.Ack.ok(a.id, a.result ?: RemoteAck.RESULT_STARTED)
        else WatchGlasses.Ack.fail(a.id, a.reason ?: "")
        runCatching {
            Wearable.getMessageClient(appCtx).sendMessage(nodeId, DataLayer.PATH_GLASSES_ACK, WatchGlasses.ackBytes(ack))
        }.onFailure { Log.w(TAG, "esito all'orologio non mandato: ${it.message}") }
    }

    /** Turno o live in corso, degli occhiali o del telefono, oppure una navigazione attiva. */
    private fun anyBusy(): Boolean {
        val phone = JarvisRuntime.controller
        return GlassesLink.isBusy() || navActive() || phone.liveHub.value ||
            (phone.state.value != HeadState.IDLE && phone.state.value != HeadState.ERROR)
    }

    /**
     * Navigazione in corso (percorso in calcolo, guida, card d'arrivo). Non sta in
     * GlassesLink.isBusy(): lì "occupato" vuol dire che un ingresso varrebbe come un tocco, e con
     * la navigazione attiva "Parla" deve ancora aprire un turno.
     */
    private fun navActive(): Boolean = NavGuidance.isActive(Nav.engine(appCtx).state.value)

    /**
     * Attesa sul tempo reale ([SystemClock.elapsedRealtime]). I delay non contano il sonno della
     * CPU: a CPU sveglia si controlla a passi di [WARM_TICK_MS], e un allarme non-wakeup
     * (nessun risveglio in più) scatta appena il telefono si sveglia, per esempio quando Marco
     * guarda lo schermo, così la notifica non resta oltre la finestra.
     */
    private suspend fun awaitElapsed(ms: Long) {
        if (ms <= 0) return
        val deadline = SystemClock.elapsedRealtime() + ms
        val fired = CompletableDeferred<Unit>()
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val listener = AlarmManager.OnAlarmListener { fired.complete(Unit) }
        runCatching { am.set(AlarmManager.ELAPSED_REALTIME, deadline, WARM_ALARM_TAG, listener, main) }
            .onFailure { Log.w(TAG, "allarme della finestra calda non impostato: ${it.message}") }
        try {
            while (!fired.isCompleted) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                withTimeoutOrNull(left.coerceAtMost(WARM_TICK_MS)) { fired.await() }
            }
        } finally {
            runCatching { am.cancel(listener) }
        }
    }

    // ── impostazioni ────────────────────────────────────────────────────────

    /**
     * "Telecomando attivo": acceso = auto-init di FCM e FID al servizio; spento = il servizio
     * risponde `disabled` senza chiamare Google. La registrazione resta sul servizio, così la
     * riaccensione è immediata. Bloccante.
     */
    suspend fun setEnabled(on: Boolean): Boolean = withContext(Dispatchers.IO) {
        prefs.remoteEnabled = on
        _enabled.value = on
        prefsTick.value++
        if (FirebaseInit.ready) {
            runCatching { FirebaseMessaging.getInstance().isAutoInitEnabled = on }
        }
        syncWithServer()
    }

    /** Token o indirizzo cambiati: FID al servizio (nuovo token = forse un servizio nuovo). */
    suspend fun saveEndpoint(token: String, baseUrl: String): Boolean = withContext(Dispatchers.IO) {
        prefs.remoteToken = token
        prefs.remoteUrl = baseUrl
        prefs.remoteFidSentAt = 0L
        _fidSentAt.value = 0L
        _devices.value = null
        syncWithServer()
    }

    /**
     * Allinea il servizio: con il telecomando acceso e il FID noto lo manda (porta anche
     * `remote_on`); senza FID chiede la registrazione a FCM ([onFid] lo manderà) e intanto
     * aggiorna l'interruttore; spento, solo l'interruttore. Bloccante.
     */
    private fun syncWithServer(): Boolean {
        if (prefs.remoteToken.isBlank()) return false
        val on = prefs.remoteEnabled
        val fid = prefs.remoteFid
        if (on && fid.isNotEmpty()) return uploadFid(fid)
        if (on) registerFcm()
        val r = api.config(on)
        note(r, "configurazione")
        return r is RemoteApi.Result.Ok
    }

    /** Una preferenza che entra nello stato è cambiata (HFP). */
    fun refreshState() {
        prefsTick.value++
    }

    /** Apre la finestra di abbinamento (5 minuti) sul servizio. */
    suspend fun openPairWindow(): Boolean = call("abbinamento") { api.pairWindow(true) } != null

    /** Scarica la richiesta di abbinamento in sospeso (null = nessuna o servizio irraggiungibile). */
    suspend fun fetchPairRequest(): PairRequest? {
        val r = call("abbinamento") { api.pairPending() }
        _pairRequest.value = r
        return r
    }

    /** Da chiamare solo dopo BiometricPrompt riuscito. */
    suspend fun approve(req: PairRequest, name: String): Boolean {
        val ok = call("abbinamento") { api.pairApprove(req.pairId, name) } == true
        if (ok) clearPair(req)
        refreshDevices()
        return ok
    }

    suspend fun deny(req: PairRequest): Boolean {
        val ok = call("abbinamento") { api.pairDeny(req.pairId) } == true
        clearPair(req)
        return ok
    }

    suspend fun refreshDevices(): Boolean {
        val list = call("dispositivi") { api.devices() } ?: return false
        _devices.value = list
        return true
    }

    suspend fun revoke(deviceId: String): Boolean {
        val list = call("revoca") { api.revoke(deviceId) } ?: return false
        _devices.value = list
        return true
    }

    /** "Prova": null = messaggio partito (la notifica deve arrivare), altrimenti il motivo. */
    suspend fun test(): String? {
        var err: String? = null
        val sent = call("prova") {
            api.test().also { r -> if (r is RemoteApi.Result.Ok) err = r.value }
        }
        return when {
            sent == null -> _contact.value?.why ?: "servizio non raggiungibile"
            err != null -> when (err) {
                "no_phone" -> "il servizio non ha la registrazione di questo telefono"
                "push_failed" -> "invio FCM fallito sul servizio (credenziali?)"
                else -> err
            }
            else -> null
        }
    }

    private suspend fun <T> call(what: String, block: () -> RemoteApi.Result<T>): T? = withContext(Dispatchers.IO) {
        val r = block()
        note(r, what)
        r.valueOrNull()
    }

    private fun note(r: RemoteApi.Result<*>, what: String) {
        val now = System.currentTimeMillis()
        _contact.value = when (r) {
            is RemoteApi.Result.Ok -> Contact(now, true, "")
            RemoteApi.Result.Unauthorized -> Contact(now, false, "token rifiutato dal servizio")
            is RemoteApi.Result.Failed -> {
                Log.w(TAG, "$what: ${r.why}")
                Contact(now, false, r.why)
            }
        }
    }

    private fun endpoint(): RemoteApi.Endpoint? {
        val token = prefs.remoteToken
        return if (token.isBlank()) null else RemoteApi.Endpoint(prefs.remoteUrl, token)
    }

    // ── notifiche ───────────────────────────────────────────────────────────

    /**
     * Ripiego (TELECOMANDO.md, 11.6): notifica ad alta importanza; il tocco (o "Parla") avvia il
     * foreground service con il comando, e un service avviato dal tocco di una notifica ha il
     * microfono (che `casa` lascia subito). Vale anche oltre la scadenza: è un gesto di Marco. Sparisce dopo un minuto.
     */
    private fun showTapNotification(cmd: RemotePush.Cmd): Boolean {
        ensureChannels()
        if (!canNotify(CHANNEL_CMD)) {
            Log.w(TAG, "cmd ${cmd.id}: notifiche spente, niente \"tocca per parlare\"")
            return false
        }
        val pi = PendingIntent.getForegroundService(
            appCtx, NOTIF_TAP,
            RemoteIntents.service(appCtx, cmd, pendingMeta[cmd.id], tapped = true, fromWatch = watchSinks.containsKey(cmd.id)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val label = when (cmd.cmd) {
            RemoteCmd.LIVE -> "Live"
            RemoteCmd.CASA -> "Casa"
            else -> "Parla"
        }
        val action = NotificationCompat.Action.Builder(R.drawable.ic_glasses, label, pi)
            .setAuthenticationRequired(false)
            .build()
        return notify(
            NOTIF_TAP,
            NotificationCompat.Builder(appCtx, CHANNEL_CMD)
                .setSmallIcon(R.drawable.ic_glasses)
                // "premi": da bloccato vale solo il pulsante (setAuthenticationRequired false), il
                // tocco sul corpo di solito fa chiedere lo sblocco a One UI
                .setContentTitle("Jarvis: premi $label")
                .setContentText(
                    if (cmd.cmd == RemoteCmd.CASA) "Comando dagli occhiali. Android non ha lasciato aprire il menu senza un gesto sul telefono."
                    else "Comando dagli occhiali. Android non lascia accendere il microfono senza un gesto sul telefono."
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(pi)
                .addAction(action)
                .setAutoCancel(true)
                .setTimeoutAfter(TAP_TIMEOUT_MS)
                .build(),
        )
    }

    private fun onTest(t: RemotePush.Test, meta: PushMeta) {
        Log.i(TAG, "prova del telecomando: prio ${meta.prio}, ${meta.latMs} ms")
        ensureChannels()
        notify(
            NOTIF_TEST,
            NotificationCompat.Builder(appCtx, CHANNEL_CMD)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("Telecomando: prova riuscita")
                .setContentText(
                    "Messaggio FCM arrivato" + (meta.latMs?.let { " in $it ms" } ?: "") +
                        if (meta.prio == PushMeta.HIGH) "." else ", ma con priorità ${meta.prio}."
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setTimeoutAfter(TAP_TIMEOUT_MS)
                .build(),
        )
        ackFromPush(RemoteAck.ok(t.id, RemoteAck.RESULT_STOPPED, meta))
    }

    /**
     * Avviso breve e silenzioso (sparisce dopo [NOTICE_TIMEOUT_MS]) per i comandi che altrimenti
     * non mostrerebbero nulla: FCM declassa i messaggi ad alta priorità senza nulla di visibile.
     */
    private fun showNotice(text: String) {
        ensureChannels()
        notify(
            NOTIF_NOTICE,
            NotificationCompat.Builder(appCtx, CHANNEL_NOTICE)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("Jarvis: comando dagli occhiali")
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSilent(true)
                .setAutoCancel(true)
                .setTimeoutAfter(NOTICE_TIMEOUT_MS)
                .build(),
        )
    }

    /** Notifiche di Jarvis permesse e canale dei comandi non spento (per la sezione Telecomando). */
    fun commandNotificationsOk(context: Context): Boolean {
        init(context)
        ensureChannels()
        return canNotify(CHANNEL_CMD)
    }

    private fun canNotify(channel: String): Boolean {
        val nm = NotificationManagerCompat.from(appCtx)
        // Da Android 13 è false anche senza POST_NOTIFICATIONS
        if (!nm.areNotificationsEnabled()) return false
        val ch = nm.getNotificationChannel(channel) ?: return true
        return ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun onPairPush(p: RemotePush.Pair) {
        Log.i(TAG, "richiesta di abbinamento ${p.pairId}")
        ensureChannels()
        val pi = PendingIntent.getActivity(
            appCtx, NOTIF_PAIR,
            Intent(appCtx, PairApproveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Né codice né IP nel messaggio FCM: li scarica PairApproveActivity dal servizio
        val n = NotificationCompat.Builder(appCtx, CHANNEL_PAIR)
            .setSmallIcon(R.drawable.ic_glasses)
            .setContentTitle("Richiesta di abbinamento occhiali")
            .setContentText("Se sei tu, apri e scrivi il codice che vedi sulla lente.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .apply {
                val left = p.exp - System.currentTimeMillis()
                if (left > 0) setTimeoutAfter(left)
            }
            .build()
        notify(NOTIF_PAIR, n)
    }

    private fun clearPair(req: PairRequest) {
        if (_pairRequest.value?.pairId == req.pairId) _pairRequest.value = null
        NotificationManagerCompat.from(appCtx).cancel(NOTIF_PAIR)
    }

    private fun onAlert(kind: String, n: Int) {
        Log.w(TAG, "avviso del servizio: $kind $n")
        if (n <= 0) return
        ensureChannels()
        val text = synchronized(alertTotals) {
            // Notifica già chiusa da Marco: si riparte da zero
            if (!alertShown()) {
                alertTotals.clear()
                alertsSince = System.currentTimeMillis()
            }
            alertTotals[kind] = (alertTotals[kind] ?: 0) + n.coerceAtMost(1_000_000)
            alertTotals.entries.joinToString(", ") { (k, v) -> alertText(k, v) }
        }
        val since = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(alertsSince))
        notify(
            NOTIF_ALERT,
            NotificationCompat.Builder(appCtx, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("Telecomando occhiali: avvisi dalle $since")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun alertText(kind: String, n: Int): String = when (kind) {
        "bad_sig" -> "$n richieste con firma non valida"
        "pair_attempt" -> "$n tentativi di abbinamento"
        "ip_blocked" -> "$n indirizzi bloccati per troppi errori"
        else -> "$kind: $n"
    }

    private fun alertShown(): Boolean = runCatching {
        (appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .activeNotifications.any { it.id == NOTIF_ALERT }
    }.getOrDefault(false)

    // ── interno ─────────────────────────────────────────────────────────────

    /** Lo stato del telefono come lo vede il servizio. */
    private fun stateFlow() = combine(
        combine(GlassesLink.controller.state, GlassesLink.controller.liveHub, GlassesLink.micArmed) { _, live, armed ->
            live to armed
        },
        GlassesSdk.registration,
        GlassesSdk.devices,
        _enabled,
        prefsTick,
    ) { (live, armed), reg, devs, on, _ ->
        RemoteState(
            micArmed = armed,
            glasses = RemoteState.glassesOf(reg == Registration.REGISTERED, devs.values.map { it.link }),
            audioOnGlasses = prefs.hfpRoute,
            mode = RemoteState.modeOf(live, GlassesLink.isBusy()),
            remoteOn = on,
        )
    }

    private object LinkTarget : RemoteDispatcher.Target {
        override fun remoteOn() = prefs.remoteEnabled
        override fun micArmed() = GlassesLink.micArmed.value
        override fun glasses() = RemoteState.glassesOf(
            GlassesSdk.registration.value == Registration.REGISTERED,
            GlassesSdk.devices.value.values.map { it.link },
        )
        override fun busy() = GlassesLink.isBusy()
        override fun start(cmd: RemoteCmd, fromWebApp: Boolean): Boolean {
            val mode = when (cmd) {
                RemoteCmd.ASK -> GlassesLink.Mode.TURN
                RemoteCmd.LIVE -> GlassesLink.Mode.LIVE
                // Hanno la loro strada nel dispatcher: qui non devono mai accendere il microfono
                RemoteCmd.CASA, RemoteCmd.STOP -> return false
            }
            // Web App "Jarvis Live" (telecomando); il pulsante dell'orologio vale come un tocco
            return GlassesLink.start(mode, via = if (fromWebApp) LiveWake.VIA_WEBAPP else LiveWake.VIA_TAP)
        }
        override fun openHome(waitMs: Long): String? {
            // Finché si aspetta la lente la finestra calda non ferma il service
            _lensShowBusy.update { it + 1 }
            return try {
                GlassesLink.openHomeAndWait("telecomando", waitMs)
            } finally {
                _lensShowBusy.update { (it - 1).coerceAtLeast(0) }
            }
        }
        override fun stop() = GlassesLink.closeFromLens()
    }

    /** Il processo resta sveglio finché il turno parte (il service ha poi il suo microfono). */
    private fun wake() {
        runCatching { wakeLock.acquire(WAKE_MS) }
    }

    private fun appVersion(): String = runCatching {
        appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
    }.getOrNull() ?: "?"

    private fun ensureChannels() {
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PAIR, "Abbinamento telecomando", NotificationManager.IMPORTANCE_HIGH)
        )
        // "Tocca per parlare" va toccata dalla schermata di blocco (fase 0, T6b). Su un canale già
        // creato Android ignora il cambio: lì decide la visibilità della notifica (PUBLIC)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_CMD, "Comandi del telecomando", NotificationManager.IMPORTANCE_HIGH).apply {
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "Avvisi del telecomando", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_NOTICE, "Comandi ricevuti dagli occhiali", NotificationManager.IMPORTANCE_LOW)
        )
        // Canale della notifica "tocca per riattivare il microfono" della 0.6.0: non serve più
        runCatching { nm.deleteNotificationChannel("jarvis_remote") }
    }

    private fun notify(id: Int, n: android.app.Notification): Boolean =
        runCatching { NotificationManagerCompat.from(appCtx).notify(id, n) }
            .onFailure { Log.w(TAG, "notifica $id non mostrata: ${it.message}") }
            .isSuccess
}
