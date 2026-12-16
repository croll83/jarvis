package com.jarvis.voice.mobile.glasses.nav.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.jarvis.voice.glasses.LensNavMode
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.DevGroup
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.PhoneGeo
import com.jarvis.voice.mobile.glasses.nav.GeoPoint
import com.jarvis.voice.mobile.glasses.nav.GoogleNavEngine
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavDestinations
import com.jarvis.voice.mobile.glasses.nav.NavFavorite
import com.jarvis.voice.mobile.glasses.nav.NavKeys
import com.jarvis.voice.mobile.glasses.nav.NavMapStyle
import com.jarvis.voice.mobile.glasses.nav.NavPrefs
import com.jarvis.voice.mobile.glasses.nav.NavTarget
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.glasses.rememberResumeTick
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ui.ChoiceRow
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.ScreenHeader
import com.jarvis.voice.mobile.ui.SettingsGroup
import com.jarvis.voice.mobile.ui.SettingsPage
import com.jarvis.voice.mobile.ui.SwitchRow
import com.jarvis.voice.mobile.ui.WIDE_LAYOUT
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

private const val TITLE = "Impostazioni navigazione"

/** Impostazioni navigazione (DESIGN-ux-app.md 5.7): largo, preferiti a sinistra e opzioni a destra. */
@Composable
internal fun NavSettingsScreen(nav: AppNavigator) {
    val ctx = LocalContext.current
    val model = navModel()
    val tick = rememberResumeTick()
    // Risposte a permessi e termini: rifanno i controlli come un ritorno sulla schermata
    var answers by remember { mutableIntStateOf(0) }
    val ready = remember(tick, answers) { Readiness.read(ctx) }
    val refresh = { answers++; Unit }

    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        if (maxWidth >= WIDE_LAYOUT) {
            Column(Modifier.fillMaxSize()) {
                ScreenHeader(TITLE, onBack = { nav.back() }, Modifier.padding(horizontal = 8.dp))
                Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        ReadyRow(ready, refresh)
                        FavoritesGroup(model, nav)
                        Spacer(Modifier.height(24.dp))
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        Options(ready, refresh)
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        } else {
            SettingsPage(TITLE, onBack = { nav.back() }) {
                ReadyRow(ready, refresh)
                FavoritesGroup(model, nav)
                Options(ready, refresh)
            }
        }
    }
    FavoriteEditor(model, nav)
}

/** Cosa serve per navigare, letto a ogni ritorno sulla schermata. */
internal data class Readiness(
    val hasKey: Boolean,
    val terms: Boolean,
    val location: PhoneGeo.Permission,
    val background: Boolean,
) {
    companion object {
        fun read(ctx: Context): Readiness {
            val engine = Nav.engine(ctx)
            return Readiness(
                engine.hasApiKey(), engine.termsAccepted(), PhoneGeo.permission(ctx),
                Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                    ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED,
            )
        }
    }
}

/** "Navigazione pronta", oppure la prima cosa che manca col suo pulsante. */
@Composable
private fun ReadyRow(r: Readiness, onChanged: () -> Unit) {
    val opening = navModel().openingTerms
    val terms = termsAction(onChanged)
    val location = locationAction(onChanged)
    when {
        !r.hasKey -> NoticeRow(NavKeys.MISSING_KEY_MESSAGE, color = JarvisColors.red)
        opening -> NoticeRow("Apro i termini di Google...")
        !r.terms -> NoticeRow("Mancano i termini di Google", "Leggi e accetta", JarvisColors.gold, onAction = terms)
        r.location != PhoneGeo.Permission.PRECISE -> NoticeRow("Manca la posizione precisa", "Concedi", JarvisColors.gold, onAction = location)
        else -> NoticeRow("Navigazione pronta", color = JarvisColors.green, icon = R.drawable.ic_nav_check)
    }
}

@Composable
private fun termsAction(onChanged: () -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val model = navModel()
    return { ctx.activity()?.let { a -> model.showTerms(a) { onChanged() } } }
}

/** Chiede la posizione precisa; se Android non la chiede più apre le impostazioni dell'app. */
@Composable
private fun locationAction(onChanged: () -> Unit): () -> Unit {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val fine = PhoneGeo.PERMISSIONS[0]
        if (PhoneGeo.permission(ctx) != PhoneGeo.Permission.PRECISE && ctx.activity()?.shouldShowRequestPermissionRationale(fine) != true) {
            openAppSettings(ctx)
        }
        onChanged()
    }
    return { launcher.launch(PhoneGeo.PERMISSIONS) }
}

// ── preferiti ─────────────────────────────────────────────────────────────

