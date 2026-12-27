package com.jarvis.voice.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.GlassesBridgeProvider
import com.jarvis.voice.mobile.live.LocalLiveAudio
import com.jarvis.voice.shared.audio.MicRecorder
import com.jarvis.voice.shared.protocol.EndReason

/**
 * Tiene "calda" la connessione WS nella finestra TTL e possiede il mic locale.
 * Parte on-demand (primo tap) e si autospegne quando il controller torna IDLE a TTL scaduto.
 *
 * NB: FGS di tipo "microphone" richiede RECORD_AUDIO concesso a runtime (Android 14+), e da
 * Android 14 si ottiene solo con l'app visibile o dal tocco di una notifica: i tipi da provare li
 * dà il bridge degli occhiali ([com.jarvis.voice.mobile.glasses.GlassesBridge.fgsTypeAttempts]).
 * Nella build "glasses" un avvio senza microfono resta "disarmato" e si riarma alla prima
 * apertura dell'app ([rearm]); lì il service lo avvia anche il telecomando degli occhiali (FCM,
 * WakeActivity), e onStartCommand lo decide il bridge ([GlassesBridge.onServiceStart]).
 */
class JarvisForegroundService : LifecycleService() {

    private val mic = MicRecorder()
    private var liveAudio: LocalLiveAudio? = null
    /** Il service ha il tipo microphone (vedi [startAsForeground]). */
    private var micArmed = false
    /** Tipo del foreground service accettato da Android (0 prima di Android 10). */
    private var fgsType = 0
    /** startForeground riuscito in onCreate (false = service in chiusura). */
    private var started = false
    /** Il prossimo onStartCommand è quello che ha creato il service (non un riarmo di uno vivo). */
    private var firstStart = true

    override fun onCreate() {
        super.onCreate()
        JarvisRuntime.init(this)
        val c = JarvisRuntime.controller

        // Wiring mic locale ↔ controller (solo modalità standalone telefono)
        c.onLocalMicStart = {
            if (hasRecordPermission()) {
                mic.start { frame -> c.feedMicFrame(frame) }
            }
        }
        c.onLocalMicStop = { mic.stop() }

        // Sessione live hub sul telefono: mic comms + AEC + player 24 kHz, solo in sessione.
        liveAudio = LocalLiveAudio(this) { frame -> c.feedMicFrame(frame) }
        c.liveAudio = liveAudio

        // Fase 3: il tap che apre direttamente Gemini Live vibra (cue: "parla pure").
        c.onLiveRequest = { vibrateTap() }

        started = startAsForeground()
        if (!started) {
            // Solo build "glasses": nessun tipo accettato (avvio da background senza permessi).
            // Meglio fermo che un ciclo di crash; riparte all'apertura dell'app o dal telecomando.
            GlassesBridgeProvider.bridge.onMicArmed(this, false)
            stopSelf()
            return
        }
        running = this
        // Occhiali Meta (build "glasses"): il loro controller usa il mic di questo service
        GlassesBridgeProvider.bridge.onServiceCreate(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!started) return START_NOT_STICKY
        // Avvio dall'app visibile (o dal telecomando con un'activity visibile o il tocco di una
        // notifica) con il service disarmato: si riprende il microfono. Mai dal riavvio
        // automatico (intent nullo).
        val fresh = firstStart
        firstStart = false
        // Contenuto per la lente (fase 4, da FCM a telefono bloccato): niente microfono da riprendere
        val lensShow = intent?.action == ACTION_LENS_SHOW
        // Comando che non usa il microfono ("Casa" del telecomando): nemmeno qui un riarmo, e se il
        // service è nato adesso per lui e Android gli ha dato il microfono lo si lascia
        val noMic = intent != null && GlassesBridgeProvider.bridge.startsWithoutMic(intent)
        if (noMic && fresh && micArmed) dropMic()
        // Riarmo anche con il microfono già preso se manca la posizione appena diventata possibile
        // (glasses: permesso concesso dopo l'avvio), ma solo dal riarmo chiesto con l'app visibile
        // (ACTION_REARM): da telecomando o FCM a telefono bloccato fallirebbe e basta, e il
        // percorso del microfono (T6b) resta quello di prima. Un rifiuto lì non ferma niente.
        // Riarmo anche per togliere il tipo location rimasto dopo la navigazione (0.7.3: prima la
        // richiesta del bridge a fine navigazione non faceva niente con il microfono già preso)
        val rearmWanted = !micArmed || (intent?.action == ACTION_REARM && (lacksLocation() || extraLocation()))
        if (intent != null && !lensShow && !noMic && rearmWanted && !rearm() && !micArmed && !fresh &&
            GlassesBridgeProvider.bridge.onRearmFailed(this, intent)
        ) {
            // Service vivo e disarmato, riarmo rifiutato (azione della notifica da bloccato): si
            // ferma, e la prossima azione lo ricrea col microfono come un avvio da zero (T6b)
            Log.w(TAG, "riarmo rifiutato su un service vivo: lo fermo, la prossima azione lo ricrea")
            stopSelf()
            return START_NOT_STICKY
        }
        val result = GlassesBridgeProvider.bridge.onServiceStart(this, intent)
        if (lensShow) GlassesBridgeProvider.bridge.onLensShow(this, intent!!)
        return result
    }

