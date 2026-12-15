package com.jarvis.voice.mobile.glasses.nav

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.jarvis.voice.glasses.LensNavMode
import com.jarvis.voice.mobile.glasses.CheckCard
import com.jarvis.voice.mobile.glasses.CheckState
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.GlassesTheme
import com.jarvis.voice.mobile.glasses.Hint
import com.jarvis.voice.mobile.glasses.SectionTitle
import com.jarvis.voice.mobile.ui.AuroraBackground
import com.jarvis.voice.mobile.ui.JarvisColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Schermata "Navigazione" di debug (DESIGN-navigazione.md, compito 10, versione minima di N0):
 * termini Google, permessi, preferiti a coordinate, ricerca Places, modo, avvio reale o simulato,
 * "mappa sempre" o "solo manovre", voce, anteprima della lente, esportazione delle righe
 * `JarvisNav`. Si apre dalle impostazioni degli occhiali. Mai coordinate a schermo, tranne quelle
 * che Marco scrive per un preferito (il campo si svuota al salvataggio).
 *
 * Preferiti a coordinate: "Duomo di Milano" (luogo pubblico) si aggiunge con un tasto; la casa
 * ("Casa Albani") la scrive Marco, mai nel repo pubblico. La partenza delle simulazioni è un
 * preferito a scelta.
 *
 * Anteprima: con il servizio acceso è il fotogramma che il pilota della lente sceglie
 * ([GlassesLink.navPreview], anche con gli occhiali spenti); con il servizio spento la schermata
 * disegna da sé con lo stesso renderer (nessun conflitto: il pilota non gira).
 */
class NavDebugActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) resumeIfAsked(intent)
        setContent {
            GlassesTheme {
                AuroraBackground { NavDebugScreen(onClose = { finish() }) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        resumeIfAsked(intent)
    }

    /** Dalla notifica "Navigazione interrotta": riprende l'ultima navigazione reale, se vale ancora. */
    private fun resumeIfAsked(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_RESUME, false) != true) return
        i.removeExtra(EXTRA_RESUME)
        com.jarvis.voice.mobile.glasses.NavNotification.cancelInterrupted(this)
        val engine = Nav.engine(this)
        val r = engine.interrupted() ?: return
        NavLog.i("JarvisNavEngine", "ripresa della navigazione interrotta (modo ${r.mode.name.lowercase()})")
        engine.start(r.destination, r.mode)
    }

    companion object {
        private const val EXTRA_RESUME = "com.jarvis.voice.glasses.NAV_RESUME"

        fun intent(context: Context): Intent = Intent(context, NavDebugActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        /** Per la notifica "Navigazione interrotta": apre la schermata e riprende. */
        fun resumeIntent(context: Context): Intent = Intent(context, NavDebugActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_RESUME, true)
    }
}

/** Simulazioni pronte: luoghi pubblici di Milano (mai la casa nel repo: "Casa" viene dai preferiti). */
private data class SimPreset(val title: String, val origin: GeoPoint, val destination: NavDestination, val mode: NavTravelMode)

private val DUOMO = NavDestination.Coordinates(GeoPoint(45.46415, 9.19160), "Duomo di Milano")
private val LOTTO = GeoPoint(45.47960, 9.14390)
private val NAPOLI = GeoPoint(45.45370, 9.15250)

private val PRESETS = listOf(
    SimPreset("Piazzale Lotto (rotonda) verso il Duomo, auto", LOTTO, DUOMO, NavTravelMode.DRIVING),
    SimPreset("Piazza Napoli (rotonda) verso Piazzale Lotto, auto", NAPOLI,
        NavDestination.Coordinates(LOTTO, "Piazzale Lotto"), NavTravelMode.DRIVING),
    SimPreset("Piazzale Lotto verso il Duomo, a piedi", LOTTO, DUOMO, NavTravelMode.WALKING),
)

private val SPEEDS = listOf(1f, 2f, 4f)

