package com.jarvis.voice.mobile.glasses.remote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.LifecycleService
import com.google.firebase.messaging.FirebaseMessaging
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.GlassesPrefs
import com.jarvis.voice.mobile.service.JarvisForegroundService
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
 *  - il foreground service avviato dal telecomando resta acceso per la "finestra calda" dopo
 *    l'ultimo turno, poi si ferma da solo; avviato dall'app si comporta come sempre;
 *  - mentre il service è acceso lo stato (microfono, occhiali, modalità) va al servizio, al più
 *    uno al secondo;
 *  - abbinamento: la richiesta arriva come notifica (FCM `pair`), i dettagli li scarica
 *    [PairApproveActivity] dal servizio; avvisi del servizio in una notifica di riepilogo.
 */
object RemoteControl {
    private const val TAG = "RemoteControl"
    private const val WAKE_MS = 15_000L
    /** Il FID si rimanda almeno ogni tanto, anche se non cambia (manage-tokens di Firebase). */
    const val FID_REFRESH_MS = 7L * 24 * 3600 * 1000
    /** Service avviato dal telecomando senza nessun turno partito: si ferma presto. */
    private const val NO_TURN_GRACE_MS = 15_000L
    /** Passo del controllo della finestra calda: i timer non contano il sonno della CPU. */
    private const val WARM_TICK_MS = 30_000L
    private const val STATE_MIN_INTERVAL_MS = 1_000L
    /** Notifica "tocca per parlare": dopo un minuto sparisce. */
    private const val TAP_TIMEOUT_MS = 60_000L

    private const val CHANNEL_PAIR = "jarvis_remote_pair"
    /** Avvisi del servizio: importanza bassa, nessun suono (chi conosce l'hostname non fa squillare il telefono). */
    private const val CHANNEL_ALERT = "jarvis_remote_alerts"
    /** Comandi da toccare (ripiego) e prova: importanza alta. */
    private const val CHANNEL_CMD = "jarvis_remote_cmd"
    private const val NOTIF_PAIR = 7101
    private const val NOTIF_ALERT = 7102
    private const val NOTIF_TAP = 7104
    private const val NOTIF_TEST = 7105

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

    // ── foreground service ──────────────────────────────────────────────────
    private var serviceScope: CoroutineScope? = null
    /** Avvii del service visti da onServiceCreate: il primo decide chi lo possiede. */
    private var starts = 0
    /** Service nato da un comando del telecomando (e non riaperto dall'app): si ferma da solo. */
    @Volatile private var remoteOwned = false
    @Volatile private var ranTurn = false