    override fun onDestroy() {
        if (running === this) running = null
        GlassesBridgeProvider.bridge.onServiceDestroy()
        mic.stop()
        // Senza service la sessione hub del telefono resterebbe sorda e muta fino al timeout
        // dell'hub: si chiude adesso e l'orchestrator lo sa (no-op fuori sessione).
        if (JarvisRuntime.controller.liveAudio === liveAudio) {
            JarvisRuntime.controller.abortLiveSession(EndReason.ERROR)
            JarvisRuntime.controller.liveAudio = null
        }
        liveAudio?.stop()
        JarvisRuntime.controller.onLocalMicStart = null
        JarvisRuntime.controller.onLocalMicStop = null
        JarvisRuntime.controller.onLiveRequest = null
        super.onDestroy()
    }

    /** Vibrazione corta al tap con live (il buffer del comando non la conta: primi 200 ms esclusi dal VAD). */
    private fun vibrateTap() {
        runCatching {
            val v: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!v.hasVibrator()) return
            v.vibrate(VibrationEffect.createOneShot(TAP_VIBRATION_MS, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun buildNotification(): Notification {
        val bridge = GlassesBridgeProvider.bridge
        // Build "glasses": canale suo, visibile sulla schermata di blocco (azioni da bloccato)
        val channel = bridge.serviceNotificationChannel(this) ?: CHANNEL_ID.also {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "JARVIS", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        return NotificationCompat.Builder(this, channel)
            .setContentTitle("JARVIS attivo")
            .setContentText("Connessione vocale pronta")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .apply { bridge.notificationActions(this@JarvisForegroundService).forEach { addAction(it) } }
            .apply { bridge.decorateServiceNotification(this) }
            .build()
    }

    /**
     * startForeground con il primo tipo accettato tra quelli del bridge. Build standard: un solo
     * tentativo (microphone) e l'eccezione resta, come prima. false = nessun tipo accettato
     * (solo con più tentativi, cioè nella build "glasses").
     */
    private fun startAsForeground(): Boolean {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n)
            micArmed = true
            GlassesBridgeProvider.bridge.onMicArmed(this, true)
            return true
        }
        val attempts = GlassesBridgeProvider.bridge.fgsTypeAttempts(this)
        var error: RuntimeException? = null
        for (type in attempts) {
            try {
                startForeground(NOTIF_ID, n, type)
                fgsType = type
                GlassesBridgeProvider.bridge.onForegroundType(this, type)
                micArmed = type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
                GlassesBridgeProvider.bridge.onMicArmed(this, micArmed)
                if (!micArmed) Log.w(TAG, "foreground service senza microfono (tipo $type)")
                return true
            } catch (e: SecurityException) {
                error = e
                Log.w(TAG, "startForeground tipo $type rifiutato: ${e.message}")
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException (Android 12+)
                error = e
                Log.w(TAG, "startForeground tipo $type non permesso: ${e.message}")
            }
        }
        if (attempts.size <= 1) throw error ?: IllegalStateException("nessun tipo di foreground service")
        Log.e(TAG, "nessun tipo di foreground service accettato: service fermato")
        return false
    }

    /**
     * Riprende il tipo microphone (app visibile o tocco di una notifica: Android lo concede). Solo
     * i tentativi che lo contengono; un rifiuto lascia il service com'è. true = riarmato.
     */
    private fun rearm(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val n = buildNotification()
        for (type in GlassesBridgeProvider.bridge.fgsTypeAttempts(this)) {
            if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0) continue
            try {
                startForeground(NOTIF_ID, n, type)
                fgsType = type
                GlassesBridgeProvider.bridge.onForegroundType(this, type)
                micArmed = true
                Log.i(TAG, "microfono riarmato (tipo $type)")
                GlassesBridgeProvider.bridge.onMicArmed(this, true)
                return true
            } catch (e: SecurityException) {
                Log.w(TAG, "riarmo con tipo $type rifiutato: ${e.message}")
            } catch (e: IllegalStateException) {
                Log.w(TAG, "riarmo con tipo $type non permesso: ${e.message}")
            }
        }
        return false
    }

    /** Lascia il microfono e tiene solo connectedDevice; se Android rifiuta il service resta com'è. */
    private fun dropMic() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        try {
            startForeground(NOTIF_ID, buildNotification(), type)
        } catch (e: RuntimeException) {
            Log.w(TAG, "microfono non lasciato: ${e.message}")
            return
        }
        fgsType = type
        micArmed = false
        GlassesBridgeProvider.bridge.onForegroundType(this, type)
        GlassesBridgeProvider.bridge.onMicArmed(this, false)
        Log.i(TAG, "microfono lasciato: il comando usa solo la lente")
    }

