package com.jarvis.voice.mobile.glasses.remote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.ui.MainActivity
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Telecomando degli occhiali (build "glasses"), a livello di processo come [GlassesLink]: vive
 * dentro il foreground service ([start] da onServiceCreate, [stop] da onServiceDestroy).
 *
 *  - [RemoteLink] verso glasses-remote in Tailscale, con il token del telefono; ritenta subito
 *    quando cambia la rete predefinita;
 *  - lo stato (microfono armato, occhiali, modalità, interruttore) va al servizio a ogni cambio;
 *  - i `cmd` passano da [RemoteDispatcher] e finiscono in [GlassesLink.start] o
 *    [GlassesLink.closeFromLens], come dalla notifica;
 *  - abbinamento: la richiesta arriva come notifica ad alta importanza, si approva in
 *    [PairApproveActivity] con l'impronta;
 *  - avvisi del servizio (firme sbagliate, tentativi di abbinamento) come notifiche.
 */
object RemoteControl {
    private const val TAG = "RemoteControl"
    private const val WAKE_MS = 15_000L

    private const val CHANNEL_PAIR = "jarvis_remote_pair"
    private const val CHANNEL_INFO = "jarvis_remote"
    private const val NOTIF_PAIR = 7101
    private const val NOTIF_ALERT = 7102
    private const val NOTIF_REARM = 7103

    private lateinit var appCtx: Context
    private val main = Handler(Looper.getMainLooper())

    private var scope: CoroutineScope? = null
    // Letti dai thread di OkHttp e dal thread principale
    @Volatile private var link: RemoteLink? = null
    @Volatile private var dispatcher: RemoteDispatcher? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val _status = MutableStateFlow(RemoteLink.Status.OFF)
    /** Collegamento con glasses-remote (OFF anche con il service spento). */
    val status: StateFlow<RemoteLink.Status> = _status.asStateFlow()

    private val _enabled = MutableStateFlow(false)
    /** Interruttore "Telecomando attivo". */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _pairRequest = MutableStateFlow<PairRequest?>(null)
    /** Richiesta di abbinamento in attesa dell'approvazione. */
    val pairRequest: StateFlow<PairRequest?> = _pairRequest.asStateFlow()

    private val _devices = MutableStateFlow<List<PairedDevice>?>(null)
    /** Occhiali abbinati secondo il servizio (null = lista non ancora ricevuta). */
    val devices: StateFlow<List<PairedDevice>?> = _devices.asStateFlow()

    /** Ricalcolo dello stato quando cambia una preferenza che non è un flow (HFP). */
    private val prefsTick = MutableStateFlow(0)

    fun init(context: Context) {
        if (!::appCtx.isInitialized) {
            appCtx = context.applicationContext
            _enabled.value = GlassesLink.prefs.remoteEnabled
        }
    }

    // ── ciclo di vita, dal foreground service ───────────────────────────────

