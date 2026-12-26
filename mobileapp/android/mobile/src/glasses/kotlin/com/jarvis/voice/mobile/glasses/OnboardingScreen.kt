package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.glasses.CameraPermission
import com.jarvis.voice.glasses.ConnectRetry
import com.jarvis.voice.glasses.GlassesInfo
import com.jarvis.voice.glasses.GlassesLinkState
import com.jarvis.voice.glasses.GlassesRequirements
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.LensAutoOff
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.service.JarvisForegroundService
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.SettingsPage
import kotlinx.coroutines.launch

private val STEP_TITLES = listOf(
    "Prerequisiti",
    "Permessi",
    "Registrazione con Meta",
    "Prova la lente",
    "Riepilogo",
)

/** Passi della configurazione guidata. */
internal val WIZARD_STEPS = STEP_TITLES.size

/**
 * Configurazione guidata degli occhiali, in cinque passi. Ogni controllo mostra OK/KO (o "?" se
 * va verificato a mano), spiega in parole semplici cosa fare e ha il suo "Riprova". Si può
 * andare avanti anche con qualcosa di KO: il riepilogo dice cosa manca. Indietro (tasto di Android o
 * freccia) torna al passo prima; dal primo passo esce con [onBack].
 */
@Composable
fun OnboardingScreen(resumeTick: Int, onDone: () -> Unit, onBack: () -> Unit) {
    // Passo corrente nelle preferenze: il ritorno da Meta AI (registrazione, permesso fotocamera)
    // può trovare il processo ucciso, e il wizard deve riaprirsi dov'era.
    var step by remember { mutableIntStateOf(GlassesLink.prefs.onboardingStep.coerceIn(0, STEP_TITLES.lastIndex)) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    fun go(n: Int) {
        step = n
        GlassesLink.prefs.onboardingStep = n
        scope.launch { scroll.scrollTo(0) }   // ogni passo si legge dall'inizio
    }
    val back = { if (step > 0) go(step - 1) else onBack() }
    BackHandler { back() }
    SettingsPage("Configurazione guidata", onBack = back, scroll = scroll) {
        Text(
            "Passo ${step + 1} di ${STEP_TITLES.size}: ${STEP_TITLES[step]}",
            color = JarvisColors.cyanSoft, fontSize = 15.sp,
        )
        StepBar(step)
        when (step) {
            0 -> PrerequisitesStep(resumeTick)
            1 -> PermissionsStep(resumeTick)
            2 -> RegistrationStep()
            3 -> LensStep()
            else -> SummaryStep(resumeTick)
        }
        Spacer(Modifier.height(18.dp))
        val big = Modifier.heightIn(min = 48.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (step > 0) OutlinedButton(onClick = { go(step - 1) }, big) { Text("Indietro") } else Spacer(Modifier)
            if (step < STEP_TITLES.lastIndex) {
                Button(
                    onClick = { go(step + 1) },
                    modifier = big,
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
                ) { Text("Avanti") }
            } else {
                Button(
                    onClick = {
                        GlassesLink.prefs.onboardingDone = true
                        GlassesLink.prefs.onboardingStep = 0
                        onDone()
                    },
                    modifier = big,
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.green),
                ) { Text("Fine") }
            }
        }
    }
}

@Composable
private fun StepBar(step: Int) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (i in STEP_TITLES.indices) {
            Box(
                Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (i <= step) JarvisColors.cyan else JarvisColors.panelBorder),
            )
        }
    }
}

// ── 1. prerequisiti ──────────────────────────────────────────────────────────

