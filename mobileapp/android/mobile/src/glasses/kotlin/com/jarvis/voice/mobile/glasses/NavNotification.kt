package com.jarvis.voice.mobile.glasses

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavLog
import com.jarvis.voice.mobile.glasses.nav.NavStartActivity

/**
 * Navigazione nella notifica del foreground service (DESIGN-navigazione.md 1.8 e 2): a
 * navigazione attiva le azioni diventano "Ferma", "Solo voce" (o "Riprendi lente" se la mappa è
 * tolta, nascosta o contesa) e "Occhiali: parla"; il testo dice lo stato senza la destinazione,
 * perché la notifica si vede sulla schermata di blocco. Finita la navigazione tornano le azioni
 * di sempre ([GlassesActions.actions]). La notifica si rifà da [GlassesLink] a ogni cambio.
 *
 * Le azioni sono broadcast verso [NavNotificationReceiver] (non esportato), senza sblocco.
 */
object NavNotification {
    private const val TAG = "JarvisNavNotif"

    const val ACTION_STOP = "com.jarvis.voice.glasses.NAV_STOP"
    const val ACTION_RESUME_LENS = "com.jarvis.voice.glasses.NAV_RESUME_LENS"
    const val ACTION_VOICE_ONLY = "com.jarvis.voice.glasses.NAV_VOICE_ONLY"

    /** Azioni della notifica a navigazione attiva; null = navigazione non attiva. */
    fun actions(context: Context): List<NotificationCompat.Action>? {
        if (GlassesLink.navNotificationText() == null) return null
        val lensAway = GlassesLink.navVoiceOnly.value || GlassesLink.navLensNote.value != null
        val actions = mutableListOf(action(context, ACTION_STOP, "Ferma", 11))
        actions += if (lensAway) action(context, ACTION_RESUME_LENS, "Riprendi lente", 12)
        else action(context, ACTION_VOICE_ONLY, "Solo voce", 13)
        actions += GlassesActions.actions(context).first()
        return actions
    }

    /** Titolo e testo della notifica a navigazione attiva (dopo [GlassesActions.decorate]). */
    fun decorate(builder: NotificationCompat.Builder) {
        val (title, line) = GlassesLink.navNotificationText() ?: return
        builder.setContentTitle(title).setContentText(line)
    }

    private fun action(context: Context, what: String, label: String, code: Int): NotificationCompat.Action =
        NotificationCompat.Action.Builder(
            R.drawable.ic_glasses,
            label,
            PendingIntent.getBroadcast(
                context, code,
                Intent(context, NavNotificationReceiver::class.java).setAction(what),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).setAuthenticationRequired(false).build()

    private const val CHANNEL_NAV = "jarvis_nav"
    private const val INTERRUPTED_ID = 4711

    /**
     * "Navigazione interrotta, tocca per riprendere" (DESIGN 1.8 e 2f): il processo è morto a
     * navigazione reale in corso (record di [com.jarvis.voice.mobile.glasses.nav.NavResume] ancora
     * valido). Il tocco apre [NavStartActivity], che la riprende e poi apre Jarvis (primo piano: il
     * servizio dell'SDK e la posizione partono senza i limiti del background). Testo senza la
     * destinazione: la notifica si vede sulla schermata di blocco. Thread qualsiasi.
     */
    fun postInterrupted(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_NAV, "Navigazione", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(
                context, 14, NavStartActivity.resumeIntent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, CHANNEL_NAV)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("JARVIS: navigazione interrotta")
                .setContentText("Tocca per riprendere")
                .setContentIntent(open)
                .addAction(NotificationCompat.Action.Builder(R.drawable.ic_glasses, "Riprendi", open).build())
                .setAutoCancel(true)
                .setTimeoutAfter(com.jarvis.voice.mobile.glasses.nav.NavResume.MAX_AGE_MS)
                .build()
            nm.notify(INTERRUPTED_ID, n)
            NavLog.i(TAG, "navigazione interrotta dalla chiusura del processo: notifica per riprenderla")
        }.onFailure { Log.w(TAG, "notifica della navigazione interrotta non mostrata: ${it.javaClass.simpleName}") }
    }

    private const val CHANNEL_NAV_START = "jarvis_nav_start"
    private const val NEEDS_PHONE_ID = 4712

    /**
     * Navigazione avviata a voce che non parte da telefono bloccato (DESIGN-nav-voce.md 3.4.8):
     * notifica ad alta priorità "Navigazione verso <nome>: tocca per partire" che apre
     * [NavStartActivity] (avvio dal primo piano della destinazione tenuta in memoria). Sulla
     * schermata di blocco la versione pubblica, senza la destinazione. Scade dopo
     * [NavStartActivity.KEEP_MS]. Thread qualsiasi.
     */
    fun postNeedsPhone(context: Context, label: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_NAV_START, "Navigazione da avviare", NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(
                context, 15, NavStartActivity.intent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val public = NotificationCompat.Builder(context, CHANNEL_NAV_START)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("JARVIS: navigazione")
                .setContentText("Tocca per partire")
                .build()
            val n = NotificationCompat.Builder(context, CHANNEL_NAV_START)
                .setSmallIcon(R.drawable.ic_glasses)
                .setContentTitle("Navigazione verso ${label.take(60)}")
                .setContentText("Tocca per partire")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(public)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setTimeoutAfter(NavStartActivity.KEEP_MS)
                .build()
            nm.notify(NEEDS_PHONE_ID, n)
            NavLog.i(TAG, "navigazione a voce non partita da bloccato: notifica per partire dal telefono")
        }.onFailure { Log.w(TAG, "notifica per partire non mostrata: ${it.javaClass.simpleName}") }
    }

    /** Toglie "Navigazione interrotta" (ripresa, oppure una navigazione nuova). */
    fun cancelInterrupted(context: Context) {
        runCatching { (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(INTERRUPTED_ID) }
    }

    /** Toglie "Navigazione verso ...: tocca per partire" (è partita un'altra navigazione). */
    fun cancelNeedsPhone(context: Context) {
        runCatching { (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(NEEDS_PHONE_ID) }
    }

    internal fun handle(context: Context, action: String?) {
        NavLog.i(TAG, "azione della notifica: $action")
        when (action) {
            ACTION_STOP -> runCatching { Nav.engine(context).stop() }
                .onFailure { Log.w(TAG, "navigazione non fermata: ${it.javaClass.simpleName}") }
            ACTION_RESUME_LENS -> GlassesLink.resumeNavLens()
            ACTION_VOICE_ONLY -> GlassesLink.navVoiceOnlyOn()
        }
    }
}

/** Azioni "Ferma", "Solo voce", "Riprendi lente" della notifica (thread principale). */
class NavNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = NavNotification.handle(context.applicationContext, intent.action)
}
