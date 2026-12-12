package com.jarvis.voice.mobile.glasses

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.jarvis.voice.mobile.R

/**
 * Azioni "Occhiali" e "Live occhiali" nella notifica del foreground service. La notifica esiste
 * solo con il service vivo, quindi il microfono è già concesso: si parte senza aprire l'app.
 */
class GlassesActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val mode = when (intent.action) {
            ACTION_TURN -> GlassesLink.Mode.TURN
            ACTION_LIVE -> GlassesLink.Mode.LIVE
            else -> return
        }
        GlassesLink.init(context)
        if (!GlassesLink.start(mode)) Log.w("GlassesAction", "service non attivo: $mode ignorato")
    }

    companion object {
        private const val ACTION_TURN = "com.jarvis.voice.glasses.TURN"
        private const val ACTION_LIVE = "com.jarvis.voice.glasses.LIVE"

        fun actions(context: Context): List<NotificationCompat.Action> = listOf(
            NotificationCompat.Action(R.drawable.ic_glasses, "Occhiali: parla", pending(context, ACTION_TURN, 1)),
            NotificationCompat.Action(R.drawable.ic_glasses, "Occhiali: live", pending(context, ACTION_LIVE, 2)),
        )

        private fun pending(context: Context, action: String, code: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, code,
                Intent(context, GlassesActionReceiver::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