@SuppressLint("MissingPermission")
@Composable
fun NavDebugScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val engine = remember { Nav.engine(ctx) }
    val prefs = remember { NavPrefs(ctx) }
    val dest = remember { NavDestinations(ctx) }
    val scope = rememberCoroutineScope()
    val state by engine.state.collectAsState()
    val fix by engine.location.collectAsState()

    var tick by remember { mutableIntStateOf(0) }
    var mode by remember { mutableStateOf(prefs.travelMode) }
    var speed by remember { mutableStateOf(prefs.simulationSpeed) }
    var lensMode by remember { mutableStateOf(prefs.lensMode) }
    var btAudio by remember { mutableStateOf(prefs.bluetoothAudio) }
    var muteMic by remember { mutableStateOf(prefs.muteMicDuringGuidance) }
    var voiceCalls by remember { mutableStateOf(prefs.voiceDuringCalls) }
    var phoneVoice by remember { mutableStateOf(prefs.phoneVoiceWithoutGlasses) }
    var favorites by remember { mutableStateOf(dest.favorites()) }
    var favName by remember { mutableStateOf("") }
    var favMsg by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<NavPlace>>(emptyList()) }
    var searchMsg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf(false) }
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var frameInfo by remember { mutableStateOf("") }
    var favCoords by remember { mutableStateOf("") }
    var originName by remember { mutableStateOf<String?>(null) }
    var view3d by remember { mutableStateOf(prefs.view3d) }
    var roadGain by remember { mutableStateOf(prefs.roadGain) }
    var linkBoost by remember { mutableStateOf(prefs.linkBoost) }
    var reducedFrame by remember { mutableStateOf(prefs.reducedFrame) }
    var smallBand by remember { mutableStateOf(prefs.smallBand) }
    val attached by GlassesLink.attached.collectAsState()
    val linkPreview by GlassesLink.navPreview.collectAsState()
    val lensNote by GlassesLink.navLensNote.collectAsState()
    val voiceOnly by GlassesLink.navVoiceOnly.collectAsState()

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }
    val hasKey = remember { engine.hasApiKey() }
    val terms = remember(tick) { engine.termsAccepted() }
    val fine = remember(tick) { granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION) }
    val background = remember(tick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || granted(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }
    val casa = favorites.firstOrNull { NavDestinations.normalize(it.name) == "casa" }
        ?: favorites.firstOrNull { NavDestinations.normalize(it.name).startsWith("casa") }
    // Partenza delle simulazioni: scelta a mano, altrimenti la casa, altrimenti il primo preferito
    val origin = favorites.firstOrNull { it.name == originName } ?: casa ?: favorites.firstOrNull()
    val hasDuomo = favorites.any { NavDestinations.normalize(it.name) == NavDestinations.normalize(DUOMO.label) }

    fun refreshVoice() = (engine as? GoogleNavEngine)?.refreshVoice()

    // Età del fix a schermo: ridisegno ogni secondo
    var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = SystemClock.elapsedRealtime()
        }
    }

    // Anteprima: stesso disegno della lente (Nav.renderer), solo a richiesta e sempre in copia
    // Contatore e non interruttore: una seconda schermata che si chiude non spegne l'anteprima della prima
    DisposableEffect(preview) {
        if (preview) GlassesLink.navPreviewAcquire()
        onDispose { if (preview) GlassesLink.navPreviewRelease() }
    }
    LaunchedEffect(preview, attached) {
        // Servizio acceso: l'anteprima la dà il pilota della lente (sotto), qui niente disegno
        if (!preview || attached) {
            frame = null
            return@LaunchedEffect
        }
        // Disegno suo, non quello del pilota della lente: zoom, direzione e previsione non si mescolano
        val renderer = Nav.previewRenderer(ctx)
        try {
            while (true) {
                // Disegno (decodifica dei tile compresa) fuori dal thread principale; copia sotto il
                // lock del renderer, così un pilota della lente partito nel frattempo non la sporca
                val f = withContext(Dispatchers.Default) {
                    runCatching {
                        renderer.snapshot(
                            engine.state.value, engine.location.value, NavFrameMode.FULL, SystemClock.elapsedRealtime(),
                            NavRenderOptions(style = NavMapStyle(view3d = prefs.view3d, roadGain = prefs.roadGain)),
                        )
                    }.getOrNull()
                }
                frame = f?.bitmap
                frameInfo = f?.info?.let { "fotogramma ${it.seq}, disegno ${it.drawMs} ms, tile mancanti ${it.tilesMissing}" }
                    ?: "nessun fotogramma (navigazione ferma o disegno non pronto)"
                delay(1_000)
            }
        } finally {
            // Schermata chiusa o servizio acceso: il disegno dell'anteprima non resta in memoria
            Nav.dropPreviewRenderer()
        }
    }

    fun startReal(d: NavDestination) {
        prefs.travelMode = mode
        engine.start(d, mode)
    }

    fun startSim(origin: GeoPoint, d: NavDestination, m: NavTravelMode) {
        engine.startSimulated(NavSimulation(d, m, origin, speed))
    }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp).verticalScroll(rememberScrollState()),
    ) {
        Text("Navigazione", color = JarvisColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 26.sp)
        Hint("Schermata di prova (N0): avvio reale o simulato, misure nel log JarvisNav.")

        SectionTitle("Stato")
        CheckCard(
            state = when (state) {
                is NavState.Error -> CheckState.KO
                is NavState.Idle -> CheckState.INFO
                else -> CheckState.OK
            },
            title = stateTitle(state),
            detail = stateDetail(state, fix, now),
        ) {
            if (state !is NavState.Idle) {
                Button(onClick = { engine.stop() }, colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.red)) {
                    Text("Ferma")
                }
            }
        }
        val interrupted = remember(tick, state) { engine.interrupted() }
        interrupted?.let { r ->
            CheckCard(
                state = CheckState.KO,
                title = "Navigazione interrotta",
                detail = "Android ha chiuso Jarvis durante una navigazione (${modeLabel(r.mode)}). Si può riprendere " +
                    "per mezz'ora dall'avvio.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        com.jarvis.voice.mobile.glasses.NavNotification.cancelInterrupted(ctx)
                        engine.start(r.destination, r.mode)
                    }) { Text("Riprendi") }
                    TextButton(onClick = {
                        engine.dismissInterrupted()
                        com.jarvis.voice.mobile.glasses.NavNotification.cancelInterrupted(ctx)
                        tick++
                    }) { Text("Dimentica") }
                }
            }
        }
        CheckCard(
            state = if (hasKey) CheckState.OK else CheckState.KO,
            title = if (hasKey) "Chiave Google presente" else "Chiave mancante",
            detail = if (hasKey) "Le build locali di debug hanno un certificato diverso da quello della CI: Google " +
                "risponde 403 finché il suo SHA-1 non è aggiunto alla chiave." else NavKeys.MISSING_KEY_MESSAGE,
        )
        CheckCard(
            state = if (terms) CheckState.OK else CheckState.KO,
            title = if (terms) "Termini Google accettati" else "Termini Google da accettare",
            detail = "Si accettano una volta, qui: da telefono bloccato non si può.",
        ) {
            if (!terms && hasKey && activity != null) {
                OutlinedButton(onClick = { engine.showTerms(activity) { tick++ } }) { Text("Mostra i termini") }
            }
        }
        CheckCard(
            state = if (fine) CheckState.OK else CheckState.KO,
            title = if (fine) "Posizione precisa concessa" else "Posizione precisa mancante",
            detail = if (background) "Anche in background (\"Consenti sempre\")." else
                "Senza \"Consenti sempre\" una navigazione avviata a telefono bloccato può avere una posizione " +
                    "rara e imprecisa (misura M8). Serve solo durante la navigazione.",
        ) {
            if (!fine) {
                OutlinedButton(onClick = {
                    permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }) { Text("Concedi") }
            } else if (!background && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                TextButton(onClick = { permLauncher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) }) {
                    Text("Consenti sempre")
                }
            }
        }

        SectionTitle("Modo")
        for (m in NavTravelMode.entries) {
            Radio(mode == m, modeLabel(m)) { mode = m; prefs.travelMode = m }
        }

        SectionTitle("Preferiti")
        if (favorites.isEmpty()) Hint("Nessun preferito. Aggiungi il Duomo qui sotto e la casa con le sue coordinate.")
        if (favorites.isNotEmpty()) Hint("Partenza delle simulazioni: ${origin?.name ?: "nessuna"} (tocca \"Parti da qui\" per cambiarla).")
        for (f in favorites) {
            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Text(f.name + if (f.name == origin?.name) " (partenza)" else "", color = JarvisColors.textPrimary, fontSize = 15.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { startReal(f.destination()) }) { Text("Avvia") }
                    if (origin != null && origin.name != f.name) {
                        TextButton(onClick = { startSim(origin.point, f.destination(), mode) }) { Text("Simula") }
                    }
                    if (f.name != origin?.name) TextButton(onClick = { originName = f.name }) { Text("Parti da qui") }
                    TextButton(onClick = { dest.remove(f.name); favorites = dest.favorites() }) { Text("Togli", color = JarvisColors.red) }
                }
            }
        }
        if (!hasDuomo) {
            OutlinedButton(onClick = {
                dest.save(NavFavorite(DUOMO.label, DUOMO.point))
                favorites = dest.favorites()
                favMsg = "\"${DUOMO.label}\" aggiunto"
            }) { Text("Aggiungi ${DUOMO.label}") }
        }
        OutlinedTextField(value = favName, onValueChange = { favName = it }, label = { Text("Nome (es. Casa Albani)") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = favCoords, onValueChange = { favCoords = it }, label = { Text("Coordinate: lat, lng") },
                singleLine = true, modifier = Modifier.weight(1f))
            Spacer(Modifier.padding(4.dp))
            OutlinedButton(enabled = favName.isNotBlank() && favCoords.isNotBlank(), onClick = {
                val name = favName.trim()
                val p = NavDestinations.parseCoordinates(favCoords)
                if (p == null) {
                    favMsg = "Coordinate non valide: scrivi latitudine e longitudine, es. 45.46415, 9.19160"
                } else {
                    dest.save(NavFavorite(name, p))
                    favorites = dest.favorites()
                    favName = ""
                    favCoords = ""
                    favMsg = "\"$name\" salvato"
                }
            }) { Text("Salva") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(enabled = favName.isNotBlank() && fine, onClick = {
                val name = favName.trim()
                favMsg = "Leggo la posizione..."
                scope.launch {
                    val p = currentPoint(ctx)
                    if (p == null) {
                        favMsg = "Posizione non trovata"
                    } else {
                        dest.save(NavFavorite(name, p))
                        favorites = dest.favorites()
                        favName = ""
                        favMsg = "\"$name\" salvato qui"
                    }
                }
            }) { Text("Salva con la posizione attuale") }
        }
        Hint("Le coordinate si copiano da Google Maps tenendo premuto sul punto. Restano solo sul telefono " +
            "(file jarvis_nav, escluso dal backup) e non vanno mai nel log.")
        favMsg?.let { Hint(it) }

        SectionTitle("Cerca (Places)")
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = query, onValueChange = { query = it }, label = { Text("Luogo o indirizzo") },
                singleLine = true, modifier = Modifier.weight(1f))
            Spacer(Modifier.padding(4.dp))
            OutlinedButton(enabled = query.isNotBlank(), onClick = {
                val q = query
                dest.matchFavorite(q)?.let { f ->
                    results = emptyList()
                    searchMsg = "È il preferito \"${f.name}\": usa Avvia lì sopra"
                    return@OutlinedButton
                }
                searchMsg = "Cerco..."
                scope.launch {
                    when (val r = dest.search(q, fix?.point ?: currentPoint(ctx))) {
                        is NavSearchResult.Found -> {
                            results = r.places
                            searchMsg = if (r.places.isEmpty()) "Nessun risultato" else null
                        }
                        is NavSearchResult.Failed -> {
                            results = emptyList()
                            searchMsg = r.message
                        }
                    }
                }
            }) { Text("Cerca") }
        }
        searchMsg?.let { Hint(it) }
        for (p in results) {
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(p.name, color = JarvisColors.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { startReal(p.destination()) }) { Text("Avvia") }
                if (origin != null) TextButton(onClick = { startSim(origin.point, p.destination(), mode) }) { Text("Simula") }
            }
        }

        SectionTitle("Simulazione")
        Hint("Il simulatore dell'SDK percorre il percorso: lente, arbitro e voce senza muoversi. " +
            "Tra due preferiti: \"Simula\" nella lista qui sopra, dalla partenza scelta.")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (s in SPEEDS) {
                Radio(speed == s, "x${s.toInt()}") { speed = s; prefs.simulationSpeed = s }
            }
        }
        if (casa != null) {
            OutlinedButton(onClick = { startSim(casa.point, DUOMO, mode) }) { Text("${casa.name} verso il Duomo (${modeLabel(mode)})") }
        }
        for (p in PRESETS) {
            OutlinedButton(onClick = { startSim(p.origin, p.destination, p.mode) }, modifier = Modifier.padding(vertical = 2.dp)) {
                Text(p.title)
            }
        }

        SectionTitle("Lente")
        Radio(lensMode == LensNavMode.ALWAYS, "Mappa sempre") { lensMode = LensNavMode.ALWAYS; prefs.lensMode = LensNavMode.ALWAYS }
        Radio(lensMode == LensNavMode.MANEUVERS_ONLY, "Solo vicino alle manovre") {
            lensMode = LensNavMode.MANEUVERS_ONLY; prefs.lensMode = LensNavMode.MANEUVERS_ONLY
        }
        Hint("La mappa si chiude col medio della Neural Band e torna alla manovra dopo; il pinch dell'indice sulla mappa non fa niente.")
        Toggle("Mappa piccola nei tratti dritti", "Come la mappa di Meta: piccola (alta metà) lontano dalle manovre, piena vicino alla svolta. Spenta = sempre piena.", smallBand) {
            smallBand = it; prefs.smallBand = it
        }
        Toggle("Vista 3D", "Mappa inclinata con la direzione in alto, come la guida di Google Maps. Spenta = 2D.", view3d) {
            view3d = it; prefs.view3d = it
        }
        Text("Strade più bianche: x${"%.1f".format(roadGain)}", color = JarvisColors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        Slider(
            value = roadGain,
            onValueChange = { roadGain = (Math.round(it * 10f) / 10f) },
            onValueChangeFinished = { prefs.roadGain = roadGain },
            valueRange = NavMapStyle.MIN_GAIN..NavMapStyle.MAX_GAIN,
        )
        Toggle("Collegamento veloce", "Chiede al DAT il Bluetooth classico (come la fotocamera) finché la mappa serve.", linkBoost) {
            linkBoost = it; prefs.linkBoost = it
        }
        Toggle("Fotogramma ridotto se lento", "480 px invece di 600 quando gli invii sono lenti (P2: la lente lo allarga?).", reducedFrame) {
            reducedFrame = it; prefs.reducedFrame = it
        }
        if (state !is NavState.Idle) {
            Hint(when {
                voiceOnly -> "Solo voce: la mappa non va sulla lente."
                lensNote != null -> lensNote!!
                else -> "Mappa sulla lente secondo la modalità scelta."
            })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { GlassesLink.resumeNavLens() }) { Text("Riprendi lente") }
                OutlinedButton(enabled = !voiceOnly, onClick = { GlassesLink.navVoiceOnlyOn() }) { Text("Solo voce") }
            }
        }
        Toggle("Anteprima della lente", "Il fotogramma che va agli occhiali, aggiornato a ogni cambio.", preview) { preview = it }
        val shown = if (attached) linkPreview?.bitmap else frame
        shown?.let { bmp ->
            Image(bmp.asImageBitmap(), contentDescription = "Anteprima della lente",
                modifier = Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height))
        }
        if (preview) {
            Hint(
                if (attached) linkPreview?.let { "Come sulla lente: ${it.detail}, ${((now - it.atMs) / 1000).coerceAtLeast(0)} s fa" }
                    ?: "In attesa del primo fotogramma del pilota della lente (navigazione attiva?)"
                else "Servizio spento, disegno locale: $frameInfo"
            )
        }

        SectionTitle("Voce")
        Toggle("Audio Bluetooth del navigatore", "Acceso di default (l'SDK non apre l'HFP); misura M7 contro spento.", btAudio) {
            btAudio = it; prefs.bluetoothAudio = it; refreshVoice()
        }
        Toggle("Microfono muto durante le istruzioni (live)", "Spento di default: si accende solo se Gemini risponde al navigatore (prova I5).", muteMic) {
            muteMic = it; prefs.muteMicDuringGuidance = it
        }
        Toggle("Istruzioni durante le chiamate", "Spento = solo vibrazione e lente durante una telefonata.", voiceCalls) {
            voiceCalls = it; prefs.voiceDuringCalls = it; refreshVoice()
        }
        Text("Voce sul telefono senza occhiali", color = JarvisColors.textPrimary, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        Radio(phoneVoice == null, "Automatica (in auto sì, a piedi e in bici no)") { phoneVoice = null; prefs.phoneVoiceWithoutGlasses = null; refreshVoice() }
        Radio(phoneVoice == true, "Sempre") { phoneVoice = true; prefs.phoneVoiceWithoutGlasses = true; refreshVoice() }
        Radio(phoneVoice == false, "Mai") { phoneVoice = false; prefs.phoneVoiceWithoutGlasses = false; refreshVoice() }

        SectionTitle("Log")
        Hint("Una riga JarvisNav ogni 10 secondi durante la navigazione, senza coordinate.")
        OutlinedButton(onClick = {
            val text = NavMetrics.lines().joinToString("\n").ifEmpty { "Nessuna riga JarvisNav ancora" }
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "JarvisNav")
                .putExtra(Intent.EXTRA_TEXT, text)
            ctx.startActivity(Intent.createChooser(send, "Esporta il log della navigazione"))
        }) { Text("Esporta log") }

        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(onClick = onClose, colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan)) { Text("Chiudi") }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Radio(selected: Boolean, title: String, onSelect: () -> Unit) {
    Row(
        Modifier.selectable(selected = selected, onClick = onSelect).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(title, color = JarvisColors.textPrimary, fontSize = 14.sp)
    }
}