@Composable
private fun PrerequisitesStep(resumeTick: Int) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    var recheck by remember { mutableIntStateOf(0) }
    var metaAi by remember { mutableStateOf<GlassesRequirements.MetaAi?>(null) }
    var bonded by remember { mutableStateOf<List<String>?>(null) }
    var hfp by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(resumeTick, recheck) {
        metaAi = GlassesRequirements.metaAi(ctx)
        bonded = GlassesChecks.bondedGlasses(ctx)
        hfp = GlassesChecks.hfpConnected(ctx)
    }
    val initialized by GlassesSdk.initialized.collectAsState()
    val devices by GlassesSdk.devices.collectAsState()
    val g = devices.values.firstOrNull()

    Hint(
        "Prima di collegare Jarvis servono alcune cose in Meta AI e nel Wearables Developer Center. " +
            "Quelle che posso controllare le controllo da solo; le altre confermale con \"Fatto\"."
    )

    // Meta AI installata e aggiornata
    val ai = metaAi
    CheckCard(
        state = when {
            ai == null -> CheckState.KO
            ai.ok -> CheckState.OK
            else -> CheckState.KO
        },
        title = "App Meta AI installata e aggiornata",
        detail = when {
            ai == null -> "Meta AI non è installata. Installala dal Play Store e accedi con il tuo account Meta."
            ai.ok -> "Meta AI ${ai.versionName} installata (serve la V${GlassesRequirements.META_AI_MIN_MAJOR} o successiva)."
            else -> "Meta AI ${ai.versionName}: serve la V${GlassesRequirements.META_AI_MIN_MAJOR} o successiva, " +
                "la richiede la Developer Mode. Aggiornala dal Play Store."
        },
    ) {
        OutlinedButton(onClick = { GlassesChecks.openMetaAiStore(ctx) }) { Text("Play Store") }
        if (ai != null) OutlinedButton(onClick = { GlassesChecks.openMetaAi(ctx) }) { Text("Apri Meta AI") }
        TextButton(onClick = { recheck++ }) { Text("Riprova") }
    }

    // Occhiali abbinati e funzionanti in Meta AI
    val b = bonded
    CheckCard(
        state = when {
            g != null || !b.isNullOrEmpty() -> CheckState.OK
            b == null -> CheckState.UNKNOWN
            else -> CheckState.KO
        },
        title = "Meta Ray-Ban Display abbinati e funzionanti in Meta AI",
        detail = when {
            g != null -> "Vedo ${g.name.ifEmpty { g.model }} (${g.link.label()})."
            !b.isNullOrEmpty() -> "Abbinati al telefono: ${b.joinToString()}. Controlla in Meta AI che rispondano (per esempio una foto)."
            b == null -> "Per controllarlo serve il permesso \"Dispositivi nelle vicinanze\" (passo 2). " +
                "Intanto verifica in Meta AI, Dispositivi, che gli occhiali risultino collegati."
            else -> "Nessun occhiale Meta tra i dispositivi Bluetooth abbinati. Abbinali dall'app Meta AI " +
                "(Dispositivi, aggiungi dispositivo) e controlla che lì funzionino."
        },
    ) {
        OutlinedButton(onClick = { GlassesChecks.openMetaAi(ctx) }) { Text("Apri Meta AI") }
        TextButton(onClick = { recheck++ }) { Text("Riprova") }
    }

    // Firmware 130 o successivo
    val where = "Lo leggi in Meta AI: Dispositivi, impostazioni degli occhiali, Generali, Informazioni, Versione."
    if (g != null && g.firmware.isNotEmpty()) {
        CheckCard(
            state = if (g.firmwareOk) CheckState.OK else CheckState.KO,
            title = "Firmware degli occhiali ${GlassesRequirements.FIRMWARE_MIN_MAJOR} o successivo",
            detail = if (g.firmwareOk) "Firmware ${g.firmware}." else
                "Firmware ${g.firmware}: serve il ${GlassesRequirements.FIRMWARE_MIN_MAJOR} o successivo. Aggiornalo da Meta AI. $where",
        ) {
            if (!g.firmwareOk && activity != null) {
                OutlinedButton(onClick = { GlassesSdk.openFirmwareUpdate(activity) }) { Text("Aggiorna firmware") }
            }
        }
    } else {
        ManualCheck(
            id = "firmware",
            title = "Firmware degli occhiali ${GlassesRequirements.FIRMWARE_MIN_MAJOR} o successivo",
            detail = "$where Deve iniziare con ${GlassesRequirements.FIRMWARE_MIN_MAJOR} o un numero più alto. " +
                "Dopo la registrazione (passo 3) lo controllo io.",
        ) {
            OutlinedButton(onClick = { GlassesChecks.openMetaAi(ctx) }) { Text("Apri Meta AI") }
        }
    }

    // Developer Center, verifica, account di test
    ManualCheck(
        id = "devcenter",
        title = "Account Wearables Developer Center, verifica e account di test",
        detail = "1) Crea l'account nel Wearables Developer Center (se sei collegato a developers.meta.com esci " +
            "prima: i link danno errore).\n" +
            "2) Team, Verification, \"Verify my identity\": documento d'identità e selfie, di solito pochi minuti. " +
            "Il nome dell'account deve coincidere con quello del documento.\n" +
            "3) Team, Members, Connect sulla tua riga: metti l'email del tuo account Meta personale " +
            "(quello di Meta AI), \"Get link\", e accetta il link da quell'account.",
    ) {
        OutlinedButton(onClick = { GlassesChecks.openUrl(ctx, GlassesChecks.DEVCENTER_URL) }) { Text("Developer Center") }
        OutlinedButton(onClick = { GlassesChecks.openUrl(ctx, GlassesChecks.VERIFICATION_URL) }) { Text("Guida alla verifica") }
    }

    // Developer Mode
    ManualCheck(
        id = "devmode",
        title = "Developer Mode attiva in Meta AI",
        detail = "In Meta AI: Impostazioni, Info app, tocca 5 volte il numero di versione. " +
            "Meta AI controlla la verifica dell'identità prima di attivarla.",
    ) {
        OutlinedButton(onClick = { GlassesChecks.openMetaAi(ctx) }) { Text("Apri Meta AI") }
    }

    // Componente DAT sugli occhiali
    val lowBattery = g != null && g.batteryPct in 0..9
    ManualCheck(
        id = "dat",
        title = "Componente per le app installato sugli occhiali",
        detail = "Nella pagina Developer Mode di Meta AI premi Install: occhiali indossati, Meta AI aperta, " +
            "batteria degli occhiali sopra il 10% (sotto fallisce). Dura 5-10 secondi." +
            (g?.let { "\nBatteria degli occhiali ora: ${it.batteryPct}%." } ?: ""),
        forceState = if (lowBattery) CheckState.KO else null,
    ) {
        if (initialized && activity != null) {
            OutlinedButton(onClick = { GlassesSdk.openGlassesAppUpdate(activity) }) { Text("Installa o aggiorna") }
        } else {
            OutlinedButton(onClick = { GlassesChecks.openMetaAi(ctx) }) { Text("Apri Meta AI") }
        }
    }

    // Profilo Bluetooth "Chiamate" (HFP)
    CheckCard(
        state = when (hfp) {
            true -> CheckState.OK
            false -> CheckState.KO
            null -> CheckState.UNKNOWN
        },
        title = "Bluetooth: \"Chiamate\" attivo per gli occhiali",
        detail = when (hfp) {
            true -> "Gli occhiali sono collegati anche per le chiamate."
            false -> "Gli occhiali non risultano collegati per le chiamate. Impostazioni Bluetooth, " +
                "rotella accanto agli occhiali, attiva \"Chiamate\". Serve per microfono e altoparlanti degli occhiali."
            null -> "Non riesco a verificarlo ora (Bluetooth spento o permesso mancante). Controlla a mano: " +
                "impostazioni Bluetooth, rotella accanto agli occhiali, \"Chiamate\" attivo."
        },
    ) {
        OutlinedButton(onClick = { GlassesChecks.openBluetoothSettings(ctx) }) { Text("Impostazioni Bluetooth") }
        TextButton(onClick = { recheck++ }) { Text("Riprova") }
    }

    CheckCard(
        state = CheckState.INFO,
        title = "Tailscale: lascialo acceso",
        detail = "Gli occhiali parlano col telefono solo via Bluetooth, quindi Tailscale può restare acceso come sempre. " +
            "Tieni l'exit node su None: con un exit node gli import di foto di Meta AI possono fallire.",
    )
    CheckCard(
        state = CheckState.INFO,
        title = "Una sola app registrata alla volta",
        detail = "In Developer Mode resta registrata una sola app di terze parti: registrare un'altra app " +
            "(per esempio un'app di prova) cancella la registrazione di Jarvis, e viceversa. " +
            "Se gli occhiali smettono di rispondere a Jarvis, rifai il passo 3.",
    )
}

