package com.jarvis.voice.mobile.glasses

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.glasses.CameraFrames
import com.jarvis.voice.glasses.CameraPermission
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.GlassesVoice
import com.jarvis.voice.glasses.InputsStatus
import com.jarvis.voice.glasses.LensAutoOff
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.glasses.VoiceChannelState
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.nav.NavDebugActivity
import com.jarvis.voice.mobile.glasses.remote.RemoteControl
import com.jarvis.voice.mobile.glasses.remote.RemoteSettingsSection
import com.jarvis.voice.mobile.ui.JarvisColors

/** Impostazioni degli occhiali: stato, registrazione, device_id, ingresso del tile, hook di fase 0. */
@Composable
fun GlassesSettingsScreen(resumeTick: Int, onWizard: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val prefs = GlassesLink.prefs
    val config = JarvisRuntime.config
    val registration by GlassesSdk.registration.collectAsState()
    val devices by GlassesSdk.devices.collectAsState()
    val lens by GlassesLink.session.status.collectAsState()
    val lensError by GlassesLink.session.error.collectAsState()
    val inputs by GlassesLink.session.inputs.collectAsState()
    val inputsError by GlassesLink.session.inputsError.collectAsState()
    var controls by remember { mutableStateOf(prefs.glassesControls) }
    var cameraOn by remember { mutableStateOf(prefs.cameraEnabled) }
    var cameraReady by remember { mutableStateOf(prefs.cameraReadyInLive) }
    var lensFromJarvis by remember { mutableStateOf(prefs.lensFromJarvis) }
    var navVoice by remember { mutableStateOf(prefs.navVoice) }
    var lensContentS by remember { mutableStateOf(prefs.lensContentS) }
    val cameraWarm by GlassesLink.camera.warm.collectAsState()
    var glassesId by remember(resumeTick) { mutableStateOf(config.glassesDeviceId) }
    var idSaved by remember { mutableStateOf(false) }
    var tileMode by remember { mutableStateOf(prefs.tileMode) }
    var voiceMode by remember { mutableStateOf(prefs.voiceLaunchMode) }
    val voiceChannel by GlassesVoice.state.collectAsState()
    val voiceError by GlassesVoice.lastError.collectAsState()
    val voiceLast by HeyMeta.last.collectAsState()
    var hfp by remember { mutableStateOf(prefs.hfpRoute) }
    var afterTurnS by remember { mutableStateOf(prefs.lensAfterTurnS) }
    var quietS by remember { mutableStateOf(prefs.lensQuietS) }
    var confirmUnregister by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp).verticalScroll(rememberScrollState()),
    ) {
        Text("Occhiali Meta", color = JarvisColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 26.sp)

        SectionTitle("Stato")
        val g = devices.values.firstOrNull()
        CheckCard(
            state = if (registration == Registration.REGISTERED) CheckState.OK else CheckState.KO,
            title = "Registrazione: ${registration.label()}",
            detail = (g?.let {
                "${it.name.ifEmpty { it.model }}: firmware ${it.firmware.ifEmpty { "?" }}, batteria ${it.batteryPct}%, " +
                    it.link.label()
            } ?: "Nessun occhiale visto dal DAT.") +
                "\nLente: " + when (lens) {
                    GlassesSession.Status.READY -> "accesa"
                    GlassesSession.Status.LENS_OFF -> "spenta, sessione aperta per fotocamera o HFP (si riaccende con una novità)"
                    GlassesSession.Status.FAILED -> lensError ?: "non disponibile"
                    GlassesSession.Status.PAUSED -> "in pausa"
                    GlassesSession.Status.RECONNECTING -> "riaggancio in corso"
                    GlassesSession.Status.WAITING_DEVICE -> "aspetto che gli occhiali si colleghino"
                    GlassesSession.Status.OPENING -> "in apertura"
                    GlassesSession.Status.CLOSED -> "chiusa (si apre a ogni richiesta)"
                },
        ) {
            OutlinedButton(onClick = onWizard) { Text("Configurazione guidata") }
            TextButton(onClick = { prefs.resetOnboarding(); onWizard() }) { Text("Rifai da capo") }
            if (registration == Registration.REGISTERED) {
                TextButton(onClick = { confirmUnregister = true }) { Text("Annulla registrazione", color = JarvisColors.red) }
            }
        }

        SectionTitle("device_id degli occhiali")
        OutlinedTextField(
            value = glassesId,
            onValueChange = { glassesId = it.uppercase(); idSaved = false },
            label = { Text("device_id occhiali") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Hint(
            "Un dispositivo a sé per l'orchestrator, come il watch (tipo AndroidPhone, nessuna modifica lato " +
                "server). Nel pannello imposta forced_user_id e la casa. Il cambio vale dal prossimo avvio dell'app." +
                if (idSaved) "\nSalvato." else ""
        )
        Row {
            OutlinedButton(onClick = {
                if (glassesId.isNotBlank()) config.glassesDeviceId = glassesId
                glassesId = config.glassesDeviceId
                idSaved = true
            }) { Text("Salva device_id") }
        }

        SectionTitle("Ingresso principale")
        Hint("Cosa fa il tile \"Jarvis occhiali\". Con una live o un turno in corso, il tile li chiude.")
        for (m in GlassesLink.Mode.values()) {
            Choice(
                selected = tileMode == m,
                title = if (m == GlassesLink.Mode.LIVE) "Sessione live" else "Turno classico",
                subtitle = if (m == GlassesLink.Mode.LIVE) {
                    "live_start all'orchestrator; se non la concede, turno classico"
                } else {
                    "come il tap sul volto"
                },
                onSelect = { tileMode = m; prefs.tileMode = m },
            )
        }

        SectionTitle("Avvio con Hey Meta")
        Hint(
            "Cosa parte quando dici \"Hey Meta, apri Jarvis\" (in inglese \"Hey Meta, open Jarvis\"), anche a " +
                "telefono bloccato. Con una live o un turno già in corso non cambia niente: Meta AI riceve " +
                "\"già attivo\". Serve l'interruttore \"Launch with Hey Meta\" in Meta AI (Connessioni app, Jarvis) " +
                "e la versione del canale Beta con Voice Invocation. Se Meta AI non porta Jarvis in primo piano, il " +
                "microfono si prende con \"Mostra sopra altre app\" (sezione Telecomando) o con la notifica \"premi Live\"."
        )
        for (m in GlassesLink.Mode.values()) {
            Choice(
                selected = voiceMode == m,
                title = if (m == GlassesLink.Mode.LIVE) "Live" else "Turno",
                subtitle = if (m == GlassesLink.Mode.LIVE) {
                    "come il comando \"Jarvis Live\" del telecomando, con la fotocamera pronta"
                } else {
                    "un turno classico, come il tap sul volto"
                },
                onSelect = { voiceMode = m; prefs.voiceLaunchMode = m },
            )
        }
        Hint(
            "Canale: " + when (voiceChannel) {
                VoiceChannelState.OFF -> "spento (manca il permesso Bluetooth)"
                VoiceChannelState.WAITING_REGISTRATION -> "aspetta la registrazione in Meta AI"
                VoiceChannelState.STARTING -> "in apertura"
                VoiceChannelState.LISTENING -> "in ascolto"
                VoiceChannelState.NO_DEVICE -> "occhiali non collegati"
                VoiceChannelState.REOPENING -> "in riapertura"
            } + (voiceError?.let { "\nUltimo errore: $it" } ?: "") +
                (voiceLast?.let {
                    "\nUltimo avvio a voce: " +
                        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ITALY).format(java.util.Date(it.at)) +
                        ", " + it.text
                } ?: "")
        )

        SectionTitle("Comandi degli occhiali")
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Usa i comandi degli occhiali", color = JarvisColors.textPrimary, fontSize = 14.sp)
                Text(
                    "Mentre la lente di Jarvis è accesa (quando si spegne, anche nella live, il touchpad torna a " +
                        "Meta AI): un tocco sul touchpad o un pinch della Neural Band = azione della card (nel turno " +
                        "come il tap sul volto, nella live spegne o riaccende il microfono, a riposo chiude la " +
                        "risposta); doppio tocco = chiude live o turno; swipe = pagine del testo lungo; tasto della " +
                        "fotocamera = guarda (nella live scatta una foto nitida per la domanda che fai dopo, a riposo " +
                        "apre una live). Il tocco prolungato apre Meta AI e non chiude Jarvis. Funzione Beta di Meta " +
                        "(Developer Mode).",
                    color = JarvisColors.textMuted, fontSize = 12.sp,
                )
                Text(
                    "Stato: " + when (inputs) {
                        InputsStatus.ACTIVE -> "attivi"
                        InputsStatus.ACTIVATING -> "in attivazione"
                        InputsStatus.FAILED -> inputsError ?: "non disponibili"
                        InputsStatus.OFF -> if (controls) "si attivano con la lente" else "spenti"
                    },
                    color = if (inputs == InputsStatus.FAILED) JarvisColors.red else JarvisColors.textMuted,
                    fontSize = 12.sp,
                )
            }
            Switch(
                checked = controls,
                onCheckedChange = { controls = it; GlassesLink.setGlassesControls(it) },
                modifier = Modifier.padding(start = 12.dp),
            )
        }

        SectionTitle("Fotocamera degli occhiali")
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Jarvis può guardare", color = JarvisColors.textPrimary, fontSize = 14.sp)
                Text(
                    "Nella live Jarvis può chiedere una foto agli occhiali (\"cosa vedi?\"): lo stream si apre solo " +
                        "allora, con il LED acceso, e si chiude 45 secondi dopo l'ultima foto. Serve il permesso " +
                        "fotocamera concesso in Meta AI (configurazione guidata, passo dei permessi)." +
                        if (cameraWarm) "\nFotocamera accesa adesso." else "",
                    color = JarvisColors.textMuted, fontSize = 12.sp,
                )
            }
            Switch(
                checked = cameraOn,
                onCheckedChange = {
                    cameraOn = it
                    prefs.cameraEnabled = it
                    if (!it) GlassesLink.camera.stop()
                },
                modifier = Modifier.padding(start = 12.dp),
            )
        }

        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Fotocamera pronta durante la live", color = JarvisColors.textPrimary, fontSize = 14.sp)
                Text(
                    "LED acceso, circa 1% di batteria al minuto. Per tutta la live la fotocamera resta aperta a 2 " +
                        "fotogrammi al secondo e \"cosa vedi?\" risponde subito; si spegne col muto, col caldo, con la " +
                        "batteria bassa o a occhiali chiusi. Spenta: si apre solo quando Jarvis guarda (qualche secondo).",
                    color = JarvisColors.textMuted, fontSize = 12.sp,
                )
            }
            Switch(
                checked = cameraReady,
                enabled = cameraOn,
                onCheckedChange = { cameraReady = it; GlassesLink.setCameraReadyInLive(it) },
                modifier = Modifier.padding(start = 12.dp),
            )
        }

        CameraPermissionCard(resumeTick, registration == Registration.REGISTERED, cameraOn)

        SectionTitle("Contenuti sulla lente")
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Contenuti di Jarvis sulla lente", color = JarvisColors.textPrimary, fontSize = 14.sp)
                Text(
                    "Nella live Jarvis può mostrare schede e liste da leggere (ricette, indirizzi, numeri) e farti " +
                        "scegliere una voce con un tocco; fuori dalla live Hermes può mandare un contenuto alla lente. " +
                        "Spento: Jarvis lo dice a voce.",
                    color = JarvisColors.textMuted, fontSize = 12.sp,
                )
            }
            Switch(
                checked = lensFromJarvis,
                onCheckedChange = { lensFromJarvis = it; prefs.lensFromJarvis = it },
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Navigazione a voce", color = JarvisColors.textPrimary, fontSize = 14.sp)
                Text(
                    "\"Portami a una farmacia\", \"mostrami la strada per il Duomo\": il telefono cerca il posto vicino a dove " +
                        "sei, la lista compare sulla lente e un pinch avvia la navigazione. Vale nella live e da Hermes. " +
                        "La posizione va solo a Google, come nella schermata Navigazione. Spento: Jarvis non la propone.",
                    color = JarvisColors.textMuted, fontSize = 12.sp,
                )
            }
            Switch(
                checked = navVoice,
                onCheckedChange = { navVoice = it; prefs.navVoice = it },
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        Text("Scheda della live senza novità: togli dopo", color = JarvisColors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
        for (sec in GlassesPrefs.LENS_CONTENT_CHOICES_S) {
            Choice(
                selected = lensContentS == sec,
                title = "$sec secondi" + if (sec == GlassesPrefs.DEFAULT_LENS_CONTENT_S) " (consigliato)" else "",
                subtitle = "",
                onSelect = { lensContentS = sec; prefs.lensContentS = sec },
            )
        }

        SectionTitle("Posizione del telefono")
        PhoneLocationCard(resumeTick, withSwitch = true)

        SectionTitle("Navigazione")
        Hint("Navigazione Google sulla lente (prova N0): termini, preferiti, avvio reale o simulato, log.")
        OutlinedButton(onClick = { ctx.startActivity(NavDebugActivity.intent(ctx)) }) { Text("Apri la navigazione") }

        BatteryOptimizationCard(resumeTick)

        RemoteSettingsSection(resumeTick)

        SectionTitle("Spegnimento della lente")
        Hint(
            "La lente degli occhiali non si spegne da sola finché Jarvis la usa, e consuma batteria: la spegne " +
                "Jarvis quando non c'è niente di nuovo da mostrare (la sessione si chiude e gli occhiali tornano a " +
                "Meta AI) e la riaccende alla novità successiva. Nella live è una novità solo una frase nuova."
        )
        Text("Risposta visibile a fine turno", color = JarvisColors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
        for (sec in LensAutoOff.AFTER_TURN_CHOICES_S) {
            Choice(
                selected = afterTurnS == sec,
                title = "$sec secondi" + if (sec * 1_000L == LensAutoOff.DEFAULT_AFTER_TURN_MS) " (consigliato)" else "",
                subtitle = "",
                onSelect = { afterTurnS = sec; prefs.lensAfterTurnS = sec },
            )
        }
        Text("Turno o live senza novità: spegni dopo", color = JarvisColors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
        for (sec in LensAutoOff.QUIET_CHOICES_S) {
            Choice(
                selected = quietS == sec,
                title = "$sec secondi" + if (sec * 1_000L == LensAutoOff.DEFAULT_QUIET_MS) " (consigliato)" else "",
                subtitle = "",
                onSelect = { quietS = sec; prefs.lensQuietS = sec },
            )
        }

        SectionTitle("Sperimentale (prove della fase 0)", color = JarvisColors.gold)
        Hint("Valori di default finché le prove con gli occhiali veri non dicono come tararli.")
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Voce e microfono sugli occhiali (HFP)", color = JarvisColors.textPrimary, fontSize = 14.sp)
                Text(
                    "Acceso (consigliato, provato nella fase 0) = la live usa il Bluetooth \"Chiamate\" degli occhiali; se " +
                        "non è collegato usa il vivavoce del telefono, e se Android toglie la rotta Jarvis la rifà. " +
                        "Spento = vivavoce del telefono, forzato anche con \"Chiamate\" attivo.",
                    color = JarvisColors.textMuted, fontSize = 12.sp,
                )
            }
            Switch(checked = hfp, onCheckedChange = { hfp = it; prefs.hfpRoute = it; RemoteControl.refreshState() }, modifier = Modifier.padding(start = 12.dp))
        }

        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(onClick = onClose, colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan)) { Text("Chiudi") }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (confirmUnregister) {
        AlertDialog(
            onDismissRequest = { confirmUnregister = false },
            title = { Text("Annullare la registrazione?") },
            text = { Text("Jarvis non potrà più usare gli occhiali finché non rifai la registrazione (passo 3 della configurazione).") },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnregister = false
                    GlassesLink.closeFromLens()
                    activity?.let { GlassesSdk.startUnregistration(it) }
                    prefs.onboardingDone = false
                }) { Text("Annulla registrazione") }
            },
            dismissButton = { TextButton(onClick = { confirmUnregister = false }) { Text("Indietro") } },
        )
    }
}

