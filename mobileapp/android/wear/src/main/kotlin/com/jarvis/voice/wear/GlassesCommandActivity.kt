package com.jarvis.voice.wear

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.jarvis.voice.shared.wear.DataLayer
import com.jarvis.voice.shared.wear.WatchGlasses
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pulsante "Jarvis occhiali" (fase 4, DESIGN-fase3-4.md 6.1): manda al telefono il comando
 * ([DataLayer.PATH_GLASSES], extra [EXTRA_CMD]: `live` di default, `ask` o `stop` dalla tile),
 * aspetta l'esito al più [WatchGlasses.ACK_TIMEOUT_MS], lo mostra per [SHOW_MS] e si chiude. Ha una
 * voce sua nel launcher ("Jarvis occhiali" = live), così si può assegnare al doppio tocco del tasto
 * Home del Galaxy Watch. Niente microfono qui: la live usa quello degli occhiali.
 */
class GlassesCommandActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cmd = intent?.getStringExtra(EXTRA_CMD)?.takeIf { it in WatchGlasses.COMMANDS } ?: WatchGlasses.CMD_LIVE
        setContent {
            MaterialTheme {
                var text by remember { mutableStateOf(if (cmd == WatchGlasses.CMD_ASK) "Chiedo agli occhiali..." else "Avvio la live...") }
                LaunchedEffect(Unit) {
                    val ack = send(cmd)
                    text = WatchGlasses.message(cmd, ack)
                    delay(SHOW_MS)
                    finish()
                }
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    Text(text, textAlign = TextAlign.Center)
                }
            }
        }
    }

    /** Comando al telefono ed esito; null = nessun telefono o nessuna risposta in tempo. */
    private suspend fun send(cmd: String): WatchGlasses.Ack? {
        val messages = Wearable.getMessageClient(this)
        val node = runCatching {
            val nodes = Wearable.getNodeClient(this).connectedNodes.await()
            nodes.firstOrNull { it.isNearby }?.id ?: nodes.firstOrNull()?.id
        }.getOrNull() ?: return null
        val id = WatchGlasses.newId()
        val got = CompletableDeferred<WatchGlasses.Ack>()
        val listener = MessageClient.OnMessageReceivedListener { e ->
            if (e.path == DataLayer.PATH_GLASSES_ACK) {
                WatchGlasses.parseAck(e.data)?.takeIf { it.id == id }?.let { got.complete(it) }
            }
        }
        messages.addListener(listener)
        return try {
            messages.sendMessage(node, DataLayer.PATH_GLASSES, WatchGlasses.commandBytes(cmd, id)).await()
            Log.i(TAG, "comando $cmd ($id) al telefono")
            withTimeoutOrNull(WatchGlasses.ACK_TIMEOUT_MS) { got.await() }
        } catch (e: Exception) {
            Log.w(TAG, "comando $cmd non mandato: ${e.message}")
            null
        } finally {
            messages.removeListener(listener)
        }
    }

    companion object {
        const val EXTRA_CMD = "cmd"
        /** Esito visibile sull'orologio prima della chiusura. */
        const val SHOW_MS = 1_500L
        private const val TAG = "GlassesCommand"
    }
}