    /** Il foreground service acceso è del telecomando: si fermerà dopo la finestra calda. */
    val serviceOwnedByRemote: Boolean get() = remoteOwned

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
            _enabled.value = prefs.remoteEnabled
            _fidSentAt.value = prefs.remoteFidSentAt
        }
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
     * Messaggio FCM, sul thread di Firebase. Bloccante fino a qualche secondo: [RemoteWake] aspetta
     * il service e gli ack dei rifiuti partono da qui, perché finito onMessageReceived il processo
     * può essere congelato.
     */
    fun onPush(context: Context, data: Map<String, String>, meta: PushMeta) {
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
                sendAck(RemoteAck.fail(v.id, v.reason, meta))
            }
            is RemotePushGate.Verdict.Accept -> when (val m = v.msg) {
                is RemotePush.Cmd -> onCmd(m, meta)
                is RemotePush.Pair -> onPairPush(m)
                is RemotePush.Alert -> onAlert(m.kind, m.n)
                is RemotePush.Test -> onTest(m, meta)
            }
        }
    }

    private fun onCmd(cmd: RemotePush.Cmd, meta: PushMeta) {
        wake()
        Log.i(TAG, "cmd ${cmd.id} ${cmd.cmd.wire}: prio ${meta.prio}, ${meta.latMs} ms da FCM")
        if (cmd.cmd == RemoteCmd.STOP) {
            if (GlassesLink.attached.value) {
                dispatcher.dispatch(cmd, meta)
            } else {
                // Niente service, niente turno: già fermo
                sendAck(RemoteAck.ok(cmd.id, RemoteAck.RESULT_STOPPED, meta))
            }
            return
        }
        if (!prefs.remoteEnabled) {
            sendAck(RemoteAck.fail(cmd.id, RemoteReason.DISABLED, meta))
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
        override fun serviceReady() = GlassesLink.attached.value && GlassesLink.micArmed.value
        override fun canDrawOverlays() = Settings.canDrawOverlays(appCtx)
        override fun dispatchWarm(cmd: RemotePush.Cmd) = dispatcher.dispatch(cmd, pendingMeta[cmd.id])
        override fun startWakeActivity(cmd: RemotePush.Cmd): Boolean = try {
            appCtx.startActivity(WakeActivity.intent(appCtx, cmd, pendingMeta[cmd.id]))
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "WakeActivity non avviata: ${e.message}")
            false
        }

        override fun fallback(cmd: RemotePush.Cmd) {
            showTapNotification(cmd)
            sendAck(RemoteAck.fail(cmd.id, RemoteReason.TAP_NEEDED, pendingMeta[cmd.id]))
        }
    }

    /** POST /phone/ack: true = il comando vale ancora, false = chiuderlo, null = non consegnato. */
    private fun sendAck(a: RemoteAck): Boolean? {
        val r = api.ack(a)
        note(r, "ack")
        return r.valueOrNull()
    }

    // ── foreground service ──────────────────────────────────────────────────

    fun onServiceCreate(s: LifecycleService) {
        init(s)
        starts = 0
        remoteOwned = false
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
        remoteOwned = false
        if (!::appCtx.isInitialized) return
        if (prefs.remoteToken.isNotBlank()) {
            val on = prefs.remoteEnabled
            io.launch { note(api.state(RemoteState.closed(on)), "stato") }
        }
    }

    /**
     * onStartCommand del foreground service (thread principale). Comandi del telecomando: da
     * [WakeActivity] (attesi dal thread di FCM) o dalla notifica di ripiego (`tapped`). Il primo
     * avvio decide chi possiede il service: il telecomando (si ferma dopo la finestra calda) o
     * l'app (resta come sempre). Mai START_STICKY: un riavvio automatico da background non
     * avrebbe il microfono, e il telecomando non ha più bisogno di un service sempre acceso.
     */
    fun onServiceStart(s: LifecycleService, intent: Intent?): Int {
        init(s)
        val first = starts++ == 0
        if (intent?.action != RemoteIntents.ACTION_REMOTE_CMD) {
            if (intent != null && remoteOwned) Log.i(TAG, "service riaperto dall'app: niente più finestra calda")
            if (intent != null) remoteOwned = false
            return Service.START_NOT_STICKY
        }
        if (first) remoteOwned = true
        val p = RemoteIntents.parse(intent) ?: return Service.START_NOT_STICKY
        if (p.tapped) {
            NotificationManagerCompat.from(appCtx).cancel(NOTIF_TAP)
            dispatcher.dispatch(p.cmd, p.meta, tapped = true, checkGlasses = false)
            return Service.START_NOT_STICKY
        }
        when (wake.claim(p.cmd.id)) {
            RemoteWake.Claims.Claim.ABANDONED ->
                Log.w(TAG, "cmd ${p.cmd.id}: arrivato dopo il ripiego sulla notifica, non eseguito")
            // UNKNOWN: processo ricreato nel frattempo; il dispatcher ricontrolla la scadenza
            else -> dispatcher.dispatch(p.cmd, p.meta, checkGlasses = false)
        }
        return Service.START_NOT_STICKY
    }

    /** Stato al servizio mentre il foreground service è acceso, al più uno al secondo. */
    private suspend fun postStates() {
        var lastSent = 0L
        stateFlow().distinctUntilChanged().collectLatest { st ->
            if (prefs.remoteToken.isBlank()) return@collectLatest
            val wait = lastSent + STATE_MIN_INTERVAL_MS - SystemClock.elapsedRealtime()
            if (wait > 0) delay(wait)
            lastSent = SystemClock.elapsedRealtime()
            withContext(Dispatchers.IO) { note(api.state(st), "stato") }
        }
    }

    /**
     * Finestra calda: service nato dal telecomando, fermo dopo [GlassesPrefs.remoteWarmMin]
     * minuti a riposo ([NO_TURN_GRACE_MS] se nessun turno è partito). La scadenza è sul tempo
     * reale ([SystemClock.elapsedRealtime]): i delay non contano il sonno della CPU, quindi si
     * controlla a passi di [WARM_TICK_MS].
     */
    private suspend fun warmWindow() {
        val c = GlassesLink.controller
        combine(c.state, c.liveHub) { _, _ -> GlassesLink.isBusy() }.distinctUntilChanged().collectLatest { busy ->
            if (busy) {
                ranTurn = true
                return@collectLatest
            }
            val wait = if (ranTurn) prefs.remoteWarmMin * 60_000L else NO_TURN_GRACE_MS
            val deadline = SystemClock.elapsedRealtime() + wait
            while (true) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                delay(left.coerceAtMost(WARM_TICK_MS))
            }
            if (remoteOwned && !GlassesLink.isBusy()) {
                Log.i(TAG, "finestra calda finita: foreground service fermato")
                main.post { if (remoteOwned) JarvisForegroundService.stop(appCtx) }
            }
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
     * microfono. Vale anche oltre la scadenza: è un gesto di Marco. Sparisce dopo un minuto.
     */
    private fun showTapNotification(cmd: RemotePush.Cmd) {
        ensureChannels()
        val pi = PendingIntent.getForegroundService(
            appCtx, NOTIF_TAP,
            RemoteIntents.service(appCtx, cmd, pendingMeta[cmd.id], tapped = true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val live = cmd.cmd == RemoteCmd.LIVE
        val action = NotificationCompat.Action.Builder(R.drawable.ic_glasses, if (live) "Live" else "Parla", pi)
            .setAuthenticationRequired(false)
            .build()
        notify(
            NOTIF_TAP,
            NotificationCompat.Builder(appCtx, CHANNEL_CMD)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle(if (live) "Jarvis: tocca per la live" else "Jarvis: tocca per parlare")
                .setContentText("Comando dagli occhiali. Android non lascia accendere il microfono senza un tocco.")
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
        sendAck(RemoteAck.ok(t.id, RemoteAck.RESULT_STOPPED, meta))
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
        override fun start(cmd: RemoteCmd): Boolean =
            GlassesLink.start(if (cmd == RemoteCmd.LIVE) GlassesLink.Mode.LIVE else GlassesLink.Mode.TURN)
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
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_CMD, "Comandi del telecomando", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "Avvisi del telecomando", NotificationManager.IMPORTANCE_LOW)
        )
        // Canale della notifica "tocca per riattivare il microfono" della 0.6.0: non serve più
        runCatching { nm.deleteNotificationChannel("jarvis_remote") }
    }

    private fun notify(id: Int, n: android.app.Notification) {
        runCatching { NotificationManagerCompat.from(appCtx).notify(id, n) }
            .onFailure { Log.w(TAG, "notifica $id non mostrata: ${it.message}") }
    }
}
