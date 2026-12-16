package com.jarvis.voice.mobile.glasses.nav.ui

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.DevGroup
import com.jarvis.voice.mobile.glasses.PhoneGeo
import com.jarvis.voice.mobile.glasses.nav.GoogleNavEngine
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavFavoritesStore
import com.jarvis.voice.mobile.glasses.nav.NavModeRule
import com.jarvis.voice.mobile.glasses.nav.NavPrefs
import com.jarvis.voice.mobile.glasses.nav.NavShare
import com.jarvis.voice.mobile.glasses.nav.NavSimulation
import com.jarvis.voice.mobile.glasses.nav.NavStart
import com.jarvis.voice.mobile.glasses.nav.NavState
import com.jarvis.voice.mobile.glasses.nav.NavTarget
import com.jarvis.voice.mobile.glasses.nav.NavText
import com.jarvis.voice.mobile.glasses.nav.NavTravelMode
import com.jarvis.voice.mobile.glasses.rememberResumeTick
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ui.JarvisColors

/** Scheda del posto (DESIGN-ux-app.md 5.5): mezzi con km e minuti, Avvia, Salva, Condividi. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NavPlaceSheet(target: NavTarget, nav: AppNavigator, model: NavSearchModel, showBack: Boolean) {
    val ctx = LocalContext.current
    val favorites by model.favorites.state.collectAsState()
    val favorite = remember(target, favorites) { model.favorites.byId(target.favoriteId) ?: model.favorites.findPlace(target.placeId, target.point) }
    var notice by remember(target) { mutableStateOf<TimedNotice?>(null) }
    // Un preferito rinominato da qui si vede e si avvia col nome nuovo
    val shown = favorite?.let { target.copy(name = it.name) } ?: target
    val canStart = target.destination() != null

    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
        if (showBack) {
            IconButton(onClick = { nav.back() }, modifier = Modifier.offset(x = (-12).dp)) {
                Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Indietro", tint = JarvisColors.textPrimary)
            }
        }
        Text(
            shown.name, color = JarvisColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 24.sp,
            modifier = Modifier.semantics { heading() },
        )
        if (target.address.isNotEmpty()) Text(target.address, color = JarvisColors.textMuted, fontSize = 15.sp)
        Spacer(Modifier.height(16.dp))

        ModeCards(target, model)
        TripNote(target, model)

        Spacer(Modifier.height(8.dp))
        Button(
            onClick = { model.clearStart(); model.start = StartRequest(shown, model.mode) },
            enabled = canStart,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text("Avvia", fontSize = 18.sp, fontWeight = FontWeight.Bold) }
        if (model.openingTerms) Note("Apro i termini di Google...")
        model.startMessage?.let { Note(it) }
        SoundNote(model.mode)

        Spacer(Modifier.height(12.dp))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Caratteri molto grandi: uno per riga, "Condividi" a metà larghezza non ci sta
            val half = if (LocalDensity.current.fontScale >= BIG_FONT) Modifier.fillMaxWidth() else Modifier.weight(1f)
            OutlinedButton(
                modifier = half.heightIn(min = 52.dp),
                enabled = favorite != null || target.point != null,
                border = BorderStroke(1.dp, if (favorite != null) JarvisColors.gold else JarvisColors.panelBorder),
                onClick = { notice = toggleFavorite(model, target, favorite?.id) },
            ) {
                Icon(
                    painterResource(if (favorite != null) R.drawable.ic_nav_star else R.drawable.ic_nav_star_border),
                    contentDescription = null, tint = JarvisColors.gold, modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (favorite != null) "Salvato" else "Salva",
                    Modifier.semantics { contentDescription = if (favorite != null) "Salvato, togli dai preferiti" else "Salva nei preferiti" },
                )
            }
            OutlinedButton(
                modifier = half.heightIn(min = 52.dp),
                enabled = canStart,
                border = BorderStroke(1.dp, JarvisColors.panelBorder),
                onClick = { share(ctx, shown) },
            ) {
                Icon(painterResource(R.drawable.ic_nav_share), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Condividi")
            }
        }
        TimedNoticeRow(notice) { notice = null }

        // Solo se acceso in Sviluppo nelle impostazioni della navigazione: questa è una schermata di tutti i giorni
        val tick = rememberResumeTick()
        if (remember(tick) { NavPrefs(ctx).simulateInPlace }) {
            Spacer(Modifier.height(12.dp))
            DevGroup("place") { SimulateHere(shown, model, nav) }
        }
        Spacer(Modifier.height(24.dp))
    }
    StartFlow(model, nav)
}

/** Aggiunge o toglie subito; null = si è aperto l'editor (nome da scrivere o già usato). */
private fun toggleFavorite(model: NavSearchModel, t: NavTarget, favoriteId: String?): TimedNotice? {
    if (favoriteId != null) {
        val removed = model.favorites.remove(favoriteId) ?: return TimedNotice("Non sono riuscito a toglierlo", null)
        return TimedNotice("Tolto dai preferiti", "Annulla") { model.favorites.restore(removed) }
    }
    val f = model.favoriteOf(t) ?: return null
    return when (val r = if (f.name.isBlank()) null else model.favorites.add(f)) {
        is NavFavoritesStore.SaveResult.Saved -> TimedNotice("Aggiunto ai preferiti", "Modifica") { model.edit(r.favorite) }
        is NavFavoritesStore.SaveResult.Duplicate -> {
            model.draftFrom(t)
            model.draft = model.draft?.copy(duplicate = r.existing)
            null
        }
        NavFavoritesStore.SaveResult.Failed -> TimedNotice("Non sono riuscito a salvarlo", null)
        null -> {
            model.draftFrom(t)
            null
        }
    }
}

