package com.jarvis.voice.mobile.glasses.remote

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.glasses.CheckCard
import com.jarvis.voice.mobile.glasses.CheckState
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.Hint
import com.jarvis.voice.mobile.glasses.SectionTitle
import com.jarvis.voice.mobile.ui.JarvisColors
import java.text.DateFormat
import java.util.Date

/**
 * Sezione "Telecomando occhiali" delle impostazioni: collegamento con glasses-remote, token,
 * interruttore, abbinamento, occhiali abbinati con revoca, microfono armato e "Mostra sopra altre
 * app" (servirà al riarmo automatico, seconda tappa).
 */
@Composable
fun RemoteSettingsSection(resumeTick: Int) {
    val ctx = LocalContext.current
    val prefs = GlassesLink.prefs
    RemoteControl.init(ctx)
    val status by RemoteControl.status.collectAsState()
    val enabled by RemoteControl.enabled.collectAsState()
    val pending by RemoteControl.pairRequest.collectAsState()
    val devices by RemoteControl.devices.collectAsState()
    val armed by GlassesLink.micArmed.collectAsState()
    val attached by GlassesLink.attached.collectAsState()
    var token by remember { mutableStateOf(prefs.remoteToken) }
    var url by remember { mutableStateOf(prefs.remoteUrl) }
    var note by remember { mutableStateOf<String?>(null) }
    var confirmRevoke by remember { mutableStateOf<PairedDevice?>(null) }
    val overlay = remember(resumeTick) { Settings.canDrawOverlays(ctx) }

    LaunchedEffect(status) {
        if (status == RemoteLink.Status.CONNECTED) RemoteControl.refreshDevices()
    }

    SectionTitle("Telecomando occhiali")
    Hint(
        "L'icona Jarvis nella griglia delle app degli occhiali (Web App) avvia un turno o una live anche con il " +
            "telefono bloccato in tasca. Il telefono resta collegato al servizio glasses-remote dentro Tailscale."
    )
    CheckCard(
        state = when {
            status == RemoteLink.Status.CONNECTED && armed && enabled -> CheckState.OK
            status == RemoteLink.Status.CONNECTED -> CheckState.INFO
            else -> CheckState.KO
        },
        title = "Collegamento: " + when (status) {
            RemoteLink.Status.OFF -> when {
                !attached -> "servizio di Jarvis spento (apri l'app)"
                prefs.remoteToken.isBlank() -> "spento (manca il token)"
                else -> "spento (indirizzo non valido?)"
            }
            RemoteLink.Status.CONNECTING -> "in corso..."
            RemoteLink.Status.CONNECTED -> "collegato"
            RemoteLink.Status.WAITING -> "non raggiungibile, riprovo (Tailscale acceso?)"
            RemoteLink.Status.AUTH_FAILED -> "token rifiutato dal servizio"
        },
        detail = "Microfono: " + when {
            !attached -> "servizio di Jarvis spento"
            armed -> "pronto anche a telefono bloccato"
            else -> "non disponibile, Android ha riavviato Jarvis da solo: riapri l'app per riattivarlo"
        } +
            "\nMostra sopra altre app: " + (if (overlay) "consentito" else "non consentito") +
            " (servirà a riattivare il microfono senza aprire l'app)",
    ) {
        if (!overlay) {
            OutlinedButton(onClick = {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }) { Text("Mostra sopra altre app") }
        }
    }

    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Telecomando attivo", color = JarvisColors.textPrimary, fontSize = 14.sp)
            Text(
                "Spento: i comandi dagli occhiali vengono rifiutati (abbinamento e revoca funzionano lo stesso).",
                color = JarvisColors.textMuted, fontSize = 12.sp,
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = { RemoteControl.setEnabled(it) },
            modifier = Modifier.padding(start = 12.dp),
        )
    }

    OutlinedTextField(
        value = token,
        onValueChange = { token = it.trim(); note = null },
        label = { Text("Token del telefono (PHONE_TOKEN)") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = url,
        onValueChange = { url = it.trim(); note = null },
        label = { Text("Indirizzo del servizio") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    )
    Row(Modifier.padding(top = 6.dp)) {
        OutlinedButton(onClick = {
            if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                note = "L'indirizzo deve iniziare con ws:// o wss://."
                return@OutlinedButton
            }
            prefs.remoteToken = token
            prefs.remoteUrl = url
            url = prefs.remoteUrl
            RemoteControl.reconfigure()
            note = if (token.isBlank()) "Salvato: senza token il telecomando resta scollegato." else "Salvato."
        }) { Text("Salva e collega") }
    }

    Row(Modifier.padding(top = 6.dp)) {
        OutlinedButton(
            onClick = {
                note = if (RemoteControl.openPairWindow()) {
                    "Abbinamento aperto per 5 minuti: apri Jarvis sugli occhiali e premi \"Abbina\". " +
                        "Poi scrivi qui il codice che vedi sulla lente."
                } else {
                    "Telecomando non collegato: abbinamento non aperto."
                }
            },
            enabled = status == RemoteLink.Status.CONNECTED,
        ) { Text("Abbina telecomando") }
    }
    pending?.let { req ->
        CheckCard(
            state = CheckState.INFO,
            title = "Richiesta di abbinamento da ${req.ip.ifEmpty { "?" }}",
            detail = "Apri e scrivi il codice che vedi sulla lente. Nessun codice sulla lente: nega.",
        ) {
            OutlinedButton(onClick = {
                ctx.startActivity(Intent(ctx, PairApproveActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("Controlla e approva") }
        }
    }
    note?.let { Hint(it) }

    Text("Occhiali abbinati", color = JarvisColors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
    val list = devices
    when {
        list == null -> Hint(if (status == RemoteLink.Status.CONNECTED) "Carico..." else "Lista disponibile a telecomando collegato.")
        list.isEmpty() -> Hint("Nessuno.")
        else -> list.forEach { d ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.name.ifEmpty { d.deviceId.take(8) }, color = JarvisColors.textPrimary, fontSize = 14.sp)
                    Text(
                        "Abbinati ${date(d.created)}, ultimo uso ${date(d.lastUsed)}",
                        color = JarvisColors.textMuted, fontSize = 12.sp,
                    )
                }
                TextButton(onClick = { confirmRevoke = d }) { Text("Revoca", color = JarvisColors.red) }
            }
        }
    }

    confirmRevoke?.let { d ->
        AlertDialog(
            onDismissRequest = { confirmRevoke = null },
            title = { Text("Revocare questi occhiali?") },
            text = { Text("La loro chiave smette subito di valere. Per usarli di nuovo serve un nuovo abbinamento.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevoke = null
                    note = if (RemoteControl.revoke(d.deviceId)) "Revoca inviata." else "Telecomando non collegato: revoca non inviata."
                }) { Text("Revoca", color = JarvisColors.red) }
            },
            dismissButton = { TextButton(onClick = { confirmRevoke = null }) { Text("Indietro") } },
        )
    }
}

/** Data breve da millisecondi o secondi epoch (0 = mai). */
private fun date(t: Long): String {
    if (t <= 0) return "mai"
    val ms = if (t < 100_000_000_000L) t * 1_000 else t
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))
}
