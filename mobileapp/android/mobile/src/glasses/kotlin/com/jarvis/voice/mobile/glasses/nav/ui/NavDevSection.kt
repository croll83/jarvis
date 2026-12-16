package com.jarvis.voice.mobile.glasses.nav.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.nav.GeoPoint
import com.jarvis.voice.mobile.glasses.nav.GoogleNavEngine
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavDestination
import com.jarvis.voice.mobile.glasses.nav.NavFavorite
import com.jarvis.voice.mobile.glasses.nav.NavFavoriteType
import com.jarvis.voice.mobile.glasses.nav.NavFix
import com.jarvis.voice.mobile.glasses.nav.NavFrameMode
import com.jarvis.voice.mobile.glasses.nav.NavMapStyle
import com.jarvis.voice.mobile.glasses.nav.NavMetrics
import com.jarvis.voice.mobile.glasses.nav.NavModeRule
import com.jarvis.voice.mobile.glasses.nav.NavPrefs
import com.jarvis.voice.mobile.glasses.nav.NavQuota
import com.jarvis.voice.mobile.glasses.nav.NavRenderOptions
import com.jarvis.voice.mobile.glasses.nav.NavSimulation
import com.jarvis.voice.mobile.glasses.nav.NavState
import com.jarvis.voice.mobile.glasses.nav.NavText
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.ui.ChoiceRow
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.SwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/*
 * Area Sviluppo della navigazione, dentro `DevGroup("nav")` (DESIGN-ux-app.md 7.1): tutto quello che
 * serve solo alle prove. Per toglierla: si cancellano questo file, la chiamata in NavSettingsScreen e
 * `SimulateHere` nella scheda del posto; con `DevOptions.ENABLED = false` sparisce e basta.
 */

/** Simulazioni pronte: luoghi pubblici di Milano (mai la casa nel repo: quella viene dai preferiti). */
private class SimPreset(val title: String, val origin: GeoPoint, val destination: NavDestination, val mode: NavTravelMode)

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

/** Partenza delle simulazioni: quella scelta, altrimenti la casa, altrimenti il primo preferito. */
internal fun simOrigin(favorites: List<NavFavorite>, chosenId: String?): NavFavorite? =
    favorites.firstOrNull { it.id == chosenId && chosenId.isNotEmpty() }
        ?: favorites.firstOrNull { it.type == NavFavoriteType.HOME }
        ?: favorites.firstOrNull()

@Composable
internal fun NavDevSection(hasKey: Boolean) {
    val ctx = LocalContext.current
    val prefs = remember { NavPrefs(ctx) }
    var darkBetween by remember { mutableStateOf(prefs.darkBetweenManeuvers) }
    var linkBoost by remember { mutableStateOf(prefs.linkBoost) }
    var reducedFrame by remember { mutableStateOf(prefs.reducedFrame) }
    var btAudio by remember { mutableStateOf(prefs.bluetoothAudio) }
    var muteMic by remember { mutableStateOf(prefs.muteMicDuringGuidance) }
    var speed by remember { mutableStateOf(prefs.simulationSpeed) }
    fun refreshVoice() = (Nav.engine(ctx) as? GoogleNavEngine)?.refreshVoice()

    TechnicalState(hasKey)
    var inPlace by remember { mutableStateOf(prefs.simulateInPlace) }
    Simulation(prefs, speed, { speed = it; prefs.simulationSpeed = it }, inPlace, { inPlace = it; prefs.simulateInPlace = it })

    DevTitle("Lente e voce")
    SwitchRow(
        "Lente spenta fra le svolte",
        "Con \"Solo vicino alle svolte\": lente nera e occhiali ancora di Jarvis. Spento: fra svolte lontane torna la home di Meta.",
        darkBetween,
    ) {
        darkBetween = it
        prefs.darkBetweenManeuvers = it
    }
    SwitchRow("Collegamento veloce", "Chiede al DAT il Bluetooth classico (come la fotocamera) finché la mappa serve.", linkBoost) {
        linkBoost = it
        prefs.linkBoost = it
    }
    SwitchRow("Fotogramma ridotto se lento", "480 px invece di 600 quando gli invii sono lenti.", reducedFrame) {
        reducedFrame = it
        prefs.reducedFrame = it
    }
    SwitchRow("Audio Bluetooth del navigatore", "Misura M7: acceso contro spento. L'SDK non apre l'HFP.", btAudio) {
        btAudio = it
        prefs.bluetoothAudio = it
        refreshVoice()
    }
    SwitchRow("Microfono muto durante le istruzioni", "Nella live, solo se Gemini risponde al navigatore (prova I5).", muteMic) {
        muteMic = it
        prefs.muteMicDuringGuidance = it
    }
    LensPreview(prefs)

    DevTitle("Log")
    Note("Una riga JarvisNav ogni 10 secondi durante la navigazione, senza coordinate.")
    OutlinedButton(onClick = {
        val text = NavMetrics.lines().joinToString("\n").ifEmpty { "Nessuna riga JarvisNav ancora" }
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "JarvisNav")
            .putExtra(Intent.EXTRA_TEXT, text)
        ctx.startActivity(Intent.createChooser(send, "Esporta il log della navigazione"))
    }) { Text("Esporta log") }

    DevTitle("Valori consigliati")
    Note("Lente spenta fra le svolte, collegamento veloce, fotogramma ridotto e audio Bluetooth accesi, microfono muto e \"Simula\" nella scheda spenti, velocità x1.")
    OutlinedButton(onClick = {
        darkBetween = true
        prefs.darkBetweenManeuvers = true
        linkBoost = true
        prefs.linkBoost = true
        reducedFrame = true
        prefs.reducedFrame = true
        btAudio = true
        prefs.bluetoothAudio = true
        muteMic = false
        prefs.muteMicDuringGuidance = false
        speed = 1f
        prefs.simulationSpeed = 1f
        inPlace = false
        prefs.simulateInPlace = false
        refreshVoice()
    }) { Text("Ripristina i valori consigliati") }
}