private fun share(ctx: Context, t: NavTarget) {
    val text = NavShare.text(t) ?: return
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, t.name).putExtra(Intent.EXTRA_TEXT, text)
    runCatching { ctx.startActivity(Intent.createChooser(send, "Condividi il posto")) }
}

// ── mezzi ─────────────────────────────────────────────────────────────────

@Composable
private fun ModeCards(target: NavTarget, model: NavSearchModel) {
    // Caratteri grandi: uno sotto l'altro, così niente si taglia
    if (LocalDensity.current.fontScale >= WIDE_CARDS_FONT) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NavModeRule.CYCLE.forEach { ModeCard(it, target, model, Modifier.fillMaxWidth(), wide = true) }
        }
    } else {
        Row(Modifier.height(IntrinsicSize.Min).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NavModeRule.CYCLE.forEach { ModeCard(it, target, model, Modifier.weight(1f).fillMaxHeight(), wide = false) }
        }
    }
}

/** [wide] = a tutta larghezza: mezzo a sinistra, tempo e distanza a destra. */
@Composable
private fun ModeCard(mode: NavTravelMode, target: NavTarget, model: NavSearchModel, modifier: Modifier, wide: Boolean) {
    val selected = model.mode == mode
    val trip = if (target.point != null) model.trip(mode) else null
    val shape = RoundedCornerShape(16.dp)
    val box = modifier.heightIn(min = if (wide) 64.dp else 96.dp).clip(shape)
        .background(if (selected) JarvisColors.cyan.copy(alpha = 0.14f) else JarvisColors.panel)
        .border(if (selected) 2.dp else 1.dp, if (selected) JarvisColors.cyan else JarvisColors.panelBorder, shape)
        .selectable(selected = selected, role = Role.RadioButton) { model.selectMode(mode) }
        .padding(10.dp)
    val times: @Composable () -> Unit = {
        if (trip != null) {
            val about = trip.about
            About(NavText.duration(trip.durationS), about, JarvisColors.textPrimary, FontWeight.SemiBold, 15.sp)
            About(NavModeRule.formatDistance(trip.distanceM), about, JarvisColors.textMuted, null, 13.sp)
        }
    }
    val label: @Composable () -> Unit = {
        Icon(painterResource(mode.icon()), contentDescription = null, tint = if (selected) JarvisColors.cyan else JarvisColors.textMuted)
        Text(NavText.mode(mode), color = JarvisColors.textMuted, fontSize = 13.sp)
    }
    if (wide) {
        Row(box, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { label() }
            Column(horizontalAlignment = Alignment.End) { times() }
        }
    } else {
        Column(box) {
            label()
            times()
        }
    }
}

/** "~21 min": sulla stessa riga dei numeri esatti, così i mezzi si confrontano; TalkBack legge "circa". */
@Composable
private fun About(text: String, about: Boolean, color: Color, weight: FontWeight?, size: TextUnit) {
    Text(
        if (about) "~$text" else text, color = color, fontWeight = weight, fontSize = size,
        modifier = if (about) Modifier.semantics { contentDescription = "circa $text" } else Modifier,
    )
}