@Composable
private fun Choice(selected: Boolean, title: String, subtitle: String, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Column(Modifier.padding(start = 4.dp)) {
            Text(title, color = JarvisColors.textPrimary, fontSize = 14.sp)
            if (subtitle.isNotEmpty()) Text(subtitle, color = JarvisColors.textMuted, fontSize = 12.sp)
        }
    }
}

/**
 * Permesso fotocamera degli occhiali in Meta AI: senza, la live parte senza `video` e Gemini non
 * può "guardare" (LED mai acceso). Riletto a ogni ritorno sulla schermata; il tasto apre Meta AI.
 */
@Composable
private fun CameraPermissionCard(resumeTick: Int, registered: Boolean, cameraOn: Boolean) {
    val cam = GlassesLink.camera
    val permission by cam.permissionState.collectAsState()
    var camError by remember { mutableStateOf<String?>(null) }
    var answers by remember { mutableStateOf(0) }
    val launcher = rememberLauncherForActivityResult(GlassesSdk.cameraPermissionContract()) { r ->
        camError = r.error
        cam.notePermission(r.permission)
        answers++
    }
    // Riletto dal DAT anche dopo la risposta di Meta AI: è lo stesso valore che decide l'offer
    LaunchedEffect(resumeTick, registered, answers) { if (registered) cam.refreshPermission() }
    val reason = CameraFrames.unavailableReason(cameraOn, if (registered) Registration.REGISTERED else Registration.UNKNOWN, permission)
    CheckCard(
        state = when {
            reason == null -> CheckState.OK
            permission == CameraPermission.DENIED || camError != null || !registered -> CheckState.KO
            else -> CheckState.UNKNOWN
        },
        title = "Permesso fotocamera in Meta AI: " + when (permission) {
            CameraPermission.GRANTED -> "concesso"
            CameraPermission.DENIED -> "negato"
            CameraPermission.UNKNOWN -> "non letto"
        },
        detail = (camError?.let { "$it\n" } ?: "") + if (reason == null) {
            "La live dichiara la fotocamera all'hub (video): Gemini può guardare."
        } else {
            "La live parte senza fotocamera: $reason. Con \"Consenti sempre\" in Meta AI Gemini può guardare " +
                "(serve anche l'hub con i fotogrammi dai device)."
        },
    ) {
        if (permission != CameraPermission.GRANTED) {
            OutlinedButton(onClick = { launcher.launch(Unit) }, enabled = registered) { Text("Concedi in Meta AI") }
        }
    }
}

