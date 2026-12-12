package com.jarvis.voice.mobile.glasses.remote

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.voice.mobile.glasses.GlassesPrefs
import com.jarvis.voice.mobile.service.JarvisForegroundService

/**
 * Dopo l'accensione del telefono o un aggiornamento dell'app: riavvia il foreground service
 * (quindi il telecomando) se il telecomando è attivo e il token c'è. Da qui Android concede solo
 * connectedDevice (serve BLUETOOTH_CONNECT, già dato per il DAT), non microphone: il service parte
 * disarmato e la notifica chiede di aprire l'app. Il comando arrivato intanto risponde
 * mic_not_armed, e la lente lo dice.
 */
class RemoteBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = GlassesPrefs(context)
        if (!prefs.remoteEnabled || prefs.remoteToken.isBlank()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "BLUETOOTH_CONNECT non concesso: telecomando non avviato")
            return
        }
        runCatching { JarvisForegroundService.startInBackground(context) }
            .onSuccess { Log.i(TAG, "${intent.action}: foreground service avviato per il telecomando") }
            .onFailure { Log.w(TAG, "foreground service non avviato: ${it.message}") }
    }

    private companion object {
        const val TAG = "RemoteBoot"
    }
}
