package com.jarvis.voice.mobile.glasses

import android.content.Intent
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jarvis.voice.mobile.glasses.nav.NavMetrics

/** "Esporta log" delle due aree Sviluppo (occhiali e navigazione): lo stesso registro, navigazione e menu Casa insieme. */
@Composable
internal fun ExportLogButton() {
    val ctx = LocalContext.current
    OutlinedButton(onClick = {
        val text = NavMetrics.lines().joinToString("\n").ifEmpty { "Ancora nessuna riga nel log" }
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Log di Jarvis sugli occhiali")
            .putExtra(Intent.EXTRA_TEXT, text)
        ctx.startActivity(Intent.createChooser(send, "Esporta il log"))
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Esporta log") }
}