@Composable
private fun FavoritesGroup(model: NavSearchModel, nav: AppNavigator) {
    val state by model.favorites.state.collectAsState()
    var sorting by rememberSaveable { mutableStateOf(false) }

    SettingsGroup("Preferiti") {
        if (state.unreadable) {
            NoticeRow("Non riesco a leggere i preferiti salvati: ne ho tenuto una copia.", color = JarvisColors.gold)
        }
        if (state.items.isEmpty()) Note("Nessun preferito. Aggiungi casa e lavoro: li trovi nella home e li puoi dire a Jarvis.")
        state.items.forEachIndexed { i, f ->
            PlaceRow(
                f.type.icon(), f.type.color(), f.name, f.address, "",
                onClick = if (sorting) null else ({ openFavorite(model, nav, f) }),
            ) {
                if (sorting) {
                    MoveButton(up = true, f.name, enabled = i > 0) { model.favorites.move(f.id, -1) }
                    MoveButton(up = false, f.name, enabled = i < state.items.lastIndex) { model.favorites.move(f.id, 1) }
                } else {
                    FavoriteMenu(
                        f.name, onOpen = { openFavorite(model, nav, f) }, onEdit = { model.edit(f) },
                        onMove = {
                            model.resetSearch()
                            model.changing = f
                            nav.open(NavUi.SEARCH_ADD)
                        },
                        onDelete = {
                            model.favorites.remove(f.id)?.let { r ->
                                model.favoriteNotice = TimedNotice("\"${f.name}\" eliminato", "Annulla") { model.favorites.restore(r) }
                            }
                        },
                    )
                }
            }
        }
        TimedNoticeRow(model.favoriteNotice) { model.favoriteNotice = null }
        AddFavorite(model, nav) {
            if (state.items.size > 1 || sorting) {
                TextButton(onClick = { sorting = !sorting }) { Text(if (sorting) "Fine" else "Riordina") }
            }
        }
    }
}

private fun openFavorite(model: NavSearchModel, nav: AppNavigator, f: NavFavorite) {
    model.resetSearch()
    model.open(NavTarget.of(f), fromSearch = false)
    nav.open(NavUi.PLACE)
}

@Composable
private fun MoveButton(up: Boolean, name: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(
            painterResource(if (up) R.drawable.ic_nav_up else R.drawable.ic_nav_down),
            contentDescription = if (up) "Sposta su $name" else "Sposta giù $name",
            tint = if (enabled) JarvisColors.textPrimary else JarvisColors.textMuted.copy(alpha = 0.4f),
        )
    }
}

@Composable
private fun FavoriteMenu(name: String, onOpen: () -> Unit, onEdit: () -> Unit, onMove: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_nav_more), contentDescription = "Altro per $name", tint = JarvisColors.textMuted)
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Vai") }, onClick = { open = false; onOpen() })
            DropdownMenuItem(text = { Text("Rinomina e icona") }, onClick = { open = false; onEdit() })
            DropdownMenuItem(text = { Text("Cambia posto") }, onClick = { open = false; onMove() })
            DropdownMenuItem(text = { Text("Elimina", color = JarvisColors.red) }, onClick = { open = false; onDelete() })
        }
    }
}