/** Prerequisito confermabile solo a mano ("Fatto"), ricordato tra un avvio e l'altro. */
@Composable
private fun ManualCheck(
    id: String,
    title: String,
    detail: String,
    forceState: CheckState? = null,
    extra: @Composable () -> Unit = {},
) {
    val prefs = GlassesLink.prefs
    var done by remember { mutableStateOf(prefs.confirmed(id)) }
    CheckCard(forceState ?: if (done) CheckState.OK else CheckState.UNKNOWN, title, detail) {
        extra()
        if (done) {
            TextButton(onClick = { done = false; prefs.setConfirmed(id, false) }) { Text("Annulla conferma") }
        } else {
            Button(onClick = { done = true; prefs.setConfirmed(id, true) }) { Text("Fatto") }
        }
    }
}

// ── 2. permessi ──────────────────────────────────────────────────────────────

/** Dopo i permessi: DAT con il Bluetooth, foreground service con il microfono. */
private fun afterPermissions(ctx: Context) {
    GlassesLink.init(ctx)
    if (GlassesChecks.granted(ctx, Manifest.permission.RECORD_AUDIO)) JarvisForegroundService.start(ctx)
}

@Composable
private fun PermissionsStep(resumeTick: Int) {
    val ctx = LocalContext.current
    val perms = remember { GlassesChecks.androidPermissions() }
    var granted by remember { mutableStateOf(perms.associateWith { GlassesChecks.granted(ctx, it) }) }
    var asked by remember { mutableStateOf(false) }
    fun refresh() { granted = perms.associateWith { GlassesChecks.granted(ctx, it) } }
    LaunchedEffect(resumeTick) { refresh() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked = true
        refresh()
        afterPermissions(ctx)
    }

    Hint("Permessi Android che servono a Jarvis per gli occhiali.")
    Button(
        onClick = { launcher.launch(perms.filter { granted[it] != true }.toTypedArray()) },
        enabled = granted.values.any { !it },
        colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
    ) { Text("Concedi tutti") }

    for (p in perms) {
        val ok = granted[p] == true
        val (title, why) = when (p) {
            Manifest.permission.RECORD_AUDIO -> "Microfono" to "Per parlare con Jarvis (turni e sessione live)."
            Manifest.permission.BLUETOOTH_CONNECT -> "Dispositivi nelle vicinanze" to
                "Serve per parlare con gli occhiali: va concesso prima della registrazione."
            else -> "Notifiche" to "Per la notifica di Jarvis con i comandi \"Occhiali: parla\" e \"Occhiali: live\" " +
                "(anche dalla schermata di blocco), e per il telecomando (abbinamento, \"premi Parla\")."
        }
        CheckCard(
            state = if (ok) CheckState.OK else CheckState.KO,
            title = title,
            detail = if (ok) why else "$why " + if (asked) "Se Android non chiede più, concedilo dalle impostazioni dell'app." else "",
        ) {
            if (!ok) {
                OutlinedButton(onClick = { launcher.launch(arrayOf(p)) }) { Text("Concedi") }
                TextButton(onClick = { GlassesChecks.openAppSettings(ctx) }) { Text("Impostazioni app") }
            }
        }
    }

    // Notifiche sulla schermata di blocco con il contenuto (fase 0, T6b): senza, i pulsanti
    // "Occhiali: parla" e "Occhiali: live" e "tocca per parlare" non compaiono a telefono bloccato
    var lockRecheck by remember { mutableIntStateOf(0) }
    val lockHidden = remember(resumeTick, lockRecheck, granted) { GlassesChecks.lockScreenHidden(ctx) }
    ManualCheck(
        id = "lockscreen",
        title = "Notifiche di Jarvis sulla schermata di blocco, con il contenuto",
        detail = (lockHidden?.let { "$it\n" } ?: "") +
            "Serve per avviare Jarvis dal telefono bloccato: le azioni \"Occhiali: parla\" e \"Occhiali: live\" " +
            "e il pulsante \"Parla\" o \"Live\" della notifica \"premi Parla\" partono senza sbloccare (il tocco " +
            "sul testo della notifica può chiedere di sbloccare), ma solo se la schermata di blocco mostra " +
            "il contenuto delle notifiche. In One UI: Impostazioni, Notifiche, Notifiche schermata di blocco: " +
            "attive, stile \"Dettagli\" (non \"Solo icone\"), \"Mostra contenuto\" (o \"Nascondi contenuto\" spento) " +
            "e Jarvis tra le app che possono mostrarle. Poi, in Notifiche di Jarvis, \"Jarvis e occhiali\" con la " +
            "schermata di blocco su \"Mostra contenuto\". Prova: blocca il telefono, riaccendi lo schermo senza " +
            "sbloccare e controlla che la notifica di Jarvis abbia i pulsanti.",
        forceState = if (lockHidden != null) CheckState.KO else null,
    ) {
        OutlinedButton(onClick = { GlassesChecks.openLockScreenNotificationSettings(ctx) }) { Text("Notifiche schermata di blocco") }
        OutlinedButton(onClick = { GlassesChecks.openAppNotificationSettings(ctx) }) { Text("Notifiche di Jarvis") }
        TextButton(onClick = { lockRecheck++ }) { Text("Riprova") }
    }

    // Telecomando degli occhiali (Web App): un comando FCM apre Jarvis per un attimo solo con
    // "Mostra sopra altre app"; senza, ogni comando chiede di toccare una notifica
    val overlay = remember(resumeTick) { Settings.canDrawOverlays(ctx) }
    CheckCard(
        state = if (overlay) CheckState.OK else CheckState.UNKNOWN,
        title = "Mostra sopra altre app (telecomando), facoltativo",
        detail = "Serve al telecomando degli occhiali: con il telefono bloccato in tasca Jarvis si apre per un attimo " +
            "(schermo nero) e il microfono parte da solo. Senza, ogni comando chiede di toccare una notifica sul telefono." +
            if (overlay) "" else " Si concede in una schermata di sistema: Jarvis, Consentito, poi torna qui. Se " +
                "l'interruttore è grigio (\"Impostazione con limitazioni\", APK installato fuori dal Play Store): " +
                "Impostazioni, App, Jarvis, menu ⋮ in alto a destra, \"Consenti impostazioni con limitazioni\", poi di nuovo qui.",
    ) {
        if (!overlay) {
            OutlinedButton(onClick = {
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure { GlassesChecks.openAppSettings(ctx) }
            }) { Text("Apri \"Mostra sopra altre app\"") }
        }
    }

    // Posizione del telefono per Jarvis (14/12): accesa di default, il permesso si chiede qui
    PhoneLocationCard(resumeTick, withSwitch = false)

    // Fotocamera degli occhiali: si concede dentro Meta AI, dopo la registrazione
    val registration by GlassesSdk.registration.collectAsState()
    val registered = registration == Registration.REGISTERED
    var cam by remember { mutableStateOf(CameraPermission.UNKNOWN) }
    var camError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(resumeTick, registered) {
        // Letto attraverso la fotocamera di GlassesLink: lo stesso valore decide `video` nell'offer
        cam = if (registered) GlassesLink.camera.refreshPermission() else CameraPermission.UNKNOWN
    }
    val camLauncher = rememberLauncherForActivityResult(GlassesSdk.cameraPermissionContract()) { r ->
        camError = r.error
        // Errore (Meta AI assente, occhiali non collegati...): resta l'ultimo stato letto dal DAT
        if (r.error == null) cam = r.permission
        GlassesLink.camera.notePermission(r.permission)
    }
    CheckCard(
        state = when {
            !registered -> CheckState.UNKNOWN
            cam == CameraPermission.GRANTED -> CheckState.OK
            cam == CameraPermission.DENIED || camError != null -> CheckState.KO
            else -> CheckState.UNKNOWN
        },
        title = "Fotocamera degli occhiali (in Meta AI), facoltativa",
        detail = if (!registered) {
            "Si concede dentro Meta AI dopo la registrazione (passo 3): torna qui dopo. " +
                "Serve a \"guarda\": nella live Jarvis può chiedere una foto agli occhiali."
        } else {
            (camError?.let { "$it\n" } ?: "") +
                "Si apre Meta AI: scegli \"Consenti sempre\" (o \"Consenti una volta\") e torna qui. " +
                "Serve a \"guarda\": nella live Jarvis può chiedere una foto agli occhiali."
        },
    ) {
        OutlinedButton(onClick = { camLauncher.launch(Unit) }, enabled = registered) { Text("Concedi in Meta AI") }
    }
}

