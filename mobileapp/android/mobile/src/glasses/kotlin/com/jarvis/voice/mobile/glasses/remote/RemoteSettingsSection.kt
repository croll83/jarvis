package com.jarvis.voice.mobile.glasses.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import com.jarvis.voice.mobile.glasses.CheckCard
import com.jarvis.voice.mobile.glasses.CheckState
import com.jarvis.voice.mobile.glasses.GlassesChecks
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.GlassesPrefs
import com.jarvis.voice.mobile.glasses.Hint
import com.jarvis.voice.mobile.glasses.SectionTitle
import com.jarvis.voice.mobile.ui.JarvisColors
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Sezione "Telecomando occhiali" delle impostazioni (TELECOMANDO.md, sezione 11): Firebase e
 * registrazione, servizio glasses-remote, permessi che servono al risveglio ("Mostra sopra altre
 * app", notifiche, microfono, App mai in sospensione), interruttore, token e indirizzo, finestra
 * calda, abbinamento, prova, occhiali abbinati con revoca.
 */
@Composable
fun RemoteSettingsSection(resumeTick: Int) {
    val ctx = LocalContext.current
    val prefs = GlassesLink.prefs
    val scope = rememberCoroutineScope()
    RemoteControl.init(ctx)
    val enabled by RemoteControl.enabled.collectAsState()
    val contact by RemoteControl.contact.collectAsState()
    val fidSentAt by RemoteControl.fidSentAt.collectAsState()
    val pending by RemoteControl.pairRequest.collectAsState()
    val devices by RemoteControl.devices.collectAsState()
    var token by remember { mutableStateOf(prefs.remoteToken) }
    var url by remember { mutableStateOf(prefs.remoteUrl) }
    var warm by remember { mutableStateOf(prefs.remoteWarmMin) }
    var note by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirmRevoke by remember { mutableStateOf<PairedDevice?>(null) }
    val overlay = remember(resumeTick) { Settings.canDrawOverlays(ctx) }
    val notifications = remember(resumeTick) { notificationsOk(ctx) && RemoteControl.commandNotificationsOk(ctx) }
    val mic = remember(resumeTick) { GlassesChecks.granted(ctx, Manifest.permission.RECORD_AUDIO) }
    val firebase = FirebaseInit.status

    // Alla prima apertura (e a ogni ritorno nell'app): lista degli occhiali e richiesta in sospeso
    LaunchedEffect(resumeTick, enabled) {
        if (prefs.remoteToken.isNotBlank()) {
            RemoteControl.refreshDevices()
            RemoteControl.fetchPairRequest()
        }
    }

    fun run(block: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            note = try { block() } finally { busy = false }
        }
    }

    SectionTitle("Telecomando occhiali")
    Hint(
        "L'icona Jarvis nella griglia delle app degli occhiali (Web App) avvia un turno o una live anche con il " +
            "telefono bloccato in tasca. Il servizio glasses-remote sveglia il telefono con Firebase (FCM): nessuna " +
            "connessione sempre aperta, nessun servizio sempre acceso. Se Jarvis non è già attivo, il telefono accende " +
            "lo schermo per un attimo (finestra nera) per poter usare il microfono."
    )

    CheckCard(
        state = when (firebase) {
            FirebaseInit.Status.READY -> if (fidSentAt > 0) CheckState.OK else CheckState.INFO
            else -> CheckState.KO
        },
        title = "Firebase: " + when (firebase) {
            FirebaseInit.Status.READY -> "attivo"
            FirebaseInit.Status.NOT_CONFIGURED -> "non configurato in questa build"
            FirebaseInit.Status.FAILED -> "errore"
        },
        detail = when (firebase) {
            FirebaseInit.Status.NOT_CONFIGURED ->
                "Il telecomando non può funzionare: l'APK è stato compilato senza i valori del progetto Firebase " +
                    "(${FirebaseInit.detail}). Vedi GLASSES.md, \"Firebase\"."
            FirebaseInit.Status.FAILED -> "Inizializzazione fallita: ${FirebaseInit.detail}"
            FirebaseInit.Status.READY -> when {
                fidSentAt > 0 -> "Registrazione di questo telefono inviata al servizio il ${date(fidSentAt)}."
                prefs.remoteFid.isNotEmpty() -> "Registrazione FCM pronta, non ancora inviata al servizio."
                enabled -> "Registrazione FCM in corso..."
                else -> "Accendi \"Telecomando attivo\" per registrare il telefono."
            }
        },
    )

    CheckCard(
        state = when {
            prefs.remoteToken.isBlank() -> CheckState.KO
            contact == null -> CheckState.UNKNOWN
            contact?.ok == true -> CheckState.OK
            else -> CheckState.KO
        },
        title = "Servizio glasses-remote: " + when {
            prefs.remoteToken.isBlank() -> "manca il token"
            contact == null -> "non ancora contattato"
            contact?.ok == true -> "raggiungibile"
            else -> "non raggiungibile"
        },
        detail = contact?.let { c ->
            "Ultimo contatto ${date(c.at)}" + if (c.ok) "." else ": ${c.why}. Tailscale acceso sul telefono?"
        } ?: "Indirizzo ${prefs.remoteUrl}, solo dentro Tailscale.",
    )

    SectionTitle("Permessi per il risveglio", color = JarvisColors.textPrimary)
    CheckCard(
        state = if (overlay) CheckState.OK else CheckState.KO,
        title = "Mostra sopra altre app",
        detail = if (overlay) {
            "Consentito: un comando dagli occhiali apre Jarvis per un attimo anche a telefono bloccato, e il microfono parte da solo."
        } else {
            "Non consentito: a ogni comando compare la notifica \"tocca per parlare\" e la lente dice di toccarla. " +
                "Impostazioni, App, Jarvis, \"Mostra sopra altre app\": Consentito. Se l'interruttore è grigio " +
                "(\"Impostazione con limitazioni\", app installata fuori dal Play Store): prima \"Info app\", " +
                "menu ⋮ in alto a destra, \"Consenti impostazioni con limitazioni\", conferma, poi di nuovo qui."
        },
    ) {
        if (!overlay) {
            Row {
                OutlinedButton(onClick = {
                    runCatching {
                        ctx.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.onFailure { GlassesChecks.openAppSettings(ctx) }
                }) { Text("Apri \"Mostra sopra altre app\"") }
                // Il menu ⋮ con "Consenti impostazioni con limitazioni" sta in Info app
                TextButton(onClick = { GlassesChecks.openAppSettings(ctx) }) { Text("Info app") }
            }
        }
    }
    CheckCard(
        state = if (notifications) CheckState.OK else CheckState.KO,
        title = "Notifiche",
        detail = "Servono per \"tocca per parlare\", le richieste di abbinamento, la prova e la notifica di Jarvis " +
            "durante il turno, anche sulla schermata di blocco. Anche il canale \"Comandi del telecomando\" deve " +
            "restare acceso: senza, la lente dice \"Notifiche di Jarvis spente sul telefono\".",
    ) {
        if (!notifications) TextButton(onClick = { GlassesChecks.openAppSettings(ctx) }) { Text("Impostazioni app") }
    }
    CheckCard(
        state = if (mic) CheckState.OK else CheckState.KO,
        title = "Microfono",
        detail = "Senza il permesso Android rifiuta il microfono anche al telecomando (la lente dice \"microfono negato\").",
    ) {
        if (!mic) TextButton(onClick = { GlassesChecks.openAppSettings(ctx) }) { Text("Impostazioni app") }
    }
    CheckCard(
        state = CheckState.UNKNOWN,
        title = "App mai in sospensione (Samsung)",
        detail = "Da controllare a mano: Assistenza dispositivo, Batteria, Limiti utilizzo in background, \"App mai in " +
            "sospensione\": aggiungi Jarvis. Un'app in sospensione profonda non riceve i messaggi finché non la apri, e " +
            "col telecomando puoi non aprire Jarvis per settimane. La batteria può restare \"Ottimizzata\". Dopo " +
            "l'installazione o un \"Arresto forzato\" apri Jarvis una volta.",
    ) {
        TextButton(onClick = { GlassesChecks.openAppSettings(ctx) }) { Text("Impostazioni app") }
    }

    SectionTitle("Collegamento", color = JarvisColors.textPrimary)
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Telecomando attivo", color = JarvisColors.textPrimary, fontSize = 14.sp)
            Text(
                "Spento: il servizio rifiuta i comandi senza svegliare il telefono (abbinamento e revoca funzionano lo stesso).",
                color = JarvisColors.textMuted, fontSize = 12.sp,
            )
        }
        Switch(
            checked = enabled,
            enabled = !busy,
            onCheckedChange = { on ->
                run {
                    val ok = RemoteControl.setEnabled(on)
                    when {
                        prefs.remoteToken.isBlank() -> "Salvato. Manca il token: il servizio non lo sa ancora."
                        ok -> if (on) "Telecomando attivo." else "Telecomando spento."
                        else -> "Salvato sul telefono, ma il servizio non ha risposto: riprova con Tailscale acceso."
                    }
                }
            },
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
        OutlinedButton(enabled = !busy, onClick = {
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                note = "L'indirizzo deve iniziare con http:// (per esempio ${GlassesPrefs.DEFAULT_REMOTE_URL})."
                return@OutlinedButton
            }
            run {
                val ok = RemoteControl.saveEndpoint(token, url)
                url = prefs.remoteUrl
                when {
                    token.isBlank() -> "Salvato: senza token il telecomando non funziona."
                    ok -> "Salvato, il servizio ha risposto."
                    else -> "Salvato, ma il servizio non ha risposto: controlla token, indirizzo e Tailscale."
                }
            }
        }) { Text("Salva") }
        TextButton(enabled = !busy && prefs.remoteToken.isNotBlank(), onClick = {
            run {
                RemoteControl.test() ?.let { "Prova non partita: $it" }
                    ?: "Prova inviata: entro qualche secondo deve comparire la notifica \"Telecomando: prova riuscita\"."
            }
        }) { Text("Prova") }
    }

    Text("Finestra calda", color = JarvisColors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
    Hint(
        "Dopo un comando dagli occhiali, o dopo che hai chiuso l'app, Jarvis resta pronto per questo tempo: il " +
            "comando dopo parte subito, senza riaccendere lo schermo. Intanto la notifica di Jarvis è visibile, poi " +
            "sparisce da sola."
    )
    for (m in GlassesPrefs.WARM_CHOICES_MIN) {
        Row(
            Modifier.fillMaxWidth().selectable(selected = warm == m, onClick = { warm = m; prefs.remoteWarmMin = m })
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = warm == m, onClick = { warm = m; prefs.remoteWarmMin = m })
            Text(
                when (m) {
                    0 -> "Nessuna (si chiude a fine turno)"
                    1 -> "1 minuto"
                    else -> "$m minuti"
                } + if (m == GlassesPrefs.DEFAULT_WARM_MIN) " (consigliato)" else "",
                color = JarvisColors.textPrimary, fontSize = 14.sp,
            )
        }
    }

    Row(Modifier.padding(top = 6.dp)) {
        OutlinedButton(
            enabled = !busy && prefs.remoteToken.isNotBlank(),
            onClick = {
                run {
                    if (RemoteControl.openPairWindow()) {
                        "Abbinamento aperto per 5 minuti: apri Jarvis sugli occhiali e premi \"Abbina\". " +
                            "Poi tocca la notifica e scrivi il codice che vedi sulla lente."
                    } else {
                        "Servizio non raggiungibile: abbinamento non aperto."
                    }
                }
            },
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
        list == null -> Hint(if (prefs.remoteToken.isBlank()) "Lista disponibile con il token del telefono." else "Lista non ancora ricevuta dal servizio.")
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
                    run { if (RemoteControl.revoke(d.deviceId)) "Revocati." else "Servizio non raggiungibile: revoca non inviata." }
                }) { Text("Revoca", color = JarvisColors.red) }
            },
            dismissButton = { TextButton(onClick = { confirmRevoke = null }) { Text("Indietro") } },
        )
    }
}

/** Notifiche concesse (Android 13+) e non spente per l'app. */
private fun notificationsOk(ctx: Context): Boolean {
    val perm = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        GlassesChecks.granted(ctx, Manifest.permission.POST_NOTIFICATIONS)
    return perm && NotificationManagerCompat.from(ctx).areNotificationsEnabled()
}

/** Data breve da millisecondi o secondi epoch (0 = mai). */
private fun date(t: Long): String {
    if (t <= 0) return "mai"
    val ms = if (t < 100_000_000_000L) t * 1_000 else t
    return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))
}