/** "Aggiungi": cercando, qui dove sono, o a coordinate. Tutte finiscono nell'editor. [beside] = sulla stessa riga. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddFavorite(model: NavSearchModel, nav: AppNavigator, beside: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var imprecise by remember { mutableStateOf<PreciseHere?>(null) }

    fun edit(h: PreciseHere) {
        imprecise = null
        message = null
        model.draftFrom(NavTarget.of(h.point), note = h.accuracyM?.let { "Precisione $it m" }.orEmpty())
    }
    fun readHere() {
        imprecise = null
        message = "Leggo la posizione..."
        scope.launch {
            val h = preciseHere(ctx)
            when {
                h == null -> message =
                    if (PhoneGeo.locationEnabled(ctx)) "Non trovo la posizione. Prova all'aperto o vicino a una finestra."
                    else "La posizione del telefono è spenta."
                (h.accuracyM ?: Int.MAX_VALUE) > PRECISE_ENOUGH_M -> { message = null; imprecise = h }
                else -> edit(h)
            }
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (PhoneGeo.permission(ctx) == PhoneGeo.Permission.NONE) message = "Senza il permesso di posizione non so dove sei." else readHere()
    }

    FlowRow(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Box {
            OutlinedButton(onClick = { menu = true }) {
                Icon(painterResource(R.drawable.ic_nav_add), contentDescription = null, modifier = Modifier.size(20.dp))
                Text("Aggiungi", Modifier.padding(start = 8.dp))
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Cerca un posto") }, onClick = {
                    menu = false
                    model.resetSearch()
                    nav.open(NavUi.SEARCH_ADD)
                })
                DropdownMenuItem(text = { Text("Dove sono adesso") }, onClick = {
                    menu = false
                    if (PhoneGeo.permission(ctx) == PhoneGeo.Permission.PRECISE) readHere() else launcher.launch(PhoneGeo.PERMISSIONS)
                })
                DropdownMenuItem(text = { Text("Scrivi le coordinate") }, onClick = { menu = false; model.coordinates = "" })
            }
        }
        beside()
    }
    message?.let { Note(it) }
    imprecise?.let { h ->
        AlertDialog(
            onDismissRequest = { imprecise = null },
            containerColor = JarvisColors.bgMid,
            title = { Text("Posizione poco precisa") },
            text = { Text(h.accuracyM?.let { "Può sbagliare di circa $it metri." } ?: "Non so quanto è precisa.") },
            confirmButton = { TextButton(onClick = { readHere() }) { Text("Riprova") } },
            dismissButton = { TextButton(onClick = { edit(h) }) { Text("Salva lo stesso") } },
        )
    }
    model.coordinates?.let { text ->
        CoordinatesDialog(text, onText = { model.coordinates = it }, onDismiss = { model.coordinates = null }) { p ->
            model.coordinates = null
            message = null
            model.draftFrom(NavTarget.of(p))
        }
    }
}

@Composable
private fun CoordinatesDialog(text: String, onText: (String) -> Unit, onDismiss: () -> Unit, onPoint: (GeoPoint) -> Unit) {
    var wrong by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.bgMid,
        title = { Text("Scrivi le coordinate") },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { onText(it); wrong = false },
                label = { Text("Latitudine, longitudine") },
                supportingText = {
                    Text(if (wrong) "Non le capisco: scrivile come 45.46415, 9.19160" else "In Google Maps tieni premuto sul punto e copiale.")
                },
                isError = wrong, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            )
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = {
                val p = NavDestinations.parseCoordinates(text)
                if (p == null) wrong = true else onPoint(p)
            }) { Text("Avanti") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

/** Oltre questa precisione, in metri, si chiede prima di salvare. */
private const val PRECISE_ENOUGH_M = 50

private class PreciseHere(val point: GeoPoint, val accuracyM: Int?)

/** Posizione attuale letta apposta (GPS), al più 11 secondi; null se non arriva. */
@SuppressLint("MissingPermission")
private suspend fun preciseHere(ctx: Context): PreciseHere? = runCatching {
    if (PhoneGeo.permission(ctx) == PhoneGeo.Permission.NONE) return@runCatching null
    val req = CurrentLocationRequest.Builder()
        .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
        .setMaxUpdateAgeMillis(10_000)
        .setDurationMillis(10_000)
        .build()
    withTimeoutOrNull(11_000) {
        LocationServices.getFusedLocationProviderClient(ctx.applicationContext).getCurrentLocation(req, null).await()
    }?.let { PreciseHere(GeoPoint(it.latitude, it.longitude), if (it.hasAccuracy()) it.accuracy.toInt() else null) }
}.getOrNull()

// ── opzioni ───────────────────────────────────────────────────────────────