@Composable
private fun DevTitle(text: String) {
    Text(text, color = JarvisColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.padding(top = 14.dp, bottom = 2.dp))
}

/** Ora di Android, riletta ogni secondo: età di fix e fotogrammi. */
@Composable
private fun ticking(): Long {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = SystemClock.elapsedRealtime()
        }
    }
    return now
}

@Composable
private fun TechnicalState(hasKey: Boolean) {
    val ctx = LocalContext.current
    val engine = remember { Nav.engine(ctx) }
    val state by engine.state.collectAsState()
    val fix by engine.location.collectAsState()
    val now = ticking()
    DevTitle("Stato")
    Note(
        if (hasKey) "Chiave Google presente. Una build locale è firmata con un altro certificato: Google risponde 403 a ricerca " +
            "e percorsi finché il suo SHA-1 non è aggiunto alla chiave."
        else "Chiave Google (maps_api_key) assente in questa build.",
    )
    Note(technicalState(state, fix, now))
    val c = remember(now / 5_000) { Nav.quota(ctx).counts() }
    Note(
        "Richieste a Google di oggi: ${c.search} ricerche (${c.auto} automatiche su ${NavQuota.MAX_AUTO}), " +
            "${c.route} percorsi su ${NavQuota.MAX_ROUTE}" + if (c.blocked) ", quota delle ricerche finita" else "",
    )
}

/** Solo distanze, tempi, età e precisione: mai coordinate né nomi. */
private fun technicalState(s: NavState, fix: NavFix?, now: Long): String {
    val parts = ArrayList<String>()
    when (s) {
        NavState.Idle -> parts.add("Motore fermo")
        is NavState.Routing -> parts.add("Calcolo del percorso (${NavModeRule.wire(s.travelMode)})")
        is NavState.Arrived -> parts.add("Arrivo da ${(now - s.atMs) / 1000} s")
        is NavState.Error -> parts.add("Errore: ${s.error}")
        is NavState.Guiding -> {
            parts.add("Guida (${NavModeRule.wire(s.travelMode)})" + if (s.rerouting) ", ricalcolo" else "")
            s.step?.let { st -> parts.add("Manovra: ${st.maneuver.name}" + (st.roundaboutExit?.let { " (uscita $it)" } ?: "")) }
            s.distanceToStepM?.let { parts.add("Alla manovra: $it m, ${s.timeToStepS ?: "?"} s") }
            s.next?.let { parts.add("Poi: ${it.maneuver.name}") }
            parts.add("Ultimo aggiornamento: ${(now - s.updatedAtMs) / 1000} s fa")
        }
    }
    if (fix != null) {
        parts.add("Fix: ${(now - fix.atMs) / 1000} s fa, precisione ${fix.accuracyM?.toInt() ?: "?"} m, " +
            "velocità ${fix.speedMps?.let { "%.1f".format(it * 3.6f) } ?: "?"} km/h" + if (fix.snapped) ", agganciato" else "")
    }
    return parts.joinToString("\n")
}