    fun start(service: LifecycleService) {
        init(service)
        stop()
        val s = CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                CoroutineExceptionHandler { _, e -> Log.w(TAG, "coroutine: ${e.message}") }
        )
        scope = s
        val d = RemoteDispatcher(
            target = LinkTarget,
            gate = RemoteCommandGate(System::currentTimeMillis),
            runOnMain = { block -> main.post(block) },
            wake = ::wake,
            ack = { msg -> if (link?.send(msg) != true) Log.w(TAG, "ack non inviato: collegamento caduto") },
        )
        dispatcher = d
        val l = RemoteLink(RemoteLink.defaultClient(), s, appVersion(), ::onMessage)
        link = l
        s.launch { l.status.collect { _status.value = it } }
        s.launch { stateFlow().distinctUntilChanged().collect { l.setState(it.toJson()) } }
        registerNetwork()
        l.configure(endpoint())
    }

    fun stop() {
        unregisterNetwork()
        link?.stop()
        link = null
        dispatcher = null
        scope?.cancel()
        scope = null
        _status.value = RemoteLink.Status.OFF
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    /** Token, URL o interruttore cambiati dalle impostazioni: ricollega con i valori nuovi. */
    fun reconfigure() {
        _enabled.value = GlassesLink.prefs.remoteEnabled
        prefsTick.value++
        link?.configure(endpoint())
    }

    fun setEnabled(on: Boolean) {
        GlassesLink.prefs.remoteEnabled = on
        _enabled.value = on
    }

    /** Una preferenza che entra nello stato è cambiata (HFP). */
    fun refreshState() {
        prefsTick.value++
    }

    private fun endpoint(): RemoteLink.Endpoint? {
        val p = GlassesLink.prefs
        val token = p.remoteToken
        return if (token.isBlank()) null else RemoteLink.Endpoint(p.remoteUrl, token)
    }

    // ── azioni dalle impostazioni ───────────────────────────────────────────

    /** Apre la finestra di abbinamento (5 minuti) sul servizio. false = non collegato. */
    fun openPairWindow(): Boolean = link?.send(RemoteMsg.pairWindow()) == true

    /** Da chiamare solo dopo BiometricPrompt riuscito. */
    fun approve(req: PairRequest, name: String): Boolean {
        val ok = link?.send(RemoteMsg.pairApprove(req.pairId, name)) == true
        if (ok) clearPair(req)
        link?.send(RemoteMsg.devicesGet())
        return ok
    }

    fun deny(req: PairRequest): Boolean {
        val ok = link?.send(RemoteMsg.pairDeny(req.pairId)) == true
        clearPair(req)
        return ok
    }

    fun refreshDevices(): Boolean = link?.send(RemoteMsg.devicesGet()) == true

    fun revoke(deviceId: String): Boolean {
        val ok = link?.send(RemoteMsg.revoke(deviceId)) == true
        link?.send(RemoteMsg.devicesGet())
        return ok
    }

    private fun clearPair(req: PairRequest) {
        if (_pairRequest.value?.pairId == req.pairId) _pairRequest.value = null
        NotificationManagerCompat.from(appCtx).cancel(NOTIF_PAIR)
    }

    // ── messaggi dal servizio ───────────────────────────────────────────────

    private fun onMessage(msg: JSONObject) {
        when (msg.optString("t")) {
            "cmd" -> dispatcher?.onCmd(msg)
            "pair_request" -> PairRequest.parse(msg)?.let(::onPairRequest) ?: Log.w(TAG, "pair_request non valido")
            "devices" -> _devices.value = PairedDevice.parseList(msg)
            "alert" -> onAlert(msg.optString("kind"), msg.optInt("n", 1))
            else -> Log.i(TAG, "messaggio ${msg.optString("t")} ignorato")
        }
    }

    private fun onPairRequest(req: PairRequest) {
        Log.i(TAG, "richiesta di abbinamento ${req.pairId}")
        _pairRequest.value = req
        ensureChannels()
        val pi = PendingIntent.getActivity(
            appCtx, NOTIF_PAIR,
            Intent(appCtx, PairApproveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(appCtx, CHANNEL_PAIR)
            .setSmallIcon(R.drawable.ic_glasses)
            .setContentTitle("Abbina occhiali, codice ${req.code}")
            .setContentText("Confronta il codice con quello sulla lente, poi approva con l'impronta.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            // Codice nascosto sulla schermata di blocco: si approva comunque solo da sbloccati
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .apply {
                val left = req.exp - System.currentTimeMillis()
                if (left > 0) setTimeoutAfter(left)
            }
            .build()
        notify(NOTIF_PAIR, n)
    }

    private fun onAlert(kind: String, n: Int) {
        val text = when (kind) {
            "bad_sig" -> "$n richieste con firma non valida"
            "pair_attempt" -> "$n tentativi di abbinamento"
            "ip_blocked" -> "$n indirizzi bloccati per troppi errori"
            else -> "avviso: $kind ($n)"
        }
        Log.w(TAG, "avviso del servizio: $kind $n")
        ensureChannels()
        notify(
            NOTIF_ALERT,
            NotificationCompat.Builder(appCtx, CHANNEL_INFO)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("Telecomando occhiali")
                .setContentText(text)
                .setAutoCancel(true)
                .build(),
        )
    }

    // ── microfono del foreground service ────────────────────────────────────

    /**
     * Esito di startForeground. Disarmato (riavvio da background, Android 14+): notifica "tocca
     * per riattivare il microfono"; il tocco apre l'app, che riarma il service. Armato: via.
     */
    fun onMicArmed(context: Context, armed: Boolean) {
        init(context)
        if (armed) {
            NotificationManagerCompat.from(appCtx).cancel(NOTIF_REARM)
            return
        }
        ensureChannels()
        val pi = PendingIntent.getActivity(
            appCtx, NOTIF_REARM,
            Intent(appCtx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        notify(
            NOTIF_REARM,
            NotificationCompat.Builder(appCtx, CHANNEL_INFO)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("Jarvis: tocca per riattivare il microfono")
                .setContentText("Android ha riavviato Jarvis senza microfono: occhiali e telecomando non possono ascoltare.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
        )
    }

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
            audioOnGlasses = GlassesLink.prefs.hfpRoute,
            mode = RemoteState.modeOf(live, GlassesLink.isBusy()),
            remoteOn = on,
        )
    }

    private object LinkTarget : RemoteDispatcher.Target {
        override fun remoteOn() = GlassesLink.prefs.remoteEnabled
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

    private fun wake() {
        val wl = wakeLock ?: (appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:remote-cmd")
            .also { it.setReferenceCounted(false); wakeLock = it }
        wl.acquire(WAKE_MS)
    }

    private fun registerNetwork() {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                link?.kick()
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onSuccess { netCallback = cb }
            .onFailure { Log.w(TAG, "callback di rete non registrata: ${it.message}") }
    }

    private fun unregisterNetwork() {
        val cb = netCallback ?: return
        netCallback = null
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        runCatching { cm.unregisterNetworkCallback(cb) }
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
            NotificationChannel(CHANNEL_INFO, "Telecomando occhiali", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun notify(id: Int, n: android.app.Notification) {
        runCatching { NotificationManagerCompat.from(appCtx).notify(id, n) }
            .onFailure { Log.w(TAG, "notifica $id non mostrata: ${it.message}") }
    }
}
