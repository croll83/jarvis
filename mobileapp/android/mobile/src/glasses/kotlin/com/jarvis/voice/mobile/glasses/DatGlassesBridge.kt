package com.jarvis.voice.mobile.glasses

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.glasses.GlassesLinkState
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavGuidance
import com.jarvis.voice.mobile.glasses.nav.NavMetrics
import com.jarvis.voice.mobile.glasses.nav.ui.NavUi
import com.jarvis.voice.mobile.glasses.remote.RemoteControl
import com.jarvis.voice.mobile.glasses.remote.RemoteIntents
import com.jarvis.voice.mobile.service.JarvisForegroundService
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.SettingsGroup
import com.jarvis.voice.mobile.ws.DialogTurn
import com.jarvis.voice.shared.HeadState
import kotlinx.coroutines.flow.StateFlow

/** Aggancio vero della build "glasses" (vedi [GlassesBridge]). */
object DatGlassesBridge : GlassesBridge {

    private const val TAG = "DatGlassesBridge"

    /** Extra di MainActivity: ingresso occhiali da avviare appena c'è il service (dal tile). */
    const val EXTRA_START = "glasses_start"

    override val available = true

    override val history: StateFlow<List<DialogTurn>> get() = GlassesLink.controller.history

    override fun onActivityCreate(activity: ComponentActivity, intent: Intent?, firstCreate: Boolean) {
        GlassesLink.init(activity)
        // App visibile: un service disarmato riprende il microfono, e un service del telecomando
        // (o nessun service) diventa dell'app, che lo tiene acceso come sempre
        activity.lifecycle.addObserver(LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                claimServiceForApp(activity)
                rearmIfNeeded(activity)
                // Canale "Hey Meta" in attesa di riapertura: riapre adesso (0.6.7)
                HeyMeta.onAppForeground()
            }
        })
        // Registrazione avviata da Meta AI o ritorno arrivato qui invece che in GlassesActivity;
        // solo alla prima creazione, una ricreazione ripresenterebbe lo stesso intent.
        // "Hey Meta, apri Jarvis": Meta AI apre questa activity (quella del launcher) con l'extra
        // source=meta-smart-glasses (HeyMeta, GlassesVoice).
        var voice = false
        if (firstCreate) {
            voice = HeyMeta.onIntent(activity, intent)
            if (!voice) GlassesSdk.handleIntent(activity, intent)
            consumeStart(intent)
        }
        // Un avvio a voce non apre la configurazione guidata sopra la schermata di blocco
        if (firstCreate && !voice && !GlassesLink.prefs.onboardingDone) {
            activity.startActivity(GlassesActivity.intent(activity, wizard = true))
        }
    }

    /** Solo il tile; "Hey Meta" e Meta AI tornano sull'activity con i loro intent. */
    override fun startsFromOutside(intent: Intent): Boolean = intent.hasExtra(EXTRA_START)

    override fun onNewIntent(activity: ComponentActivity, intent: Intent) {
        if (HeyMeta.onIntent(activity, intent)) return
        GlassesSdk.handleIntent(activity, intent)
        consumeStart(intent)
    }

    private fun consumeStart(intent: Intent?) {
        val mode = intent?.getStringExtra(EXTRA_START) ?: return
        intent.removeExtra(EXTRA_START)   // una ricreazione dell'activity non lo ripete
        runCatching { GlassesLink.Mode.valueOf(mode) }.getOrNull()?.let { GlassesLink.startWhenAttached(it) }
    }

    override fun onServiceCreate(service: LifecycleService) {
        GlassesLink.attach(service)
        RemoteControl.onServiceCreate(service)
    }

    override fun onServiceDestroy() {
        RemoteControl.onServiceDestroy()
        GlassesLink.detach()
        // Il prossimo service deve riprendersi il microfono: WakeActivity aspetta questo flag
        GlassesLink.setMicArmed(false)
    }

    /**
     * Telecomando (WakeActivity, notifica "tocca per parlare"), azioni "Occhiali: parla" e
     * "Occhiali: live" della notifica ([GlassesActions], dopo il riarmo del microfono fatto da
     * onStartCommand) e niente riavvio automatico.
     */
    override fun onServiceStart(service: LifecycleService, intent: Intent?): Int {
        val result = RemoteControl.onServiceStart(service, intent)
        GlassesActions.modeOf(intent)?.let { mode ->
            GlassesActions.cancelTap(service)
            Log.i(TAG, "ingresso $mode dalla notifica (microfono ${if (GlassesLink.micArmed.value) "armato" else "NON armato"})")
            // Senza microfono anche dopo il tocco: niente nuova notifica, si ripeterebbe all'infinito
            if (!GlassesLink.startFromNotification(mode)) Log.w(TAG, "ingresso $mode dalla notifica non avviato")
        }
        return result
    }

    /**
     * microphone per gli occhiali e il telecomando, con connectedDevice (BLUETOOTH_CONNECT, già
     * dato per il DAT) per la sessione con gli occhiali. Se Android il microfono non lo dà (avvio
     * da background) resta connectedDevice: il service è "disarmato", il telecomando risponde
     * mic_denied e propone la notifica "tocca per parlare". Solo microphone se BLUETOOTH_CONNECT
     * non c'è ancora (onboarding).
     *
     * Con "Posizione del telefono per Jarvis" accesa e il permesso di posizione concesso, per primo
     * lo stesso con location: Android lo dà alle stesse condizioni del microfono (app visibile,
     * tocco di una notifica), e da lì la posizione si legge anche a telefono bloccato e negli avvii
     * con "Hey Meta". Se Android lo rifiuta si ripiega sui tipi di sempre (posizione solo con lo
     * schermo acceso, o nessuna).
     *
     * Navigazione attiva (DESIGN-navigazione.md 1.2, compito 12): location anche con l'opzione
     * "Posizione del telefono per Jarvis" spenta, purché il permesso ci sia. Un rifiuto di Android
     * ripiega sui tipi di sempre come sopra: la navigazione continua comunque con il servizio
     * dell'SDK.
     */
    override fun fgsTypeAttempts(context: Context): IntArray {
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val dev = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val base = intArrayOf(mic or dev, mic, dev)
        if (!PhoneGeo.wanted(context) && !navLocationWanted(context)) return base
        return intArrayOf(mic or dev or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) + base
    }

    override fun onForegroundType(context: Context, type: Int) {
        fgsType = type
        PhoneGeo.onForegroundType(context, type)
        NavMetrics.onForegroundType(type)
    }

    /** Tipo con cui il servizio è in primo piano adesso (0 = sconosciuto). */
    @Volatile private var fgsType = 0

    /**
     * Navigazione finita (GlassesLink, al ritorno del motore a Idle): se il tipo location c'era
     * solo per lei ("Posizione del telefono per Jarvis" spenta), il servizio si riarma con i tipi
     * di sempre, come vuole la regola del 14/12 (niente posizione fuori da quello che Marco ha
     * acceso). Togliere un tipo è sempre permesso, anche da bloccato.
     */
    fun onNavigationEnded(context: Context) {
        if (!GlassesLink.attached.value) return
        if (!locationDowngradeWanted(context)) return
        Log.i(TAG, "navigazione finita: servizio riarmato senza il tipo location")
        JarvisForegroundService.rearm(context)
    }

    /**
     * Tipo location preso solo per la navigazione, che è finita, con "Posizione del telefono per
     * Jarvis" spenta: il riarmo lo toglie (0.7.3: prima `rearm` con il microfono già preso non
     * faceva niente e il tipo restava).
     */
    override fun locationDowngradeWanted(context: Context): Boolean =
        fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0 && !PhoneGeo.wanted(context) && !navLocationWanted(context)

    override fun locationUpgradeWanted(context: Context): Boolean =
        PhoneGeo.fgsUpgradeWanted(context) || (navLocationWanted(context) && !PhoneGeo.fgsHasLocation)

    /** Navigazione in corso (percorso in calcolo, guida, card d'arrivo). */
    fun navigationActive(context: Context): Boolean =
        runCatching { NavGuidance.isActive(Nav.engine(context).state.value) }.getOrDefault(false)

    /** Navigazione attiva e un permesso di posizione concesso: il servizio vuole il tipo location. */
    private fun navLocationWanted(context: Context): Boolean =
        navigationActive(context) && PhoneGeo.permission(context) != PhoneGeo.Permission.NONE

    /**
     * Il motore sta per chiedere un percorso (stato già Routing, thread principale). Servizio vivo:
     * riarmo per prendere il tipo location se manca (riesce con l'app visibile; da bloccato Android
     * rifiuta e il servizio resta com'è, nessuna eccezione esce da rearm). Servizio spento: lo si
     * avvia come fa l'app in primo piano, così la sessione con gli occhiali c'è per la lente; da
     * background Android può rifiutare (ForegroundServiceStartNotAllowedException): la navigazione
     * va avanti lo stesso, solo voce.
     */
    fun onNavigationStarting(context: Context) {
        if (GlassesLink.attached.value) {
            if (locationUpgradeWanted(context)) JarvisForegroundService.rearm(context)
            return
        }
        if (!GlassesChecks.granted(context, android.Manifest.permission.RECORD_AUDIO)) return
        runCatching { JarvisForegroundService.start(context) }
            .onFailure { Log.w(TAG, "servizio non avviato per la navigazione: ${it.javaClass.simpleName}") }
    }

    /** Telecomando "Casa": solo la lente. */
    override fun startsWithoutMic(intent: Intent): Boolean = RemoteIntents.withoutMic(intent)

    override fun onLensShow(service: LifecycleService, intent: Intent) = RemoteControl.onLensShowIntent(service, intent)

    override fun onWatchCommand(context: Context, nodeId: String, payload: ByteArray) =
        RemoteControl.onWatchCommand(context, nodeId, payload)

    override fun onMicArmed(context: Context, armed: Boolean) {
        GlassesLink.init(context)
        GlassesLink.setMicArmed(armed)
    }

    /**
     * Azione della notifica su un service vivo e disarmato, riarmo rifiutato (caso non ancora
     * provato sul Fold7: T6b ha provato solo il service creato dall'azione). Con niente in corso
     * il service si ferma e la notifica chiede di premere di nuovo: la seconda pressione crea un
     * service nuovo, il percorso provato da bloccato.
     */
    override fun onRearmFailed(context: Context, intent: Intent): Boolean {
        val mode = GlassesActions.modeOf(intent) ?: return false
        // Il menu Casa non vuole il microfono: il servizio disarmato va bene così
        if (mode == GlassesLink.Mode.HOME) return false
        val phone = JarvisRuntime.controller
        // Navigazione attiva: il servizio serve alla lente, non si ferma (compito 12)
        if (GlassesLink.isBusyOrNavigating() || navigationActive(context) || phone.liveHub.value || phone.state.value != HeadState.IDLE) return false
        Log.w(TAG, "ingresso $mode dalla notifica: riarmo rifiutato, service da ricreare")
        GlassesActions.notifyTapToStart(context, mode, again = true)
        return true
    }

    /**
     * MainActivity in primo piano: il foreground service avviato dal telecomando si fermerebbe
     * dopo la finestra calda anche con l'app aperta, e uno fermato nel frattempo lascerebbe la
     * home senza microfono. Un avvio dall'app lo rende dell'app (vedi RemoteControl.onServiceStart)
     * finché Jarvis resta in primo piano; poi torna alla finestra calda e si ferma da solo.
     */
    private fun claimServiceForApp(context: Context) {
        if (GlassesLink.attached.value && !RemoteControl.serviceOwnedByRemote) return
        if (!GlassesChecks.granted(context, android.Manifest.permission.RECORD_AUDIO)) return
        runCatching { JarvisForegroundService.start(context) }
    }

    /**
     * Solo con il service vivo e disarmato, o senza il tipo location ora possibile (permesso di
     * posizione appena concesso): altrimenti non c'è niente da riarmare.
     */
    fun rearmIfNeeded(context: Context) {
        if (!GlassesLink.attached.value) return
        if (!GlassesLink.micArmed.value || locationUpgradeWanted(context)) JarvisForegroundService.rearm(context)
    }

    override fun beforePhoneTurn() = GlassesLink.stopForPhone()

    override fun notificationActions(context: Context): List<NotificationCompat.Action> =
        NavNotification.actions(context) ?: GlassesActions.actions(context)

    override fun serviceNotificationChannel(context: Context): String = GlassesActions.serviceChannel(context)

    override fun decorateServiceNotification(builder: NotificationCompat.Builder) {
        GlassesActions.decorate(builder)
        NavNotification.decorate(builder)
    }

    // ── Schermate: la navigazione ha un ingresso solo, NavUi (DESIGN-ux-app.md 4.4) ─────────

    override fun ownsRoute(route: String): Boolean = route.startsWith(NavUi.PREFIX)

    override fun screenKey(route: String, wide: Boolean): String = NavUi.screenKey(route, wide)

    @Composable
    override fun ModuleScreen(route: String, nav: AppNavigator) = NavUi.Screen(route, nav)

    @Composable
    override fun HomeTop(modifier: Modifier, nav: AppNavigator) = NavUi.HomeTop(modifier, nav)

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun HomeActions(modifier: Modifier) {
        val context = LocalContext.current
        val registration by GlassesSdk.registration.collectAsState()
        val c = GlassesLink.controller
        val state by c.state.collectAsState()
        val live by c.liveHub.collectAsState()
        val lens by GlassesLink.session.status.collectAsState()
        val lensError by GlassesLink.session.error.collectAsState()
        val attached by GlassesLink.attached.collectAsState()
        val micMuted by GlassesLink.micMuted.collectAsState()
        val armed by GlassesLink.micArmed.collectAsState()
        val audioWarning by GlassesLink.audioWarning.collectAsState()
        val healthWarning by GlassesLink.healthWarning.collectAsState()

        Column(modifier.padding(horizontal = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (registration != Registration.REGISTERED) {
                OutlinedButton(
                    onClick = { context.startActivity(GlassesActivity.intent(context, wizard = true)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Configura gli occhiali")
                }
                return@Column
            }
            val busy = live || (state != HeadState.IDLE && state != HeadState.ERROR)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val big = Modifier.heightIn(min = 48.dp)
                if (busy) {
                    Button(
                        onClick = { GlassesLink.closeFromLens() },
                        colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.red),
                        modifier = big,
                    ) { Text(if (live) "Chiudi live occhiali" else "Ferma occhiali") }
                } else {
                    // Servizio senza microfono: si riarma (app visibile) e l'ingresso parte subito dopo
                    OutlinedButton(
                        onClick = { startFromApp(context, GlassesLink.Mode.TURN) }, enabled = attached, modifier = big,
                    ) { GlassesLabel("Parla", "Parla dagli occhiali") }
                    Button(
                        onClick = { startFromApp(context, GlassesLink.Mode.LIVE) },
                        enabled = attached,
                        colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
                        modifier = big,
                    ) { GlassesLabel("Live", "Live dagli occhiali") }
                }
            }
            // Con la navigazione in corso della lente parla il riquadro in alto: qui solo quello che non va
            val navState by remember { Nav.engine(context).state }.collectAsState()
            val warning = audioWarning ?: healthWarning ?: lensError.takeIf { lens == GlassesSession.Status.FAILED }
            val line = warning ?: serviceLine(attached, armed, micMuted) ?: if (NavGuidance.isActive(navState)) null else lensLine(lens)
            if (line != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = line,
                    color = if (warning != null) JarvisColors.red else JarvisColors.textMuted,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }

    /** Icona degli occhiali e testo; [spoken] è quello che legge TalkBack. */
    @Composable
    private fun GlassesLabel(text: String, spoken: String) {
        Icon(painterResource(R.drawable.ic_glasses), contentDescription = null, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, Modifier.semantics { contentDescription = spoken })
    }

    /** Card "Occhiali Meta": stato, tre pulsanti (affiancati da 600 dp in su) e il menu Casa sulla lente. */
    @Composable
    override fun SettingsSection(nav: AppNavigator) {
        val context = LocalContext.current
        val registration by GlassesSdk.registration.collectAsState()
        val devices by GlassesSdk.devices.collectAsState()
        val g = devices.values.firstOrNull()
        // Le preferenze della configurazione guidata non avvisano: si rileggono al ritorno
        val tick = rememberResumeTick()
        val wizard = remember(tick, registration) {
            wizardStatus(GlassesLink.prefs.onboardingDone, GlassesLink.prefs.onboardingStep, WIZARD_STEPS)
        }
        SettingsGroup("Occhiali Meta") {
            Text(
                glassesStatusLine(registration, g?.link, g?.batteryPct),
                color = JarvisColors.textMuted, fontSize = 13.sp,
            )
            Spacer(Modifier.height(10.dp))
            BoxWithConstraints {
                // Margini della schermata (40 dp) e della card (28 dp): 600 dp di schermo sono 532 qui dentro
                val row = maxWidth >= 532.dp && LocalDensity.current.fontScale < 1.3f
                val tiles: @Composable (Modifier) -> Unit = { m ->
                    NavTile(
                        R.drawable.ic_gl_tune, JarvisColors.cyan, "Impostazioni occhiali",
                        "Avvio, lente, fotocamera", m, stacked = row,
                    ) { context.startActivity(GlassesActivity.intent(context, wizard = false)) }
                    NavTile(
                        R.drawable.ic_gl_navigation, JarvisColors.green, "Impostazioni navigazione",
                        NavUi.settingsSummary().ifEmpty { "Preferiti, percorsi, voce" }, m, stacked = row,
                    ) { nav.open(NavUi.SETTINGS) }
                    NavTile(
                        R.drawable.ic_gl_wizard, JarvisColors.purple, "Configurazione guidata", wizard, m, stacked = row,
                    ) { context.startActivity(GlassesActivity.intent(context, wizard = true)) }
                }
                if (row) {
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) { tiles(Modifier.weight(1f).fillMaxHeight()) }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { tiles(Modifier) }
                }
            }
            if (remember(tick) { GlassesLink.prefs.home }) {
                val attached by GlassesLink.attached.collectAsState()
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { startFromApp(context, GlassesLink.Mode.HOME) },
                    enabled = attached && registration == Registration.REGISTERED,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { GlassesLabel("Apri Casa sulla lente", "Apri il menu Casa sulla lente degli occhiali") }
            }
        }
    }

    /** Pulsanti della home: con il servizio disarmato prima il riarmo, poi l'ingresso. */
    private fun startFromApp(context: Context, mode: GlassesLink.Mode) {
        rearmIfNeeded(context)
        GlassesLink.startWhenAttached(mode)
    }

    /** Cosa manca perché Parla e Live funzionino, null = niente. */
    private fun serviceLine(attached: Boolean, armed: Boolean, micMuted: Boolean): String? = when {
        !attached -> "Occhiali in attesa del microfono (concedi il permesso)"
        !armed -> "Servizio senza microfono: riapro il microfono..."
        micMuted -> "Microfono della live spento dagli occhiali: tocca il touchpad per riaccenderlo"
        else -> null
    }

    private fun lensLine(lens: GlassesSession.Status): String = when (lens) {
        GlassesSession.Status.READY -> "Lente accesa"
        GlassesSession.Status.LENS_OFF -> "Lente spenta: si riaccende alla prossima novità"
        GlassesSession.Status.WAITING_DEVICE -> "Aspetto che gli occhiali si colleghino..."
        GlassesSession.Status.OPENING -> "Apro la lente..."
        GlassesSession.Status.PAUSED -> "Lente in pausa: tocca il touchpad per riprendere"
        GlassesSession.Status.RECONNECTING -> "Riaggancio gli occhiali..."
        GlassesSession.Status.FAILED -> "Lente non disponibile"
        GlassesSession.Status.CLOSED -> "Lente spenta: si accende quando c'è qualcosa da mostrare"
    }
}

/** Etichetta italiana del collegamento Bluetooth degli occhiali. */
fun GlassesLinkState.label(): String = when (this) {
    GlassesLinkState.CONNECTED -> "collegati"
    GlassesLinkState.CONNECTING -> "in collegamento"
    GlassesLinkState.DISCONNECTED -> "non collegati"
}

/** Etichetta italiana dello stato di registrazione. */
fun Registration.label(): String = when (this) {
    Registration.UNKNOWN -> "da verificare"
    Registration.UNAVAILABLE -> "non disponibile (controlla Meta AI con la configurazione guidata)"
    Registration.AVAILABLE -> "non registrata"
    Registration.REGISTERING -> "in corso..."
    Registration.REGISTERED -> "registrata"
    Registration.UNREGISTERING -> "annullamento in corso..."
}