@Composable
private fun Simulation(prefs: NavPrefs, speed: Float, onSpeed: (Float) -> Unit, inPlace: Boolean, onInPlace: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val store = remember { Nav.favorites(ctx) }
    val favorites by store.state.collectAsState()
    var originId by remember { mutableStateOf(prefs.simOriginId) }
    var mode by remember { mutableStateOf(prefs.travelMode) }
    val origin = simOrigin(favorites.items, originId)
    fun simulate(from: GeoPoint, d: NavDestination, m: NavTravelMode) =
        Nav.simulateFromPhone(ctx, NavSimulation(d, m, from, speed))

    DevTitle("Simulazione")
    Note("Il simulatore dell'SDK percorre il percorso: lente, voce e arrivo senza muoversi.")
    SwitchRow("\"Simula\" nella scheda del posto", "Sotto Avvia, per simulare un posto cercato. Di solito spento.", inPlace, onChange = onInPlace)
    Row {
        SPEEDS.forEach { s ->
            Box(Modifier.weight(1f)) { ChoiceRow("x${s.toInt()}", selected = speed == s) { onSpeed(s) } }
        }
    }
    NavModeRule.CYCLE.forEach { m -> ChoiceRow(NavText.mode(m), selected = mode == m) { mode = m; prefs.travelMode = m } }
    if (favorites.items.isEmpty()) Note("Serve un preferito da cui partire.")
    else {
        Note("Parti da qui")
        favorites.items.forEach { f ->
            ChoiceRow(f.name, selected = f.id == origin?.id) { originId = f.id; prefs.simOriginId = f.id }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (origin != null) {
            favorites.items.filter { it.id != origin.id }.forEach { f ->
                OutlinedButton(onClick = { simulate(origin.point, f.destination(), mode) }) { Text("Simula ${origin.name} verso ${f.name}") }
            }
            OutlinedButton(onClick = { simulate(origin.point, DUOMO, mode) }) { Text("Simula ${origin.name} verso il Duomo") }
        }
        PRESETS.forEach { p -> OutlinedButton(onClick = { simulate(p.origin, p.destination, p.mode) }) { Text(p.title) } }
        if (store.findPlace(null, DUOMO.point) == null) {
            OutlinedButton(onClick = { store.add(NavFavorite(DUOMO.label, DUOMO.point)) }) { Text("Aggiungi ${DUOMO.label} ai preferiti") }
        }
    }
}

/**
 * Anteprima della lente: col servizio acceso è il fotogramma scelto dal pilota
 * ([GlassesLink.navPreview]), col servizio spento lo disegna qui un renderer suo. Chiudere il gruppo
 * o la schermata la rilascia.
 */
@Composable
private fun LensPreview(prefs: NavPrefs) {
    val ctx = LocalContext.current
    val engine = remember { Nav.engine(ctx) }
    var preview by remember { mutableStateOf(false) }
    SwitchRow("Anteprima della lente", "Il fotogramma che va agli occhiali, aggiornato a ogni cambio.", preview) { preview = it }
    if (!preview) return

    val attached by GlassesLink.attached.collectAsState()
    val linkPreview by GlassesLink.navPreview.collectAsState()
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var frameInfo by remember { mutableStateOf("") }
    val now = ticking()
    DisposableEffect(Unit) {
        GlassesLink.navPreviewAcquire()
        onDispose { GlassesLink.navPreviewRelease() }
    }
    LaunchedEffect(attached) {
        frame = null
        if (attached) return@LaunchedEffect
        // Disegno suo, non quello del pilota della lente: zoom, direzione e previsione non si mescolano
        val renderer = Nav.previewRenderer(ctx)
        try {
            while (true) {
                // Fuori dal thread principale e in copia, sotto il lock del renderer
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
            Nav.dropPreviewRenderer()
        }
    }
    (if (attached) linkPreview?.bitmap else frame)?.let { bmp ->
        Image(
            bmp.asImageBitmap(), contentDescription = "Anteprima della lente",
            modifier = Modifier.fillMaxWidth().aspectRatio(bmp.width.toFloat() / bmp.height),
        )
    }
    Note(
        if (attached) linkPreview?.let { "Come sulla lente: ${it.detail}, ${((now - it.atMs) / 1000).coerceAtLeast(0)} s fa" }
            ?: "In attesa del primo fotogramma (navigazione attiva?)"
        else "Servizio spento, disegno locale: $frameInfo",
    )
}
