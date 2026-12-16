package com.jarvis.voice.mobile.glasses.nav.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.PhoneGeo
import com.jarvis.voice.mobile.glasses.nav.GeoPoint
import com.jarvis.voice.mobile.glasses.nav.NavLocalSearch
import com.jarvis.voice.mobile.glasses.nav.NavModeRule
import com.jarvis.voice.mobile.glasses.nav.NavSearchState
import com.jarvis.voice.mobile.glasses.nav.NavSearchStatus
import com.jarvis.voice.mobile.glasses.nav.NavTarget
import com.jarvis.voice.mobile.glasses.rememberResumeTick
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.WIDE_LAYOUT
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Cerca e scheda del posto (DESIGN-ux-app.md 5.4, 5.5): in stretto una alla volta, largo affiancate
 * nella stessa schermata. Scegliere un posto apre sempre la rotta della scheda, così piegando il
 * Fold resta la scheda e aprendolo tornano le due parti.
 */
@Composable
internal fun NavSearchAndPlace(placeRoute: Boolean, nav: AppNavigator) {
    val model = navModel()
    val target = model.target
    val tick = rememberResumeTick()
    LaunchedEffect(tick, placeRoute, target) { model.refreshPosition(sheetOpen = placeRoute) }
    // Processo ricreato da Android: il posto scelto non c'è più
    if (placeRoute && target == null) {
        LaunchedEffect(Unit) { nav.back() }
        return
    }
    fun pick(t: NavTarget) {
        model.open(t, fromSearch = true)
        nav.open(NavUi.PLACE)
    }
    // Fuori dalle due disposizioni: aprendo o chiudendo il Fold l'elenco resta dov'era
    val scroll = rememberLazyListState()
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        if (maxWidth >= WIDE_LAYOUT) {
            Row(Modifier.fillMaxSize()) {
                NavSearchPane(
                    nav, model, adding = false, keyboard = !placeRoute, Modifier.weight(0.45f).fillMaxHeight(), scroll,
                    open = target.takeIf { placeRoute }, onPick = ::pick,
                )
                Box(Modifier.width(1.dp).fillMaxHeight().background(JarvisColors.panelBorder))
                Box(Modifier.weight(0.55f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    if (placeRoute && target != null) NavPlaceSheet(target, nav, model, showBack = false)
                    else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Note("Scegli un posto") }
                }
            }
        } else if (placeRoute && target != null) {
            NavPlaceSheet(target, nav, model, showBack = true)
        } else {
            NavSearchPane(nav, model, adding = false, keyboard = true, Modifier.fillMaxSize(), scroll, onPick = ::pick)
        }
    }
    FavoriteEditor(model, nav)
}

/** La stessa ricerca, per scegliere un posto da mettere nei preferiti o il posto nuovo di un preferito. */
@Composable
internal fun NavSearchAddScreen(nav: AppNavigator) {
    val model = navModel()
    val tick = rememberResumeTick()
    LaunchedEffect(tick) { model.refreshPosition(sheetOpen = false) }
    var missing by remember { mutableStateOf(false) }
    val changing = model.changing
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        NavSearchPane(
            nav, model, adding = true, keyboard = true, Modifier.widthIn(max = 640.dp).fillMaxSize(), rememberLazyListState(),
            header = {
                if (changing != null) Note("Scegli il nuovo posto di \"${changing.name}\". Nome e icona restano.")
                if (missing) NoticeRow("Di questo posto Google non dà la posizione: scegline un altro.", "Ok") { missing = false }
            },
        ) { t ->
            if (changing == null) missing = !model.draftFrom(t, closesSearch = true)
            else if (model.changePlace(t)) nav.back()
            else missing = true
        }
    }
    FavoriteEditor(model, nav)
}