    /**
     * Il service non ha un accesso alla posizione che ora potrebbe avere (solo glasses, con il
     * permesso e l'opzione accesa): un riarmo con l'app visibile lo aggiunge. Decide il bridge,
     * che sa anche se il tipo location preso da background vale davvero (Android 11-13 no).
     */
    private fun lacksLocation(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return GlassesBridgeProvider.bridge.locationUpgradeWanted(this)
    }

    /** Il service ha il tipo location senza più bisogno (glasses, navigazione finita): un riarmo lo toglie. */
    private fun extraLocation(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return GlassesBridgeProvider.bridge.locationDowngradeWanted(this)
    }

    companion object {
        private const val TAG = "JarvisFGS"
        private const val CHANNEL_ID = "jarvis_voice"
        private const val ACTION_REARM = "com.jarvis.voice.action.REARM"
        /**
         * Build "glasses", fase 4: contenuto di Hermes per la lente arrivato con FCM. Il service si
         * avvia senza microfono (tipo connectedDevice) e si ferma quando la card si chiude, se era
         * acceso solo per lei.
         */
        const val ACTION_LENS_SHOW = "com.jarvis.voice.action.LENS_SHOW"
        private const val NOTIF_ID = 42
        private const val TAP_VIBRATION_MS = 40L

        fun start(context: Context) {
            val i = Intent(context, JarvisForegroundService::class.java)
            ContextCompat.startForegroundService(context, i)
        }

        /**
         * Con l'app visibile: riprende il microfono di un service disarmato (no-op se è armato).
         * startService e non startForegroundService: il service è già in primo piano, e se non
         * esiste ancora lo crea onCreate con startForeground.
         */
        fun rearm(context: Context) {
            runCatching {
                context.startService(Intent(context, JarvisForegroundService::class.java).setAction(ACTION_REARM))
            }.onFailure { Log.w(TAG, "riarmo non avviato: ${it.message}") }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, JarvisForegroundService::class.java))
        }

        /** Service in primo piano adesso (null = spento o in chiusura). */
        @Volatile private var running: JarvisForegroundService? = null

        /**
         * Rifà la notifica del service (stesso id: Android aggiorna quella in primo piano) con
         * azioni e testi del bridge di adesso. Build "glasses": inizio e fine della navigazione.
         * No-op con il service spento.
         */
        fun refreshNotification() {
            Handler(Looper.getMainLooper()).post {
                val s = running ?: return@post
                if (!s.started) return@post
                runCatching {
                    (s.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                        .notify(NOTIF_ID, s.buildNotification())
                }.onFailure { Log.w(TAG, "notifica del service non aggiornata: ${it.message}") }
            }
        }
    }
}