/** Da dove vengono i minuti del mezzo scelto, o cosa manca per averli. */
@Composable
private fun TripNote(target: NavTarget, model: NavSearchModel) {
    val mode = model.mode
    val trip = model.trip(mode)
    when {
        target.point == null -> Note("Di questo posto Google non dà la posizione: distanza e tempo si vedono dopo l'avvio.")
        trip == null -> {
            PositionNotice(model, "Concedi la posizione per vedere distanza e tempo")
            when (model.position) {
                NavPosition.UNKNOWN -> Note("Cerco la tua posizione...")
                NavPosition.NO_FIX -> Note("Non trovo la tua posizione: distanza e tempo si vedono dopo l'avvio.")
                else -> {}
            }
        }
        trip.loose -> Note("Circa: Google conosce la strada fino a un punto vicino alla destinazione.")
        trip.exact -> Note(
            (if (mode == NavTravelMode.DRIVING) "Tempo con il traffico di adesso." else "Tempo e distanza del percorso.") +
                " Con ~ è una stima: tocca il mezzo per calcolarlo.",
        )
        mode in model.loadingTrips -> Note("Calcolo il percorso...")
        else -> Note("Stima: il percorso vero può essere diverso.")
    }
}

/** Dove si sentono e si vedono le indicazioni; avvisa quando non si sentirebbe niente. */
@Composable
private fun SoundNote(mode: NavTravelMode) {
    val ctx = LocalContext.current
    val prefs = remember { NavPrefs(ctx) }
    var phoneVoice by remember { mutableStateOf(prefs.phoneVoiceWithoutGlasses) }
    val glasses = glassesConnected()
    when {
        glasses -> Note("Occhiali collegati: mappa sulla lente")
        NavStart.silent(glasses, phoneVoice, mode) -> NoticeRow(
            "Occhiali non collegati e voce del telefono spenta: non sentiresti le indicazioni.", "Accendi la voce", JarvisColors.gold,
        ) {
            phoneVoice = true
            prefs.phoneVoiceWithoutGlasses = true
            (Nav.engine(ctx) as? GoogleNavEngine)?.refreshVoice()
        }
        else -> Note("Occhiali non collegati: solo voce dal telefono")
    }
}

// ── Avvia ─────────────────────────────────────────────────────────────────

/**
 * Avvia: chiede una alla volta le cose che mancano ([NavStart.next]) e poi parte da solo. La
 * richiesta sta nel modello, quindi un dialogo aperto sopravvive alla piega del telefono.
 */