@Composable
private fun NavSearchPane(
    nav: AppNavigator,
    model: NavSearchModel,
    adding: Boolean,
    keyboard: Boolean,
    modifier: Modifier,
    scroll: LazyListState,
    /** Posto aperto nella scheda accanto: la sua riga è evidenziata. */
    open: NavTarget? = null,
    header: @Composable () -> Unit = {},
    onPick: (NavTarget) -> Unit,
) {
    val activity = LocalContext.current.activity()
    val focus = LocalFocusManager.current
    val state = model.search
    val favorites by model.favorites.state.collectAsState()
    val recents = model.recents
    val typed = state.text.isNotBlank()
    // Google non risponde: sotto il messaggio c'è tutto quello che funziona lo stesso
    val blocked = typed && state.status.blocked
    val filter = if (blocked) "" else state.text
    // Nei preferiti da aggiungere, quelli che ci sono già non servono
    val local = remember(filter, favorites, recents, adding) {
        val f = NavLocalSearch.find(filter, favorites.items, recents)
        if (adding) f.copy(favorites = emptyList()) else f
    }
    val results = remember(state.places, local) { NavLocalSearch.rest(state.places, local) }
    // Uscendo, la ricerca non ancora partita non parte più; piegando il telefono invece continua
    DisposableEffect(Unit) { onDispose { if (activity?.isChangingConfigurations != true) model.dropPendingSearch() } }

    fun choose(t: NavTarget) {
        focus.clearFocus()
        onPick(t)
    }
    fun distance(p: GeoPoint?) = model.distanceTo(p)?.let(NavModeRule::formatDistance).orEmpty()

    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { nav.back() }) {
                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Indietro", tint = JarvisColors.textPrimary)
            }
            SearchField(model, keyboard, Modifier.weight(1f)) { focus.clearFocus() }
        }
        Box(Modifier.fillMaxWidth().height(4.dp).padding(horizontal = 20.dp)) {
            if (state.status == NavSearchStatus.Loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp), state = scroll) {
            item(key = "posizione") {
                Column {
                    header()
                    PositionNotice(model)
                }
            }
            if (blocked) item(key = "stato") { StatusRow(state, model, ::choose) }
            if (local.favorites.isNotEmpty()) {
                if (filter.isBlank()) item(key = "t-preferiti") { ListTitle("Preferiti") }
                items(local.favorites, key = { "f" + it.id }) { f ->
                    PlaceRow(f.type.icon(), f.type.color(), f.name, f.address, distance(f.point), selected = NavTarget.of(f).samePlace(open), onClick = { choose(NavTarget.of(f)) })
                }
            }
            if (local.recents.isNotEmpty()) {
                if (filter.isBlank()) item(key = "t-recenti") { ListTitle("Recenti", "Cancella") { model.clearRecents() } }
                items(local.recents) { r ->
                    PlaceRow(
                        R.drawable.ic_nav_recent, JarvisColors.textMuted, r.name, r.address, distance(r.point),
                        selected = NavTarget.of(r).samePlace(open), onClick = { choose(NavTarget.of(r)) },
                    )
                }
            }
            item(key = "recenti-cancellati") { TimedNoticeRow(model.recentsNotice) { model.recentsNotice = null } }
            if (!typed && local.favorites.isEmpty() && local.recents.isEmpty()) {
                item(key = "vuoto") { Note("Scrivi un posto, una via o un negozio", Modifier.padding(top = 12.dp)) }
            }
            if (!blocked) item(key = "stato") { StatusRow(state, model, ::choose) }
            items(results, key = { "g" + it.placeId }) { p ->
                PlaceRow(
                    R.drawable.ic_nav_place, JarvisColors.cyan, p.name, p.address, distance(p.point),
                    // Quelli della ricerca di prima, mentre sta per arrivare la nuova
                    Modifier.alpha(if (state.status == NavSearchStatus.Results) 1f else 0.5f),
                    selected = NavTarget.of(p).samePlace(open),
                    onClick = { choose(NavTarget.of(p)) },
                )
            }
            if (model.here != null && (local.favorites.isNotEmpty() || local.recents.isNotEmpty() || results.isNotEmpty())) {
                item(key = "piede") { Note("Distanze in linea d'aria", Modifier.padding(top = 4.dp, bottom = 16.dp)) }
            }
        }
    }
}

