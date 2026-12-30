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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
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
import com.jarvis.voice.mobile.glasses.remote.RemoteControl
import com.jarvis.voice.mobile.glasses.remote.RemoteDevSection
import com.jarvis.voice.mobile.glasses.remote.RemoteSettingsSection
import com.jarvis.voice.mobile.glasses.remote.rememberRemoteForm
import com.jarvis.voice.mobile.glasses.remote.remoteSummary
import com.jarvis.voice.mobile.ui.ChoiceRow
import com.jarvis.voice.mobile.ui.CollapsibleGroup
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.SettingsPage
import com.jarvis.voice.mobile.ui.SwitchRow

/**
 * Impostazioni degli occhiali (DESIGN-ux-app.md 5.8): gruppi chiusi con un riassunto, aperto solo
 * Stato. Quello che serve solo alle prove sta in fondo, nell'area [DevGroup]. Ogni scelta vale subito.
 */
@Composable
fun GlassesSettingsScreen(resumeTick: Int, onWizard: () -> Unit, onClose: () -> Unit) {
    val prefs = GlassesLink.prefs
    var tileMode by remember { mutableStateOf(prefs.tileMode) }
    var voiceMode by remember { mutableStateOf(prefs.voiceLaunchMode) }
    var controls by remember { mutableStateOf(prefs.glassesControls) }
    var cameraOn by remember { mutableStateOf(prefs.cameraEnabled) }
    var lensFromJarvis by remember { mutableStateOf(prefs.lensFromJarvis) }
    var home by remember { mutableStateOf(prefs.home) }
    // Tenuto qui: chiudere il gruppo non perde quello che si sta scrivendo né interrompe una richiesta
    val remote = rememberRemoteForm(resumeTick)

    SettingsPage("Impostazioni occhiali", onBack = onClose) {
        CollapsibleGroup("Stato", initiallyOpen = true) { StatusGroup(onWizard) }

        CollapsibleGroup(
            "Avvio",
            summary = "Pulsante rapido: ${tileMode.label()}. Hey Meta: ${voiceMode.label()}",
        ) {
            StartGroup(
                home, tileMode, { tileMode = it; prefs.tileMode = it },
                voiceMode, { voiceMode = it; prefs.voiceLaunchMode = it },
            )
        }

        CollapsibleGroup(
            "Gesti e fotocamera",
            summary = "Gesti ${onOff(controls, "accesi", "spenti")}, fotocamera ${onOff(cameraOn, "accesa", "spenta")}",
        ) {
            ControlsGroup(
                resumeTick,
                controls, { controls = it; GlassesLink.setGlassesControls(it) },
                cameraOn, { on ->
                    cameraOn = on
                    prefs.cameraEnabled = on
                    if (!on) GlassesLink.camera.stop()
                },
            )
        }

        CollapsibleGroup(
            "Lente",
            summary = "Casa ${onOff(home, "accesa", "spenta")}, contenuti ${onOff(lensFromJarvis, "accesi", "spenti")}",
        ) {
            SwitchRow(
                title = "Casa sugli occhiali",
                subtitle = "Il menu della casa sulla lente: luci, scenari e letture. Si apre con uno swipe a destra nella live " +
                    "o sulla mappa, dal telecomando, dal pulsante rapido, dalla notifica o dalle impostazioni di Jarvis. Swipe su e giù scorre, " +
                    "pinch sceglie, a sinistra si torna indietro e dal menu principale chiede se chiudere. Spento: spariscono ingressi e swipe.",
                checked = home,
                onChange = { home = it; GlassesLink.setHome(it); tileMode = prefs.tileMode },
            )
            LensGroup(lensFromJarvis) { lensFromJarvis = it; prefs.lensFromJarvis = it }
        }

        CollapsibleGroup("Telecomando", summary = remoteSummary()) { RemoteSettingsSection(resumeTick, remote) }

        CollapsibleGroup("Telefono", summary = "Posizione per Jarvis, batteria") {
            PhoneLocationCard(resumeTick, withSwitch = true)
            BatteryOptimizationCard(resumeTick)
        }

        DevGroup("glasses") { GlassesDevSection(resumeTick) }
    }
}