@Composable
private fun StartFlow(model: NavSearchModel, nav: AppNavigator) {
    val ctx = LocalContext.current
    val activity = ctx.activity() ?: return
    val engine = remember { Nav.engine(ctx) }
    val tick = rememberResumeTick()
    var denied by remember { mutableStateOf(false) }

    fun navigatingTo(): String? = when (val s = engine.state.value) {
        is NavState.Guiding -> s.destinationLabel
        is NavState.Routing -> s.destinationLabel
        else -> null
    }

    fun need(r: StartRequest): NavStart.Need? = NavStart.next(
        NavStart.Facts(
            hasKey = engine.hasApiKey(),
            termsAccepted = engine.termsAccepted(),
            preciseLocation = PhoneGeo.permission(ctx) == PhoneGeo.Permission.PRECISE,
            locationOn = PhoneGeo.locationEnabled(ctx),
            navigating = navigatingTo() != null,
        ),
        r.changeConfirmed,
    )

    // Il lanciatore dei permessi e il giro dei controlli si chiamano a vicenda
    val ask = remember { arrayOfNulls<() -> Unit>(1) }

    fun advance() {
        val r = model.start ?: return
        // Risposta arrivata a un'Activity già chiusa (piega del telefono): si ripreme Avvia
        if (activity.isDestroyed || activity.isFinishing) return model.clearStart()
        // Intanto Marco ha aperto un altro posto: quello di prima non parte più
        if (!r.target.samePlace(model.target)) return model.clearStart()
        // Già in calcolo verso qui: la home mostra quella, non si rifà il percorso
        if (NavStart.alreadyComputing(r.target, r.mode, engine.computing())) {
            model.clearStart()
            return nav.home()
        }
        when (val n = need(r)) {
            null -> {
                val d = r.target.destination()
                model.clearStart()
                if (d != null) {
                    Nav.startFromPhone(ctx, d, r.mode)
                    nav.home()
                }
            }
            NavStart.Need.TERMS -> {
                if (r.termsAsked) return model.clearStart("Non riesco a verificare i termini di Google. Controlla la connessione e riprova.")
                model.start = r.copy(termsAsked = true)
                model.showTerms(activity) { accepted ->
                    if (accepted) advance() else model.clearStart("Per navigare bisogna accettare i termini di Google.")
                }
            }
            NavStart.Need.PRECISE_LOCATION -> ask[0]?.invoke()
            else -> model.startNeed = n
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (PhoneGeo.permission(ctx) == PhoneGeo.Permission.PRECISE) {
            model.startNeed = null
            advance()
        } else {
            denied = !activity.shouldShowRequestPermissionRationale(PhoneGeo.PERMISSIONS[0])
            model.startNeed = NavStart.Need.PRECISE_LOCATION
        }
    }
    ask[0] = { launcher.launch(PhoneGeo.PERMISSIONS) }

    // Avvia appena premuto
    LaunchedEffect(model.start) { if (model.startNeed == null && model.start?.termsAsked == false) advance() }
    // Ritorno dalle impostazioni: se quello che mancava adesso c'è, si va avanti da soli
    LaunchedEffect(tick) {
        val r = model.start
        val n = model.startNeed
        if (r != null && (n == NavStart.Need.LOCATION_ON || n == NavStart.Need.PRECISE_LOCATION) && need(r) != n) {
            model.startNeed = null
            advance()
        }
    }

    // Scheda lasciata con un dialogo aperto o i termini in arrivo: non parte più niente. La piega invece continua
    DisposableEffect(Unit) { onDispose { if (!activity.isChangingConfigurations) model.clearStart() } }

    val cancel = { model.clearStart() }
    when (model.startNeed) {
        NavStart.Need.KEY -> StartDialog("Navigazione non disponibile", "Questa versione dell'app non può navigare.", "Ok", cancel, null, cancel)
        NavStart.Need.PRECISE_LOCATION -> StartDialog(
            "Serve la posizione precisa",
            if (denied) "Android non la chiede più: apri le impostazioni dell'app, Autorizzazioni, Posizione, e accendi \"Usa posizione precisa\"."
            else "Senza, il navigatore non sa in quale strada sei.",
            if (denied) "Apri le impostazioni" else "Concedi",
            { if (denied) openAppSettings(ctx) else launcher.launch(PhoneGeo.PERMISSIONS) }, "Annulla", cancel,
        )
        NavStart.Need.LOCATION_ON -> StartDialog(
            "La posizione del telefono è spenta", "Accendila per partire.", "Accendi", { openLocationSettings(ctx) }, "Annulla", cancel,
        )
        NavStart.Need.CHANGE_DESTINATION -> StartDialog(
            "Cambiare destinazione?", navigatingTo()?.let { "Stai andando a $it." } ?: "C'è già una navigazione in corso.", "Cambia",
            {
                // Il cambio di richiesta fa ripartire i controlli
                model.startNeed = null
                model.start = model.start?.copy(changeConfirmed = true)
            },
            "Annulla", cancel,
        )
        else -> {}
    }
}

@Composable
private fun StartDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, dismiss: String?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.bgMid,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = dismiss?.let { { TextButton(onClick = onDismiss) { Text(it) } } },
    )
}

// ── Sviluppo ──────────────────────────────────────────────────────────────

/** Simula il viaggio fin qui, dalla partenza scelta in Sviluppo nelle impostazioni della navigazione. */
@Composable
private fun SimulateHere(target: NavTarget, model: NavSearchModel, nav: AppNavigator) {
    val ctx = LocalContext.current
    val prefs = remember { NavPrefs(ctx) }
    val favorites by model.favorites.state.collectAsState()
    val origin = simOrigin(favorites.items, prefs.simOriginId)
    val d = target.destination()
    if (origin == null || d == null) {
        Note("Per simulare serve un preferito da cui partire.")
        return
    }
    OutlinedButton(onClick = {
        prefs.travelMode = model.mode
        Nav.simulateFromPhone(ctx, NavSimulation(d, model.mode, origin.point, prefs.simulationSpeed))
        nav.home()
    }) { Text("Simula da ${origin.name} (x${prefs.simulationSpeed.toInt()})") }
}
