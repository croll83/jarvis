package com.jarvis.voice.mobile.glasses.remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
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
import com.jarvis.voice.mobile.glasses.GroupLabel
import com.jarvis.voice.mobile.glasses.Hint
import com.jarvis.voice.mobile.ui.ChoiceRow
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.SwitchRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Quello che si sta scrivendo e la richiesta in corso verso il servizio. Vive quanto la schermata, non
 * quanto il gruppo "Telecomando", che si può chiudere a metà.
 */
@Stable
class RemoteForm internal constructor(private val scope: CoroutineScope) {
    var token by mutableStateOf(GlassesLink.prefs.remoteToken)
    var url by mutableStateOf(GlassesLink.prefs.remoteUrl)
    var note by mutableStateOf<Note?>(null)
    var busy by mutableStateOf(false)
        private set

    /** Accanto a quale comando va mostrato l'esito. */
    enum class Place { SWITCH, PAIRING, SERVICE }

    class Note(val place: Place, val text: String)

    /** Una richiesta alla volta; il testo che torna si mostra accanto al comando che l'ha chiesta. */
    fun run(place: Place, block: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            note = try { block()?.let { Note(place, it) } } finally { busy = false }
        }
    }
}

/**
 * Stato del telecomando per la schermata. Alla prima apertura (e a ogni ritorno nell'app) rilegge la
 * lista degli occhiali e la richiesta di abbinamento in sospeso, anche a gruppo chiuso: il riassunto
 * la segnala.
 */
@Composable
fun rememberRemoteForm(resumeTick: Int): RemoteForm {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val form = remember { RemoteControl.init(ctx); RemoteForm(scope) }
    val enabled by RemoteControl.enabled.collectAsState()
    LaunchedEffect(resumeTick, enabled) {
        if (GlassesLink.prefs.remoteToken.isNotBlank()) {
            RemoteControl.refreshDevices()
            RemoteControl.fetchPairRequest()
        }
    }
    return form
}

/** Riassunto del gruppo chiuso. */
@Composable
fun remoteSummary(): String {
    val enabled by RemoteControl.enabled.collectAsState()
    val pending by RemoteControl.pairRequest.collectAsState()
    return when {
        pending != null -> "C'è una richiesta di abbinamento"
        enabled -> "Attivo"
        else -> "Spento"
    }
}