// ── 3. registrazione ─────────────────────────────────────────────────────────

@Composable
private fun RegistrationStep() {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val initialized by GlassesSdk.initialized.collectAsState()
    val initError by GlassesSdk.initError.collectAsState()
    val registration by GlassesSdk.registration.collectAsState()
    val regError by GlassesSdk.registrationError.collectAsState()
    val devices by GlassesSdk.devices.collectAsState()
    val registered = registration == Registration.REGISTERED

    if (!initialized) {
        CheckCard(
            state = CheckState.KO,
            title = "Collegamento con gli occhiali non avviato",
            detail = initError ?: "Concedi \"Dispositivi nelle vicinanze\" al passo 2, poi riprova.",
        ) {
            OutlinedButton(onClick = { GlassesLink.init(ctx) }) { Text("Riprova") }
        }
    }

    CheckCard(
        state = when {
            registered -> CheckState.OK
            regError != null -> CheckState.KO
            else -> CheckState.UNKNOWN
        },
        title = "Jarvis registrata in Meta AI: ${registration.label()}",
        detail = when {
            registered -> "Fatto. Se registri un'altra app in Developer Mode questa registrazione si perde: rifai questo passo."
            regError != null -> "$regError\nControlla i prerequisiti del passo 1 e riprova."
            registration == Registration.UNAVAILABLE ->
                "Meta AI non è pronta per registrare app (installata, aggiornata, Developer Mode attiva?)."
            else -> "Tocca \"Registra Jarvis\": si apre Meta AI, conferma e torna qui (di solito ci torna da sola)."
        },
    ) {
        if (!registered) {
            Button(
                onClick = { activity?.let { GlassesSdk.startRegistration(it) } },
                enabled = initialized && registration != Registration.REGISTERING,
                colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
            ) { Text(if (regError != null) "Riprova" else "Registra Jarvis") }
        } else {
            TextButton(onClick = { activity?.let { GlassesSdk.startUnregistration(it) } }) { Text("Annulla registrazione") }
        }
    }

    if (registered && devices.isEmpty()) {
        CheckCard(
            state = CheckState.UNKNOWN,
            title = "Occhiali",
            detail = "Registrata, ma non vedo ancora gli occhiali: accendili, indossali e controlla in Meta AI che siano collegati.",
        )
    }
    if (registered && devices.isNotEmpty() && !ConnectRetry.anyEligible(devices.values)) {
        val connecting = devices.values.any { it.link == GlassesLinkState.CONNECTING }
        CheckCard(
            state = CheckState.UNKNOWN,
            title = if (connecting) "Gli occhiali si stanno collegando..." else "Occhiali non collegati",
            detail = if (connecting) {
                "Subito dopo la registrazione il collegamento richiede circa mezzo secondo. La prova della lente " +
                    "(passo 4) aspetta da sola che finisca."
            } else {
                "Aprili, indossali e controlla in Meta AI che siano collegati: la lente aspetta che il collegamento sia pronto."
            },
        )
    }
    devices.values.forEach { GlassesCard(it, activity) }
}