private fun onOff(on: Boolean, yes: String, no: String) = if (on) yes else no

private fun GlassesLink.Mode.label() = when (this) {
    GlassesLink.Mode.LIVE -> "Live"
    GlassesLink.Mode.TURN -> "Parla"
    GlassesLink.Mode.HOME -> "Casa"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusGroup(onWizard: () -> Unit) {
    val activity = LocalContext.current as? Activity
    val prefs = GlassesLink.prefs
    val registration by GlassesSdk.registration.collectAsState()
    val devices by GlassesSdk.devices.collectAsState()
    val lens by GlassesLink.session.status.collectAsState()
    val lensError by GlassesLink.session.error.collectAsState()
    var confirmUnregister by remember { mutableStateOf(false) }
    var confirmRestart by remember { mutableStateOf(false) }
    val registered = registration == Registration.REGISTERED
    val g = devices.values.firstOrNull()
    CheckCard(
        state = if (registered) CheckState.OK else CheckState.KO,
        title = if (registered) "Occhiali registrati" else "Registrazione: ${registration.label()}",
        detail = (g?.let {
            "${it.name.ifEmpty { it.model }}: ${it.link.label()}, batteria ${it.batteryPct}%, " +
                "versione ${it.firmware.ifEmpty { "sconosciuta" }}"
        } ?: "Non vedo nessun occhiale.") +
            "\nLente: " + when (lens) {
                GlassesSession.Status.READY -> "accesa"
                GlassesSession.Status.LENS_OFF -> "spenta, si riaccende con una novità"
                GlassesSession.Status.FAILED -> lensError ?: "non disponibile"
                GlassesSession.Status.PAUSED -> "in pausa"
                GlassesSession.Status.RECONNECTING -> "riaggancio in corso"
                GlassesSession.Status.WAITING_DEVICE -> "aspetto che gli occhiali si colleghino"
                GlassesSession.Status.OPENING -> "in apertura"
                GlassesSession.Status.CLOSED -> "chiusa, si apre a ogni richiesta"
            },
    ) {
        // A cose fatte la configurazione guidata è già nella schermata di prima
        if (!registered) OutlinedButton(onClick = onWizard) { Text("Configurazione guidata") }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { confirmRestart = true }) { Text("Rifai la configurazione") }
        if (registered) TextButton(onClick = { confirmUnregister = true }) { Text("Annulla registrazione", color = JarvisColors.textMuted) }
    }

    if (confirmRestart) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            title = { Text("Rifare la configurazione?") },
            text = { Text("Si riparte dal primo passo e le conferme date finora si cancellano. La registrazione in Meta AI resta.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRestart = false
                    prefs.resetOnboarding()
                    onWizard()
                }) { Text("Rifai da capo") }
            },
            dismissButton = { TextButton(onClick = { confirmRestart = false }) { Text("Indietro") } },
        )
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
private fun StartGroup(
    home: Boolean, tileMode: GlassesLink.Mode, onTileMode: (GlassesLink.Mode) -> Unit,
    voiceMode: GlassesLink.Mode, onVoiceMode: (GlassesLink.Mode) -> Unit,
) {
    GroupLabel("Pulsante rapido \"Jarvis occhiali\"")
    Hint(
        "Cosa fa nelle Impostazioni rapide di Android. Se Jarvis sta già ascoltando o parlando, lo ferma" +
            (if (home) " (Casa invece si apre sopra)." else ".")
    )
    for (m in GlassesLink.Mode.values()) {
        if (m == GlassesLink.Mode.HOME && !home) continue
        ChoiceRow(
            title = m.label(),
            subtitle = when (m) {
                GlassesLink.Mode.LIVE -> "Conversazione continua; se Jarvis non può aprirla, una domanda sola"
                GlassesLink.Mode.TURN -> "Una domanda sola, come il tocco sul volto"
                GlassesLink.Mode.HOME -> "Il menu della casa sulla lente, senza microfono"
            },
            selected = tileMode == m,
            onSelect = { onTileMode(m) },
        )
    }

    GroupLabel("\"Hey Meta, apri Jarvis\"")
    Hint(
        "Cosa parte quando lo dici (in inglese \"Hey Meta, open Jarvis\"), anche a telefono bloccato. Con Jarvis già " +
            "in ascolto non cambia niente. Serve l'interruttore \"Launch with Hey Meta\" in Meta AI (Connessioni app, " +
            "Jarvis). Se Jarvis non parte da solo, accendi \"Mostra sopra altre app\" (qui sotto, in Telecomando) o " +
            "tocca la notifica \"premi Live\"."
    )
    for (m in GlassesLink.VOICE_MODES) {
        ChoiceRow(
            title = m.label(),
            subtitle = if (m == GlassesLink.Mode.LIVE) "Conversazione continua, con la fotocamera pronta" else "Una domanda sola",
            selected = voiceMode == m,
            onSelect = { onVoiceMode(m) },
        )
    }
    val channel by GlassesVoice.state.collectAsState()
    Hint(
        when (channel) {
            VoiceChannelState.OFF -> "Adesso non funziona: manca il permesso \"Dispositivi nelle vicinanze\"."
            VoiceChannelState.WAITING_REGISTRATION -> "Adesso non funziona: prima registra Jarvis in Meta AI."
            VoiceChannelState.STARTING, VoiceChannelState.REOPENING -> "Quasi pronto..."
            VoiceChannelState.LISTENING -> "Pronto: puoi dirlo quando vuoi."
            VoiceChannelState.NO_DEVICE -> "Occhiali non collegati."
        }
    )
}