@Composable
private fun Toggle(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = JarvisColors.textPrimary, fontSize = 14.sp)
            Text(subtitle, color = JarvisColors.textMuted, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.padding(start = 12.dp))
    }
}

private fun modeLabel(m: NavTravelMode) = when (m) {
    NavTravelMode.DRIVING -> "auto"
    NavTravelMode.WALKING -> "a piedi"
    NavTravelMode.CYCLING -> "bici"
}

private fun stateTitle(s: NavState): String = when (s) {
    is NavState.Idle -> "Nessuna navigazione"
    is NavState.Routing -> "Calcolo il percorso verso ${s.destinationLabel}" + if (s.simulated) " (simulata)" else ""
    is NavState.Guiding -> (if (s.rerouting) "Ricalcolo verso " else "Guida verso ") + s.destinationLabel +
        if (s.simulated) " (simulata)" else ""
    is NavState.Arrived -> "Arrivato a ${s.destinationLabel}"
    is NavState.Error -> s.message
}

/** Solo distanze, tempi, età e precisione: mai coordinate. */
private fun stateDetail(s: NavState, fix: NavFix?, now: Long): String {
    val parts = ArrayList<String>()
    if (s is NavState.Guiding) {
        s.step?.let { st ->
            parts.add("Manovra: ${st.instruction.ifEmpty { st.maneuver.name }}" +
                (st.roundaboutExit?.let { " (uscita $it)" } ?: ""))
        }
        s.distanceToStepM?.let { parts.add("Alla manovra: $it m, ${s.timeToStepS ?: "?"} s") }
        s.next?.let { parts.add("Poi: ${it.instruction.ifEmpty { it.maneuver.name }}") }
        s.remainingDistanceM?.let { parts.add("Rimasti: ${"%.1f".format(it / 1000f)} km, ${(s.remainingTimeS ?: 0) / 60} min") }
        parts.add("Ultimo aggiornamento: ${(now - s.updatedAtMs) / 1000} s fa")
    }
    if (s is NavState.Error) parts.add("Errore: ${s.error}")
    if (fix != null) {
        parts.add("Fix: ${(now - fix.atMs) / 1000} s fa, precisione ${fix.accuracyM?.toInt() ?: "?"} m, " +
            "velocità ${fix.speedMps?.let { "%.1f".format(it * 3.6f) } ?: "?"} km/h" + if (fix.snapped) ", agganciato" else "")
    }
    return parts.joinToString("\n")
}

private fun granted(ctx: Context, permission: String) =
    ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/** Posizione attuale precisa (per salvare un preferito o orientare la ricerca), null se non arriva. */
@SuppressLint("MissingPermission")
private suspend fun currentPoint(ctx: Context): GeoPoint? = runCatching {
    if (!granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION) && !granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)) {
        return@runCatching null
    }
    val req = CurrentLocationRequest.Builder()
        .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
        .setMaxUpdateAgeMillis(10_000)
        .setDurationMillis(10_000)
        .build()
    withTimeoutOrNull(11_000) {
        LocationServices.getFusedLocationProviderClient(ctx.applicationContext).getCurrentLocation(req, null).await()
    }?.let { GeoPoint(it.latitude, it.longitude) }
}.getOrNull()
