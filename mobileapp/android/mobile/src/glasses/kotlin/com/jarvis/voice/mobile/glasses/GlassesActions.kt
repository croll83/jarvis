package com.jarvis.voice.mobile.glasses

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.service.JarvisForegroundService

/**
 * Ingressi degli occhiali dalle notifiche (build "glasses"): azioni "Occhiali: parla", "Occhiali:
 * live" e "Occhiali: casa" nella notifica del foreground service, e la notifica "premi Parla" quando
 * un ingresso trova il servizio senza microfono.
 *
 * Fase 0, T6b (DAT-FASE0.md): dalla schermata di blocco il microfono parte solo da un'azione che
 * avvia il foreground service ([PendingIntent.getForegroundService], unica provata da bloccato:
 * servizio `microphone|connectedDevice` accettato con `deviceLocked=true`) e solo se le notifiche
 * mostrano il contenuto sulla schermata di blocco (passo dell'onboarding). Quindi:
 *  - le azioni avviano [JarvisForegroundService] con [ACTION_START]: il tocco di una notifica dà
 *    il tipo microphone anche a un servizio disarmato (JarvisForegroundService.rearm), poi
 *    [DatGlassesBridge.onServiceStart] avvia turno o live;
 *  - [NotificationCompat.Action.Builder.setAuthenticationRequired] false (Android 12+): l'azione
 *    parte senza sbloccare;
 *  - canale [CHANNEL_SERVICE] a importanza DEFAULT senza suono né vibrazione e notifica
 *    VISIBILITY_PUBLIC: il canale `jarvis_voice` della standard è a IMPORTANCE_LOW e senza
 *    visibilità (PRIVATE), e l'importanza di un canale esistente non si può alzare.
 */
object GlassesActions {
    private const val TAG = "GlassesActions"

    /** Azione dell'intent del foreground service: avvia turno, live o menu Casa degli occhiali. */
    const val ACTION_START = "com.jarvis.voice.glasses.START"
    private const val EXTRA_MODE = "glasses_mode"

    /** Canale della notifica del foreground service nella build "glasses". */
    const val CHANNEL_SERVICE = "jarvis_glasses_voice"
    /** Notifica "tocca per avviare": importanza alta, per vederla subito. */
    private const val CHANNEL_TAP = "jarvis_glasses_tap"
    /** Canale della standard, non più usato nella build "glasses". */
    private const val CHANNEL_SERVICE_OLD = "jarvis_voice"

    private const val NOTIF_TAP = 7201
    private const val TAP_TIMEOUT_MS = 60_000L

    /** Modo chiesto da un intent di [ACTION_START]; null = un altro intent. */
    fun modeOf(intent: Intent?): GlassesLink.Mode? {
        if (intent?.action != ACTION_START) return null
        return runCatching { GlassesLink.Mode.valueOf(intent.getStringExtra(EXTRA_MODE) ?: "") }.getOrNull()
    }

    /** Azioni nella notifica del foreground service. */
    fun actions(context: Context): List<NotificationCompat.Action> = listOfNotNull(
        action(context, GlassesLink.Mode.TURN, "Occhiali: parla"),
        action(context, GlassesLink.Mode.LIVE, "Occhiali: live"),
        // Menu Casa sulla lente: niente microfono, va anche a telefono bloccato
        action(context, GlassesLink.Mode.HOME, "Occhiali: casa").takeIf { GlassesPrefs(context).home },
    )

    private fun action(context: Context, mode: GlassesLink.Mode, label: String): NotificationCompat.Action =
        NotificationCompat.Action.Builder(R.drawable.ic_glasses, label, pending(context, mode))
            .setAuthenticationRequired(false)
            .build()

    private fun pending(context: Context, mode: GlassesLink.Mode): PendingIntent =
        PendingIntent.getForegroundService(
            context,
            when (mode) { GlassesLink.Mode.TURN -> 1; GlassesLink.Mode.LIVE -> 2; GlassesLink.Mode.HOME -> 3 },
            Intent(context, JarvisForegroundService::class.java).setAction(ACTION_START).putExtra(EXTRA_MODE, mode.name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Canale della notifica del servizio (creato qui, idempotente). */
    fun serviceChannel(context: Context): String {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Jarvis e occhiali", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notifica di Jarvis attivo, con \"Occhiali: parla\", \"Occhiali: live\" e \"Occhiali: casa\" anche dalla schermata di blocco"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        // Con un servizio ancora sul canale vecchio Android rifiuta: si riprova al prossimo avvio
        runCatching { nm.deleteNotificationChannel(CHANNEL_SERVICE_OLD) }
        return CHANNEL_SERVICE
    }

    /** Notifica del servizio: visibile e con le azioni anche sulla schermata di blocco, senza suono. */
    fun decorate(builder: NotificationCompat.Builder) {
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
    }

    /**
     * Un ingresso ha trovato il servizio senza microfono (o nessun servizio): notifica con il
     * pulsante "Parla" o "Live", che avvia il servizio col microfono e poi turno o live. false =
     * notifiche spente. [again] = il servizio è stato appena fermato perché Android non l'ha
     * riarmato: si chiede di premere di nuovo.
     *
     * Il testo dice "premi Parla" e non "tocca": da bloccato vale solo il pulsante
     * ([NotificationCompat.Action.Builder.setAuthenticationRequired] false); il tocco sul corpo
     * (content intent) di solito fa chiedere a One UI lo sblocco prima (da provare sul Fold7).
     */
    fun notifyTapToStart(context: Context, mode: GlassesLink.Mode, again: Boolean = false): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_TAP, "Avvio dagli occhiali", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "\"Premi Parla\" quando Android non lascia accendere il microfono senza un gesto sul telefono"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        val compat = NotificationManagerCompat.from(context)
        if (!compat.areNotificationsEnabled() ||
            compat.getNotificationChannel(CHANNEL_TAP)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            Log.w(TAG, "notifiche spente: niente \"tocca per avviare\" ($mode)")
            return false
        }
        val live = mode == GlassesLink.Mode.LIVE
        val pi = pending(context, mode)
        val n = NotificationCompat.Builder(context, CHANNEL_TAP)
            .setSmallIcon(R.drawable.ic_glasses)
            .setContentTitle(
                when {
                    again -> if (live) "Jarvis: premi di nuovo Live" else "Jarvis: premi di nuovo Parla"
                    live -> "Jarvis: premi Live"
                    else -> "Jarvis: premi Parla"
                }
            )
            .setContentText(
                if (again) "Android non ha riacceso il microfono: un'altra pressione lo riavvia da capo."
                else "Android non lascia accendere il microfono degli occhiali senza un gesto sul telefono."
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(pi)
            .addAction(
                NotificationCompat.Action.Builder(R.drawable.ic_glasses, if (live) "Live" else "Parla", pi)
                    .setAuthenticationRequired(false)
                    .build()
            )
            .setAutoCancel(true)
            .setTimeoutAfter(TAP_TIMEOUT_MS)
            .build()
        return runCatching { compat.notify(NOTIF_TAP, n) }
            .onFailure { Log.w(TAG, "notifica \"tocca per avviare\" non mostrata: ${it.message}") }
            .isSuccess
    }

    /** Toglie la notifica "tocca per avviare" (l'ingresso è partito). */
    fun cancelTap(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIF_TAP)
    }
}