@Composable
private fun ControlsGroup(
    resumeTick: Int,
    controls: Boolean, onControls: (Boolean) -> Unit,
    cameraOn: Boolean, onCamera: (Boolean) -> Unit,
) {
    val registration by GlassesSdk.registration.collectAsState()
    val inputs by GlassesLink.session.inputs.collectAsState()
    val cameraWarm by GlassesLink.camera.warm.collectAsState()
    var cameraReady by remember { mutableStateOf(GlassesLink.prefs.cameraReadyInLive) }

    SwitchRow(
        title = "Usa i comandi degli occhiali",
        subtitle = "Valgono con la lente di Jarvis accesa. Un tocco sul touchpad, o un pinch: fa l'azione mostrata " +
            "(nella live spegne o riaccende il microfono). Doppio tocco: chiude. Swipe: pagine del testo lungo. " +
            "Tasto della fotocamera: guarda. Il tocco prolungato apre Meta AI e non chiude Jarvis.\n" +
            when (inputs) {
                InputsStatus.ACTIVE -> "Adesso sono attivi."
                InputsStatus.ACTIVATING -> "Si stanno attivando."
                InputsStatus.FAILED -> "Adesso non sono disponibili."
                InputsStatus.OFF -> if (controls) "Si attivano con la lente." else "Sono spenti."
            },
        checked = controls,
        onChange = onControls,
    )
    SwitchRow(
        title = "Jarvis può guardare",
        subtitle = "Nella live può chiedere una foto agli occhiali (\"cosa vedi?\"): la fotocamera si apre solo allora, " +
            "con il LED acceso, e si chiude 45 secondi dopo l'ultima foto." +
            if (cameraWarm) "\nFotocamera accesa adesso." else "",
        checked = cameraOn,
        onChange = onCamera,
    )
    SwitchRow(
        title = "Fotocamera pronta durante la live",
        subtitle = "\"Cosa vedi?\" risponde subito, ma il LED resta acceso e la batteria degli occhiali scende di circa " +
            "1% al minuto. Si spegne col microfono spento, col caldo, con la batteria bassa o a occhiali chiusi.",
        checked = cameraReady,
        enabled = cameraOn,
        onChange = { cameraReady = it; GlassesLink.setCameraReadyInLive(it) },
    )
    CameraPermissionCard(resumeTick, registration == Registration.REGISTERED, cameraOn)
}