@Composable
private fun GlassesCard(g: GlassesInfo, activity: Activity?) {
    val compatOk = g.compatibility == "COMPATIBLE"
    val yesNo = { v: Boolean? -> when (v) { true -> "sì"; false -> "no"; null -> "?" } }
    CheckCard(
        state = when {
            !g.firmwareOk || g.compatibility.endsWith("UPDATE_REQUIRED") -> CheckState.KO
            g.connected && compatOk -> CheckState.OK
            else -> CheckState.UNKNOWN
        },
        title = g.name.ifEmpty { g.model },
        detail = buildString {
            append("Modello: ${g.model}\n")
            append("Firmware: ${g.firmware.ifEmpty { "?" }}")
            if (!g.firmwareOk) append(" (serve ${GlassesRequirements.FIRMWARE_MIN_MAJOR} o successivo)")
            append("\nBatteria: ${g.batteryPct}%${if (g.charging) ", in carica" else ""}\n")
            append("Collegamento: ${g.link.label()}, indossati: ${yesNo(g.worn)}, aperti: ${yesNo(g.hingeOpen)}\n")
            append("Compatibilità: ${g.compatibility}")
            if (g.compatibility == "SDK_UPDATE_REQUIRED") append("\nServe una versione più nuova dell'app Jarvis.")
            if (!g.displayCapable) append("\nQuesti occhiali non hanno la lente: la card di stato non si vedrà.")
        },
    ) {
        if (activity != null && (!g.firmwareOk || g.compatibility == "DEVICE_UPDATE_REQUIRED")) {
            OutlinedButton(onClick = { GlassesSdk.openFirmwareUpdate(activity) }) { Text("Aggiorna firmware") }
        }
    }
}