@Composable
private fun SearchField(model: NavSearchModel, keyboard: Boolean, modifier: Modifier, onSearch: () -> Unit) {
    val requester = remember { FocusRequester() }
    // Tastiera aperta all'arrivo, non con la scheda di un posto accanto o tornando da lì
    var asked by rememberSaveable { mutableStateOf(!keyboard || model.search.text.isNotEmpty()) }
    LaunchedEffect(Unit) {
        if (!asked) {
            asked = true
            runCatching { requester.requestFocus() }
        }
    }
    OutlinedTextField(
        value = model.search.text,
        onValueChange = model::onText,
        placeholder = { Text("Posto o indirizzo", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        leadingIcon = { Icon(painterResource(R.drawable.ic_nav_search), contentDescription = null, tint = JarvisColors.cyan) },
        trailingIcon = {
            if (model.search.text.isNotEmpty()) {
                IconButton(onClick = {
                    model.onText("")
                    runCatching { requester.requestFocus() }
                }) {
                    Icon(painterResource(R.drawable.ic_nav_close), contentDescription = "Cancella il testo", tint = JarvisColors.textMuted)
                }
            }
        },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = {
            model.onSearchKey()
            onSearch()
        }),
        modifier = modifier.heightIn(min = 56.dp).focusRequester(requester),
    )
}

/** Cosa dice la ricerca: un caso per riga della tabella 5.4. */
@Composable
private fun StatusRow(state: NavSearchState, model: NavSearchModel, onPoint: (NavTarget) -> Unit) {
    val focus = LocalFocusManager.current
    when (val status = state.status) {
        NavSearchStatus.Empty, NavSearchStatus.Waiting, NavSearchStatus.Loading, NavSearchStatus.Results -> {}
        NavSearchStatus.NoResults -> NoticeRow("Nessun posto trovato. Prova ad aggiungere la città.")
        NavSearchStatus.Offline ->
            NoticeRow("Non riesco a raggiungere Google. Controlla la connessione.", "Riprova") { model.onSearchKey() }
        is NavSearchStatus.DayLimit -> NoticeRow(
            "Le ricerche di oggi sono finite. Preferiti e recenti funzionano sempre; la ricerca torna alle ${clock(status.resetAtMs)}.",
        )
        NavSearchStatus.MinuteLimit -> NoticeRow("Troppe ricerche di fila. Riprova fra un minuto.")
        // Da sola non parte: si tocca qui, o il tasto Cerca della tastiera
        NavSearchStatus.Manual, NavSearchStatus.AutoCapped ->
            PlaceRow(R.drawable.ic_nav_search, JarvisColors.cyan, "Cerca \"${state.text.trim()}\"", "", "", onClick = {
                focus.clearFocus()
                model.onSearchKey()
            })
        NavSearchStatus.Unavailable -> NoticeRow("La ricerca non è disponibile in questa versione dell'app.")
        is NavSearchStatus.Point -> {
            val t = NavTarget.of(status.point)
            PlaceRow(
                R.drawable.ic_nav_place, JarvisColors.cyan, t.name, "Dalle coordinate che hai scritto",
                model.distanceTo(status.point)?.let(NavModeRule::formatDistance).orEmpty(), onClick = { onPoint(t) },
            )
        }
    }
}

/** Posizione mancante: la ricerca funziona lo stesso, senza distanze. */
@Composable
internal fun PositionNotice(model: NavSearchModel, why: String = "Concedi la posizione per trovare i posti vicini") {
    val ctx = LocalContext.current
    var refused by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        // Rifiutata senza che Android abbia chiesto: si concede solo dalle impostazioni dell'app
        refused = r.values.none { it } && ctx.activity()?.shouldShowRequestPermissionRationale(PhoneGeo.PERMISSIONS[0]) != true
        model.refreshPosition()
    }
    when (model.position) {
        NavPosition.NO_PERMISSION ->
            if (refused) NoticeRow("$why dalle impostazioni dell'app.", "Apri") { openAppSettings(ctx) }
            else NoticeRow("$why.", "Concedi") { launcher.launch(PhoneGeo.PERMISSIONS) }
        NavPosition.OFF -> NoticeRow("La posizione del telefono è spenta", "Accendi") { openLocationSettings(ctx) }
        else -> {}
    }
}

internal fun clock(epochMs: Long): String = SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(epochMs))
