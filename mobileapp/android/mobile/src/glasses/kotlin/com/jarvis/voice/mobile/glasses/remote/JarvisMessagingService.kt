package com.jarvis.voice.mobile.glasses.remote

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Messaggi FCM di glasses-remote (solo `data`, vedi [RemotePush]) e registrazione FCM con il
 * Firebase Installation ID (`firebase_messaging_installation_id_enabled` nel manifest: da
 * firebase-messaging 25.1.0 il token è deprecato e arriva il FID in [onRegistered]).
 *
 * [onMessageReceived] gira su un thread di Firebase con pochi secondi a disposizione: controllo,
 * avvio del percorso giusto e ack, niente di più ([RemoteControl.onPush]).
 */
class JarvisMessagingService : FirebaseMessagingService() {

    override fun onRegistered(fid: String) {
        Log.i(TAG, "registrazione FCM (FID) ricevuta")
        RemoteControl.onFid(applicationContext, fid)
    }

    override fun onUnregistered(fid: String) {
        Log.i(TAG, "registrazione FCM cancellata")
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val receivedAt = System.currentTimeMillis()
        val prio = prioName(message.priority)
        if (message.originalPriority != message.priority) {
            Log.w(TAG, "messaggio declassato da FCM: ${prioName(message.originalPriority)} -> $prio")
        }
        val lat = message.sentTime.takeIf { it > 0 }?.let { receivedAt - it }
        // Comandi, abbinamento, avvisi, prova e (fase 4) `show`, il contenuto per la lente: con la
        // preferenza spenta ack `disabled`, service acceso = diretto, altrimenti foreground service
        // connectedDevice, rifiutato = ack `fgs_denied` (RemoteControl.onShow)
        RemoteControl.onPush(applicationContext, message.data, PushMeta(prio, lat), receivedAt)
    }

    override fun onDeletedMessages() {
        // Troppi messaggi in coda per questo telefono: per i comandi non conta (scadono in 4 s)
        Log.w(TAG, "FCM ha scartato messaggi in attesa")
    }

    private fun prioName(p: Int): String = when (p) {
        RemoteMessage.PRIORITY_HIGH -> PushMeta.HIGH
        RemoteMessage.PRIORITY_NORMAL -> PushMeta.NORMAL
        else -> "unknown"
    }

    private companion object {
        const val TAG = "JarvisFCM"
    }
}