// ── 4. prova della lente ─────────────────────────────────────────────────────

private enum class LensPhase { IDLE, SENDING, SENT, FAILED, CONFIRMED, NOT_SEEN }

@Composable
private fun LensStep() {
    val prefs = GlassesLink.prefs
    val registration by GlassesSdk.registration.collectAsState()
    val status by GlassesLink.session.status.collectAsState()
    val error by GlassesLink.session.error.collectAsState()
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(if (prefs.lensConfirmed) LensPhase.CONFIRMED else LensPhase.IDLE) }
    DisposableEffect(Unit) { onDispose { GlassesLink.endLensTest() } }
    val registered = registration == Registration.REGISTERED

    Hint(
        "Indossa gli occhiali e tocca \"Mostra sulla lente\": apro una sessione e mando una card di benvenuto. " +
            "Non toccare il touchpad durante la prova (un tocco chiude la card)."
    )
    CheckCard(
        state = when (phase) {
            LensPhase.CONFIRMED -> CheckState.OK
            LensPhase.FAILED, LensPhase.NOT_SEEN -> CheckState.KO
            else -> CheckState.UNKNOWN
        },
        title = "Prova la lente",
        detail = when (phase) {
            LensPhase.IDLE -> if (registered) "Pronto per la prova." else "Prima registra Jarvis (passo 3)."
            LensPhase.SENDING -> "Apro la sessione con gli occhiali... (stato: ${status.label()})"
            LensPhase.SENT -> "Card inviata: resta accesa ${LensAutoOff.TEST_CARD_MS / 1_000} secondi, poi spengo la lente. La vedi?"
            LensPhase.CONFIRMED -> "Perfetto: la lente funziona."
            LensPhase.FAILED -> (error ?: "La sessione non si è aperta.") + "\n" + LENS_TIPS
            LensPhase.NOT_SEEN -> "La card è partita ma non la vedi.\n$LENS_TIPS"
        },
    ) {
        if (phase == LensPhase.SENT) {
            Button(
                onClick = {
                    prefs.lensConfirmed = true
                    phase = LensPhase.CONFIRMED
                    GlassesLink.endLensTest()
                },
                colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.green),
            ) { Text("La vedo") }
            OutlinedButton(onClick = {
                prefs.lensConfirmed = false
                phase = LensPhase.NOT_SEEN
                GlassesLink.endLensTest()
            }) { Text("Non la vedo") }
        } else {
            Button(
                onClick = {
                    phase = LensPhase.SENDING
                    scope.launch { phase = if (GlassesLink.testLens()) LensPhase.SENT else LensPhase.FAILED }
                },
                enabled = registered && phase != LensPhase.SENDING,
                colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
            ) { Text(if (phase == LensPhase.IDLE) "Mostra sulla lente" else "Riprova") }
        }
    }
}