@Composable
private fun LensGroup(lensFromJarvis: Boolean, onLensFromJarvis: (Boolean) -> Unit) {
    val prefs = GlassesLink.prefs
    var contentS by remember { mutableStateOf(prefs.lensContentS) }
    var afterTurnS by remember { mutableStateOf(prefs.lensAfterTurnS) }
    var quietS by remember { mutableStateOf(prefs.lensQuietS) }
    SwitchRow(
        title = "Contenuti di Jarvis sulla lente",
        subtitle = "Nella live Jarvis può mostrare schede e liste da leggere (ricette, indirizzi, numeri) e farti " +
            "scegliere una voce con un tocco; può mandarti un contenuto anche fuori dalla live. Spento: lo dice a voce.",
        checked = lensFromJarvis,
        onChange = onLensFromJarvis,
    )
    SecondsChoice("Le schede restano", GlassesPrefs.LENS_CONTENT_CHOICES_S, contentS, GlassesPrefs.DEFAULT_LENS_CONTENT_S) {
        contentS = it; prefs.lensContentS = it
    }
    GroupLabel("Quando si spegne")
    Hint(
        "La lente consuma batteria: Jarvis la spegne quando non c'è niente di nuovo da mostrare e la riaccende alla " +
            "novità dopo. Nella live è una novità solo una frase nuova."
    )
    SecondsChoice(
        "La risposta resta", LensAutoOff.AFTER_TURN_CHOICES_S, afterTurnS, (LensAutoOff.DEFAULT_AFTER_TURN_MS / 1_000).toInt(),
    ) { afterTurnS = it; prefs.lensAfterTurnS = it }
    SecondsChoice(
        "Senza novità si spegne dopo", LensAutoOff.QUIET_CHOICES_S, quietS, (LensAutoOff.DEFAULT_QUIET_MS / 1_000).toInt(),
    ) { quietS = it; prefs.lensQuietS = it }
}

@Composable
private fun SecondsChoice(title: String, choices: List<Int>, value: Int, recommended: Int, onSelect: (Int) -> Unit) {
    GroupLabel(title)
    for (sec in choices) {
        ChoiceRow(
            title = "$sec secondi" + if (sec == recommended) " (consigliato)" else "",
            selected = value == sec,
            onSelect = { onSelect(sec) },
        )
    }
}

/**
 * Area Sviluppo degli occhiali: stato tecnico, `device_id`, voce e microfono HFP, Firebase. Con
 * [DevOptions.ENABLED] a false non viene mai chiamata.
 */