/**
 * Ottimizzazione della batteria di Android (DESIGN-fase3-4.md, 6.3): con l'app esclusa i comandi
 * del telecomando, l'orologio e i contenuti di Hermes arrivano anche dopo ore a riposo. Accanto,
 * il richiamo ad "App mai in sospensione" di Samsung.
 */
@SuppressLint("BatteryLife")
@Composable
private fun BatteryOptimizationCard(resumeTick: Int) {
    val ctx = LocalContext.current
    val ignoring = remember(resumeTick) {
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
    }
    SectionTitle("Batteria")
    CheckCard(
        state = if (ignoring) CheckState.OK else CheckState.UNKNOWN,
        title = "Ottimizzazione batteria: " + if (ignoring) "Jarvis esclusa" else "Jarvis ottimizzata",
        detail = "Esclusa, Android non rimanda i comandi degli occhiali, dell'orologio e i contenuti di Hermes quando " +
            "il telefono resta a lungo a riposo. Su Samsung aggiungi Jarvis anche ad \"App mai in sospensione\" " +
            "(Impostazioni, Assistenza dispositivo, Batteria, Limiti di utilizzo in background). Costi: la fotocamera " +
            "pronta consuma circa 1% al minuto della batteria degli occhiali; FCM a riposo non consuma.",
    ) {
        if (!ignoring) {
            OutlinedButton(onClick = {
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                    )
                }.onFailure {
                    runCatching { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }) { Text("Escludi Jarvis") }
        }
    }
}