/**
 * Gruppo "Telecomando" delle impostazioni (TELECOMANDO.md, sezione 11): interruttore, permessi che
 * servono al risveglio ("Mostra sopra altre app", notifiche, microfono, App mai in sospensione),
 * collegamento al servizio glasses-remote, finestra calda, abbinamento, occhiali abbinati con
 * revoca. Firebase sta in [RemoteDevSection].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteSettingsSection(resumeTick: Int, form: RemoteForm) {
    val ctx = LocalContext.current
    val prefs = GlassesLink.prefs
    val enabled by RemoteControl.enabled.collectAsState()
    val contact by RemoteControl.contact.collectAsState()
    val pending by RemoteControl.pairRequest.collectAsState()
    val devices by RemoteControl.devices.collectAsState()
    var warm by remember { mutableStateOf(prefs.remoteWarmMin) }
    var confirmRevoke by remember { mutableStateOf<PairedDevice?>(null) }
    val overlay = remember(resumeTick) { Settings.canDrawOverlays(ctx) }
    val notifications = remember(resumeTick) { notificationsOk(ctx) && RemoteControl.commandNotificationsOk(ctx) }
    val mic = remember(resumeTick) { GlassesChecks.granted(ctx, Manifest.permission.RECORD_AUDIO) }
    val big = Modifier.heightIn(min = 48.dp)

    Hint(
        "L'icona Jarvis fra le app degli occhiali avvia una domanda o una live anche con il telefono bloccato in " +
            "tasca. Se Jarvis non è già attivo, il telefono accende lo schermo per un attimo (finestra nera) per poter " +
            "usare il microfono."
    )
    if (!FirebaseInit.ready) {
        CheckCard(
            state = CheckState.KO,
            title = "Telecomando non disponibile",
            detail = "Questa versione dell'app non può ricevere i comandi dagli occhiali: serve quella pubblicata.",
        )
    }
    SwitchRow(
        title = "Telecomando attivo",
        subtitle = "Spento: i comandi dagli occhiali non svegliano il telefono. Abbinare e revocare si può lo stesso.",
        checked = enabled,
        enabled = !form.busy,
        onChange = { on ->
            form.run(RemoteForm.Place.SWITCH) {
                val ok = RemoteControl.setEnabled(on)
                when {
                    prefs.remoteToken.isBlank() -> "Salvato. Manca il codice del telefono: il servizio non lo sa ancora."
                    ok -> if (on) "Telecomando attivo." else "Telecomando spento."
                    else -> "Salvato sul telefono, ma il servizio non ha risposto: riprova con Tailscale acceso."
                }
            }
        },
    )
    Outcome(form, RemoteForm.Place.SWITCH)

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

    GroupLabel("Occhiali abbinati")
    val list = devices
    when {
        list == null -> Hint(
            if (prefs.remoteToken.isBlank()) "La lista arriva dopo aver scritto il codice del telefono, qui sotto."
            else "Lista non ancora ricevuta dal servizio."
        )
        list.isEmpty() -> Hint("Nessuno.")
        else -> list.forEach { d ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.name.ifEmpty { d.deviceId.take(8) }, color = JarvisColors.textPrimary, fontSize = 15.sp)
                    Text(
                        "Abbinati ${date(d.created)}, ultimo uso ${date(d.lastUsed)}",
                        color = JarvisColors.textMuted, fontSize = 13.sp,
                    )
                }
                TextButton(onClick = { confirmRevoke = d }, modifier = big) { Text("Revoca", color = JarvisColors.red) }
            }
        }
    }
    OutlinedButton(
        enabled = !form.busy && prefs.remoteToken.isNotBlank(),
        modifier = big,
        onClick = {
            form.run(RemoteForm.Place.PAIRING) {
                if (RemoteControl.openPairWindow()) {
                    "Abbinamento aperto per 5 minuti: apri Jarvis sugli occhiali e premi \"Abbina\". " +
                        "Poi tocca la notifica e scrivi il codice che vedi sulla lente."
                } else {
                    "Servizio non raggiungibile: abbinamento non aperto."
                }
            }
        },
    ) { Text("Abbina telecomando") }
    Outcome(form, RemoteForm.Place.PAIRING)

    GroupLabel("Quanto resta pronto")
    Hint(
        "Dopo un comando dagli occhiali, o dopo che hai chiuso l'app, Jarvis resta pronto per questo tempo: il " +
            "comando dopo parte subito, senza riaccendere lo schermo. Intanto la notifica di Jarvis è visibile, poi " +
            "sparisce da sola."
    )
    for (m in GlassesPrefs.WARM_CHOICES_MIN) {
        ChoiceRow(
            title = when (m) {
                0 -> "Si chiude subito dopo la risposta"
                1 -> "1 minuto"
                else -> "$m minuti"
            } + if (m == GlassesPrefs.DEFAULT_WARM_MIN) " (consigliato)" else "",
            selected = warm == m,
            onSelect = { warm = m; prefs.remoteWarmMin = m },
        )
    }

    GroupLabel("Permessi per il risveglio")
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

    GroupLabel("Collegamento al servizio")
    CheckCard(
        state = when {
            prefs.remoteToken.isBlank() -> CheckState.KO
            contact == null -> CheckState.UNKNOWN
            contact?.ok == true -> CheckState.OK
            else -> CheckState.KO
        },
        title = "Servizio del telecomando: " + when {
            prefs.remoteToken.isBlank() -> "manca il codice"
            contact == null -> "non ancora contattato"
            contact?.ok == true -> "raggiungibile"
            else -> "non raggiungibile"
        },
        detail = contact?.let { c ->
            "Ultimo contatto ${date(c.at)}" + if (c.ok) "." else ": ${c.why}. Tailscale acceso sul telefono?"
        } ?: "Indirizzo ${prefs.remoteUrl}, solo dentro Tailscale.",
    )
    OutlinedTextField(
        value = form.token,
        onValueChange = { form.token = it.trim(); form.note = null },
        label = { Text("Codice del telefono") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = form.url,
        onValueChange = { form.url = it.trim(); form.note = null },
        label = { Text("Indirizzo del servizio") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done,
        ),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    )
    FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !form.busy, modifier = big, onClick = {
            if (!form.url.startsWith("http://") && !form.url.startsWith("https://")) {
                form.note = RemoteForm.Note(
                    RemoteForm.Place.SERVICE,
                    "L'indirizzo deve iniziare con http:// (per esempio ${GlassesPrefs.DEFAULT_REMOTE_URL}).",
                )
                return@OutlinedButton
            }
            form.run(RemoteForm.Place.SERVICE) {
                val ok = RemoteControl.saveEndpoint(form.token, form.url)
                form.url = prefs.remoteUrl
                when {
                    form.token.isBlank() -> "Salvato: senza codice il telecomando non funziona."
                    ok -> "Salvato, il servizio ha risposto."
                    else -> "Salvato, ma il servizio non ha risposto: controlla codice, indirizzo e Tailscale."
                }
            }
        }) { Text("Salva") }
        TextButton(enabled = !form.busy && prefs.remoteToken.isNotBlank(), modifier = big, onClick = {
            form.run(RemoteForm.Place.SERVICE) {
                RemoteControl.test()?.let { "Prova non partita: $it" }
                    ?: "Prova inviata: entro qualche secondo deve comparire la notifica \"Telecomando: prova riuscita\"."
            }
        }) { Text("Prova") }
    }
    Outcome(form, RemoteForm.Place.SERVICE)

    confirmRevoke?.let { d ->
        AlertDialog(
            onDismissRequest = { confirmRevoke = null },
            title = { Text("Revocare questi occhiali?") },
            text = { Text("La loro chiave smette subito di valere. Per usarli di nuovo serve un nuovo abbinamento.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevoke = null
                    form.run(RemoteForm.Place.PAIRING) { if (RemoteControl.revoke(d.deviceId)) "Revocati." else "Servizio non raggiungibile: revoca non inviata." }
                }) { Text("Revoca", color = JarvisColors.red) }
            },
            dismissButton = { TextButton(onClick = { confirmRevoke = null }) { Text("Indietro") } },
        )
    }
}

@Composable
private fun Outcome(form: RemoteForm, place: RemoteForm.Place) {
    form.note?.takeIf { it.place == place }?.let { Hint(it.text) }
}

/** Firebase per l'area Sviluppo: configurato in questa build, registrazione inviata al servizio. */
@Composable
fun RemoteDevSection() {
    val enabled by RemoteControl.enabled.collectAsState()
    val fidSentAt by RemoteControl.fidSentAt.collectAsState()
    val firebase = FirebaseInit.status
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
                GlassesLink.prefs.remoteFid.isNotEmpty() -> "Registrazione FCM pronta, non ancora inviata al servizio."
                enabled -> "Registrazione FCM in corso..."
                else -> "Accendi \"Telecomando attivo\" per registrare il telefono."
            }
        },
    )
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