@Composable
private fun ColumnScope.GlassesDevSection(resumeTick: Int) {
    val prefs = GlassesLink.prefs
    val config = JarvisRuntime.config
    val registration by GlassesSdk.registration.collectAsState()
    val lens by GlassesLink.session.status.collectAsState()
    val lensError by GlassesLink.session.error.collectAsState()
    val inputs by GlassesLink.session.inputs.collectAsState()
    val inputsError by GlassesLink.session.inputsError.collectAsState()
    val channel by GlassesVoice.state.collectAsState()
    val channelError by GlassesVoice.lastError.collectAsState()
    val voiceLast by HeyMeta.last.collectAsState()
    var glassesId by remember(resumeTick) { mutableStateOf(config.glassesDeviceId) }
    var idSaved by remember { mutableStateOf(false) }
    var hfp by remember { mutableStateOf(prefs.hfpRoute) }
    var homeProva by remember { mutableStateOf(prefs.homeProva) }
    var quickCommands by remember { mutableStateOf(prefs.quickCommands) }
    var restored by remember { mutableStateOf(false) }

    GroupLabel("Stato tecnico")
    Hint(
        "Registrazione DAT: $registration\n" +
            "Sessione lente: $lens" + (lensError?.let { " ($it)" } ?: "") + "\n" +
            "Comandi (Inputs): $inputs" + (inputsError?.let { " ($it)" } ?: "") + "\n" +
            "Canale Hey Meta: $channel" + (channelError?.let { "\nUltimo errore del canale: $it" } ?: "") +
            (voiceLast?.let {
                "\nUltimo avvio a voce: " +
                    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ITALY).format(java.util.Date(it.at)) +
                    ", " + it.text
            } ?: "")
    )
    RemoteDevSection()

    GroupLabel("device_id degli occhiali")
    OutlinedTextField(
        value = glassesId,
        onValueChange = { glassesId = it.uppercase(); idSaved = false },
        label = { Text("device_id occhiali") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
    Hint(
        "Un dispositivo a sé per l'orchestrator, come il watch (tipo AndroidPhone, nessuna modifica lato " +
            "server). Nel pannello imposta forced_user_id e la casa. Il cambio vale dal prossimo avvio dell'app." +
            if (idSaved) "\nSalvato." else ""
    )
    OutlinedButton(onClick = {
        if (glassesId.isNotBlank()) config.glassesDeviceId = glassesId
        glassesId = config.glassesDeviceId
        idSaved = true
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Salva device_id") }

    Spacer(Modifier.height(8.dp))
    SwitchRow(
        title = "Voce e microfono sugli occhiali (HFP)",
        subtitle = "Acceso (consigliato, provato nella fase 0) = la live usa il Bluetooth \"Chiamate\" degli occhiali; se " +
            "non è collegato usa il vivavoce del telefono, e se Android toglie la rotta Jarvis la rifà. " +
            "Spento = vivavoce del telefono, forzato anche con \"Chiamate\" attivo.",
        checked = hfp,
        onChange = { hfp = it; restored = false; prefs.hfpRoute = it; RemoteControl.refreshState() },
    )
    SwitchRow(
        title = "Casa di prova",
        subtitle = "Il menu Casa sulla lente con due case inventate: stessi gesti e stessi ingressi, nessuna rete e nessun " +
            "comando vero. Ogni titolo comincia con PROVA. Dal menu principale, a sinistra chiede se chiudere: pinch chiude, " +
            "ancora a sinistra va su Annulla. Spenta (consigliato) = la casa vera.",
        checked = homeProva,
        onChange = { homeProva = it; restored = false; GlassesLink.setHomeProva(it) },
    )
    SwitchRow(
        title = "Comandi veloci prima della live",
        subtitle = "Dopo l'avvio della live Jarvis ascolta la prima frase: se è un comando per la casa lo esegue e " +
            "chiude, altrimenti (o se non dici niente) apre la live. Serve la parte server; senza, la live parte come " +
            "sempre. Spenta (consigliato).",
        checked = quickCommands,
        onChange = { quickCommands = it; restored = false; prefs.quickCommands = it },
    )
    ExportLogButton()
    Hint("Gesti e tempi del menu Casa, navigazione e lente dell'ultimo uso, senza nomi, indirizzi né coordinate.")

    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = {
        hfp = true
        prefs.hfpRoute = true
        homeProva = false
        GlassesLink.setHomeProva(false)
        quickCommands = false
        prefs.quickCommands = false
        RemoteControl.refreshState()
        restored = true
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Ripristina i valori consigliati") }
    Hint(
        if (restored) "Fatto: HFP acceso, Casa di prova e comandi veloci spenti. Il device_id resta com'è."
        else "HFP acceso, Casa di prova e comandi veloci spenti; il device_id non si tocca."
    )
}

/**
 * Permesso fotocamera degli occhiali in Meta AI: senza, la live parte senza `video` e Jarvis non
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
            "Nella live chiedi \"cosa vedi?\" e Jarvis guarda."
        } else {
            "Per ora Jarvis non può guardare: " + when {
                !cameraOn -> "\"Jarvis può guardare\" è spento qui sopra."
                !registered -> "prima registra Jarvis in Meta AI (configurazione guidata)."
                else -> "in Meta AI scegli \"Consenti sempre\"."
            }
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
    CheckCard(
        state = if (ignoring) CheckState.OK else CheckState.UNKNOWN,
        title = "Ottimizzazione batteria: " + if (ignoring) "Jarvis esclusa" else "Jarvis ottimizzata",
        detail = "Esclusa, Android non rimanda i comandi degli occhiali, dell'orologio e quello che Jarvis ti manda quando " +
            "il telefono resta a lungo a riposo. Su Samsung aggiungi Jarvis anche ad \"App mai in sospensione\" " +
            "(Impostazioni, Assistenza dispositivo, Batteria, Limiti di utilizzo in background). Costi: la fotocamera " +
            "pronta consuma circa 1% al minuto della batteria degli occhiali; a riposo Jarvis non consuma.",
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