@Composable
private fun Options(ready: Readiness, onChanged: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { NavPrefs(ctx) }
    val model = navModel()
    val recentItems by remember { Nav.recents(ctx).items }.collectAsState()
    var mode by remember { mutableStateOf(prefs.preferredMode) }
    var lensMode by remember { mutableStateOf(prefs.lensMode) }
    var smallBand by remember { mutableStateOf(prefs.smallBand) }
    var view3d by remember { mutableStateOf(prefs.view3d) }
    var gain by remember { mutableStateOf(prefs.roadGain) }
    var navVoice by remember { mutableStateOf(GlassesLink.prefs.navVoice) }
    var calls by remember { mutableStateOf(prefs.voiceDuringCalls) }
    var phoneVoice by remember { mutableStateOf(prefs.phoneVoiceWithoutGlasses) }
    fun refreshVoice() = (Nav.engine(ctx) as? GoogleNavEngine)?.refreshVoice()

    SettingsGroup("Percorsi") {
        Text("Mezzo preferito", color = JarvisColors.textPrimary, fontSize = 15.sp)
        Note("Per le partenze dal telefono. Nella scheda del posto si cambia sempre.")
        val choose = { m: NavTravelMode? -> mode = m; prefs.preferredMode = m }
        ChoiceRow("Automatico", "A piedi sotto i 500 m, altrimenti in auto", mode == null) { choose(null) }
        ChoiceRow("Sempre in auto", selected = mode == NavTravelMode.DRIVING) { choose(NavTravelMode.DRIVING) }
        ChoiceRow("Sempre a piedi", selected = mode == NavTravelMode.WALKING) { choose(NavTravelMode.WALKING) }
        ChoiceRow("Sempre in bici", selected = mode == NavTravelMode.CYCLING) { choose(NavTravelMode.CYCLING) }
    }

    SettingsGroup("Sulla lente") {
        ChoiceRow("Mappa sempre", selected = lensMode == LensNavMode.ALWAYS) { lensMode = LensNavMode.ALWAYS; prefs.lensMode = lensMode }
        ChoiceRow("Solo vicino alle svolte", selected = lensMode == LensNavMode.MANEUVERS_ONLY) {
            lensMode = LensNavMode.MANEUVERS_ONLY
            prefs.lensMode = lensMode
        }
        SwitchRow("Mappa piccola nei tratti dritti", "Piccola lontano dalle svolte, piena quando serve. Spenta: sempre piena.", smallBand) {
            smallBand = it
            prefs.smallBand = it
        }
        SwitchRow("Vista in 3D", "Mappa inclinata con la direzione in alto. Spenta: vista dall'alto.", view3d) {
            view3d = it
            prefs.view3d = it
        }
        Text("Luminosità delle strade", color = JarvisColors.textPrimary, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
        val percent = (100 * (gain - NavMapStyle.MIN_GAIN) / (NavMapStyle.MAX_GAIN - NavMapStyle.MIN_GAIN)).toInt()
        Slider(
            value = gain,
            onValueChange = { gain = Math.round(it * 10f) / 10f },
            onValueChangeFinished = { prefs.roadGain = gain },
            valueRange = NavMapStyle.MIN_GAIN..NavMapStyle.MAX_GAIN,
            modifier = Modifier.semantics {
                contentDescription = "Luminosità delle strade"
                stateDescription = "$percent per cento"
            },
        )
        Note("La mappa si chiude col dito medio della Neural Band e torna alla svolta dopo.")
    }

    SettingsGroup("Voce") {
        SwitchRow(
            "Chiedi la strada a voce",
            "\"Portami in farmacia\": Jarvis cerca, mostra la lista sulla lente e parte quando confermi. La posizione va solo a Google.",
            navVoice,
        ) {
            navVoice = it
            GlassesLink.prefs.navVoice = it
        }
        SwitchRow("Istruzioni durante le telefonate", "Spento: durante una telefonata solo vibrazione e lente.", calls) {
            calls = it
            prefs.voiceDuringCalls = it
            refreshVoice()
        }
        Text("Voce dal telefono senza occhiali", color = JarvisColors.textPrimary, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
        val choose = { v: Boolean? -> phoneVoice = v; prefs.phoneVoiceWithoutGlasses = v; refreshVoice(); Unit }
        ChoiceRow("Automatica", "In auto sì, a piedi e in bici no", phoneVoice == null) { choose(null) }
        ChoiceRow("Sempre", selected = phoneVoice == true) { choose(true) }
        ChoiceRow("Mai", selected = phoneVoice == false) { choose(false) }
    }

    SettingsGroup("Permessi e termini") { Permissions(ready, onChanged) }

    SettingsGroup("Ricerche recenti") {
        if (recentItems.isEmpty()) Note("Nessun posto recente.")
        else {
            Note(if (recentItems.size == 1) "1 posto, solo su questo telefono." else "${recentItems.size} posti, solo su questo telefono.")
            OutlinedButton(onClick = { model.clearRecents() }) { Text("Cancella") }
        }
        TimedNoticeRow(model.recentsNotice) { model.recentsNotice = null }
    }

    DevGroup("nav") { NavDevSection(ready.hasKey) }
}

@SuppressLint("InlinedApi")
@Composable
private fun Permissions(r: Readiness, onChanged: () -> Unit) {
    val ctx = LocalContext.current
    val terms = termsAction(onChanged)
    val location = locationAction(onChanged)
    var alwaysRefused by remember { mutableStateOf(false) }
    val always = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        alwaysRefused = !ok
        onChanged()
    }
    Note(if (r.terms) "Termini di Google: accettati." else "Termini di Google: da accettare una volta, dal telefono sbloccato.")
    if (!r.terms && r.hasKey) OutlinedButton(onClick = terms) { Text("Leggi e accetta") }
    Note(
        when (r.location) {
            PhoneGeo.Permission.PRECISE -> "Posizione: precisa."
            PhoneGeo.Permission.APPROXIMATE -> "Posizione: solo approssimativa. Per navigare serve quella precisa."
            PhoneGeo.Permission.NONE -> "Posizione: non concessa."
        },
    )
    if (r.location != PhoneGeo.Permission.PRECISE) {
        OutlinedButton(onClick = location) { Text("Concedi") }
    } else if (r.background) {
        Note("Posizione anche a telefono bloccato: sì.")
    } else {
        Note("Per partire anche a telefono bloccato scegli \"Consenti sempre\". Jarvis la usa solo mentre navighi.")
        OutlinedButton(onClick = { always.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }) { Text("Consenti sempre") }
        // Rifiutato più volte, Android non apre più la sua pagina
        if (alwaysRefused) TextButton(onClick = { openAppSettings(ctx) }) { Text("Apri le impostazioni dell'app") }
    }
}