private val LENS_TIPS =
    "Cosa controllare: occhiali indossati e accesi; componente per le app installato (passo 1); firmware 130 o " +
        "successivo; nessun tocco sul touchpad durante la prova; nessuna altra app registrata in Developer Mode. " +
        "La card resta accesa ${LensAutoOff.TEST_CARD_MS / 1_000} secondi, poi Jarvis spegne la lente: se te la sei persa, riprova."

private fun GlassesSession.Status.label(): String = when (this) {
    GlassesSession.Status.CLOSED -> "chiusa"
    GlassesSession.Status.WAITING_DEVICE -> "aspetto che gli occhiali si colleghino"
    GlassesSession.Status.OPENING -> "in apertura"
    GlassesSession.Status.READY -> "pronta"
    GlassesSession.Status.LENS_OFF -> "spenta"
    GlassesSession.Status.PAUSED -> "in pausa"
    GlassesSession.Status.RECONNECTING -> "riaggancio"
    GlassesSession.Status.FAILED -> "non riuscita"
}

// ── 5. riepilogo ─────────────────────────────────────────────────────────────

@Composable
private fun SummaryStep(resumeTick: Int) {
    val ctx = LocalContext.current
    val prefs = GlassesLink.prefs
    val registration by GlassesSdk.registration.collectAsState()
    val attached by GlassesLink.attached.collectAsState()
    var metaAi by remember { mutableStateOf<GlassesRequirements.MetaAi?>(null) }
    var mic by remember { mutableStateOf(false) }
    var hfp by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(resumeTick) {
        metaAi = GlassesRequirements.metaAi(ctx)
        mic = GlassesChecks.granted(ctx, Manifest.permission.RECORD_AUDIO)
        hfp = GlassesChecks.hfpConnected(ctx)
    }
    fun st(ok: Boolean) = if (ok) CheckState.OK else CheckState.KO

    SectionTitle("Cosa funziona")
    CheckCard(st(metaAi?.ok == true), "Meta AI aggiornata", metaAi?.versionName ?: "non installata")
    CheckCard(st(registration == Registration.REGISTERED), "Jarvis registrata in Meta AI", registration.label())
    CheckCard(st(prefs.lensConfirmed), "Card sulla lente", if (prefs.lensConfirmed) "vista" else "non confermata (passo 4)")
    CheckCard(st(mic && attached), "Microfono e servizio di Jarvis", if (mic && attached) "attivi" else "concedi il microfono (passo 2) e riapri l'app")
    CheckCard(
        when (hfp) { true -> CheckState.OK; false -> CheckState.KO; null -> CheckState.UNKNOWN },
        "Bluetooth \"Chiamate\"",
        "Serve per microfono e altoparlanti degli occhiali.",
    )

    SectionTitle("Come si avvia Jarvis sugli occhiali")
    CheckCard(
        CheckState.INFO, "Dall'app",
        "Nella schermata principale, i pulsanti con gli occhiali: \"Live\" apre una conversazione continua; se Jarvis " +
            "non può aprirla parte una domanda sola, dove puoi dire \"avvia sessione live\". \"Parla\" fa una domanda sola.",
    )
    CheckCard(
        CheckState.INFO, "Dalla notifica di Jarvis",
        "Azioni \"Occhiali: parla\" e \"Occhiali: live\" (espandi la notifica), anche a telefono bloccato se " +
            "la schermata di blocco mostra il contenuto delle notifiche (passo 2).",
    )
    var tileResult by remember { mutableStateOf<String?>(null) }
    CheckCard(
        CheckState.INFO, "Dal tile \"Jarvis occhiali\"",
        "Nelle Impostazioni rapide: un tocco avvia " +
            when (prefs.tileMode) {
                GlassesLink.Mode.LIVE -> "la live"
                GlassesLink.Mode.TURN -> "una domanda sola"
                GlassesLink.Mode.HOME -> "il menu Casa sulla lente"
            } +
            " (si cambia in Impostazioni occhiali, Avvio). Per aggiungerlo a mano: abbassa le Impostazioni " +
            "rapide, matita, trascina \"Jarvis occhiali\"." + (tileResult?.let { "\n$it" } ?: ""),
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OutlinedButton(onClick = { requestTile(ctx) { tileResult = it } }) { Text("Aggiungi il tile") }
        }
    }
    CheckCard(
        CheckState.INFO, "Dal telecomando sulla lente",
        "L'icona Jarvis nella griglia delle app degli occhiali: \"Chiedi\" o \"Live\", anche con il telefono " +
            "bloccato in tasca. Si configura in Impostazioni occhiali, Telecomando: codice del " +
            "telefono, \"Telecomando attivo\", \"Abbina telecomando\" e \"Prova\". Consigliati \"Mostra sopra " +
            "altre app\" (passo 2) e Jarvis tra le \"App mai in sospensione\" di Samsung." +
            if (Settings.canDrawOverlays(ctx)) "" else "\n\"Mostra sopra altre app\" non è consentito: ogni comando chiederà un tocco sul telefono.",
    )
    CheckCard(
        CheckState.INFO, "Sulla lente",
        "La card mostra lo stato: ascolto, penso, parlo, live con l'ultima frase. La lente si accende solo " +
            "quando c'è qualcosa da mostrare: senza novità Jarvis la spegne (da sola resterebbe accesa e " +
            "consumerebbe batteria), a fine turno la risposta resta qualche secondo, poi la sessione si chiude " +
            "e gli occhiali tornano a Meta AI. I tempi si cambiano in Impostazioni occhiali, Lente. " +
            "Un aggiornamento che cambia solo il testo fa lampeggiare la lente, così lo noti. Comandi: un tocco " +
            "sul touchpad (o un pinch della Neural Band) fa l'azione della card (nel turno \"ho finito\" o " +
            "\"interrompi\", nella live spegne o riaccende il microfono), un doppio tocco chiude, gli swipe " +
            "scorrono il testo lungo, il tasto della fotocamera guarda. Il tocco prolungato apre Meta AI e non " +
            "chiude Jarvis.",
    )
    CheckCard(
        CheckState.INFO, "Nel pannello di Jarvis",
        "Per Jarvis gli occhiali sono un dispositivo a parte: nel suo pannello assegnali a te e alla casa, come il telefono." +
            if (DevOptions.ENABLED) " Il loro identificativo è in Impostazioni occhiali, Sviluppo." else "",
    )
    CheckCard(
        CheckState.INFO, "Limiti di oggi",
        "Turni e live partono solo con il servizio di Jarvis acceso col microfono: se Android non lo concede " +
            "(telefono bloccato, servizio avviato da solo) compare la notifica \"premi Parla\". " +
            "Il tasto della fotocamera non fa ancora rispondere Jarvis da solo: scatta la foto, poi chiedi " +
            "\"cosa vedi?\". L'avvio a voce (\"Hey Meta, apri Jarvis\") non c'è in Developer Mode: serve la versione di " +
            "Jarvis del canale Beta di Meta. Restano app, tile, notifica, telecomando e tasto della fotocamera.",
    )
}

/** Android 13+: chiede al sistema di aggiungere il tile alle Impostazioni rapide. */
private fun requestTile(ctx: Context, onResult: (String) -> Unit) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val sbm = ctx.getSystemService(StatusBarManager::class.java) ?: return
    sbm.requestAddTileService(
        ComponentName(ctx, GlassesTileService::class.java),
        "Jarvis occhiali",
        Icon.createWithResource(ctx, R.drawable.ic_glasses),
        ctx.mainExecutor,
    ) { result ->
        onResult(
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Tile aggiunto."
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Il tile c'è già."
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "Tile non aggiunto."
                else -> "Il sistema non ha aggiunto il tile (codice $result): aggiungilo a mano."
            }
        )
    }
}
