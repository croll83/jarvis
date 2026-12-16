package com.jarvis.voice.mobile.glasses.nav.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.glasses.GlassesSession
import com.jarvis.voice.glasses.LensNavMode
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.NavNotification
import com.jarvis.voice.mobile.glasses.nav.Nav
import com.jarvis.voice.mobile.glasses.nav.NavError
import com.jarvis.voice.mobile.glasses.nav.NavFavorite
import com.jarvis.voice.mobile.glasses.nav.NavPrefs
import com.jarvis.voice.mobile.glasses.nav.NavState
import com.jarvis.voice.mobile.glasses.nav.NavTarget
import com.jarvis.voice.mobile.glasses.nav.NavText
import com.jarvis.voice.mobile.glasses.rememberResumeTick
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ui.JarvisColors

/** Margine laterale: lo mette chi disegna, così i preferiti scorrono fino al bordo dello schermo. */
private val SIDE = 20.dp

/** Preferiti mostrati nella home. */
private const val HOME_FAVORITES = 6

/**
 * Parte della navigazione nella home (DESIGN-ux-app.md 5.1): casella "Dove andiamo?", poi i primi
 * preferiti oppure la navigazione in corso. Da qui non parte nessuna richiesta a Google.
 */
@Composable
internal fun NavHomeTop(modifier: Modifier, nav: AppNavigator) {
    val ctx = LocalContext.current
    val model = navModel()
    val engine = remember { Nav.engine(ctx) }
    val state by engine.state.collectAsState()
    val favorites by model.favorites.state.collectAsState()
    val resume = rememberResumeTick()
    var dismissed by remember { mutableIntStateOf(0) }
    val idle = state is NavState.Idle
    val interrupted = remember(idle, resume, dismissed) { if (idle) engine.interrupted() else null }

    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = SIDE).fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(28.dp)).background(JarvisColors.panel)
                .border(1.dp, JarvisColors.panelBorder, RoundedCornerShape(28.dp))
                .clickable(role = Role.Button, onClickLabel = "Cerca un posto") {
                    model.resetSearch()
                    nav.open(NavUi.SEARCH)
                }
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(painterResource(R.drawable.ic_nav_search), contentDescription = null, tint = JarvisColors.cyan)
            Text("Dove andiamo?", color = JarvisColors.textMuted, fontSize = 16.sp)
        }
        Spacer(Modifier.height(8.dp))
        when {
            interrupted != null -> Banner("La navigazione si è interrotta", "Puoi riprenderla da dove sei adesso.", "") {
                Button(onClick = { Nav.startFromPhone(ctx, interrupted.destination, interrupted.mode) }) { Text("Riprendi") }
                OutlinedButton(onClick = {
                    engine.dismissInterrupted()
                    NavNotification.cancelInterrupted(ctx)
                    dismissed++
                }) { Text("Dimentica") }
            }
            !idle -> Running(state, nav) { engine.stop() }
            else -> Favorites(favorites.items.take(HOME_FAVORITES)) { f ->
                model.resetSearch()
                model.open(NavTarget.of(f), fromSearch = false)
                nav.open(NavUi.PLACE)
            }
        }
    }
}

@Composable
private fun Favorites(list: List<NavFavorite>, onOpen: (NavFavorite) -> Unit) {
    if (list.isEmpty()) return
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = SIDE), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        list.forEach { f ->
            Row(
                Modifier.heightIn(min = 48.dp).widthIn(max = 220.dp).clip(RoundedCornerShape(24.dp)).background(JarvisColors.panel)
                    .clickable(role = Role.Button, onClickLabel = "Apri") { onOpen(f) }.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(painterResource(f.type.icon()), contentDescription = null, tint = f.type.color(), modifier = Modifier.size(20.dp))
                Text(f.name, color = JarvisColors.textPrimary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Navigazione in corso, arrivata o non riuscita. */
@Composable
private fun Running(state: NavState, nav: AppNavigator, onStop: () -> Unit) {
    val lens = lensLine()
    when (state) {
        NavState.Idle -> {}
        is NavState.Routing -> Banner("Calcolo il percorso verso ${state.destinationLabel}" + sim(state.simulated), "", "", state.travelMode.icon()) {
            StopButton(onStop)
        }
        is NavState.Guiding -> Banner(
            "Verso ${state.destinationLabel}" + sim(state.simulated),
            if (state.rerouting) "Ricalcolo il percorso"
            else NavText.remaining(state.remainingTimeS, state.remainingDistanceM, state.etaEpochMs?.let(::clock).orEmpty()),
            lens, state.travelMode.icon(),
        ) {
            StopButton(onStop)
            LensButton()
        }
        is NavState.Arrived -> Banner("Sei arrivato a ${state.destinationLabel}", "", "") {
            OutlinedButton(onClick = onStop) { Text("Chiudi") }
        }
        is NavState.Error -> Banner("La navigazione non è partita", state.message, "", color = JarvisColors.red) {
            if (state.error == NavError.TERMS_NOT_ACCEPTED || state.error == NavError.LOCATION_PERMISSION) {
                Button(onClick = { nav.open(NavUi.SETTINGS) }) { Text("Sistema") }
            }
            OutlinedButton(onClick = onStop) { Text("Chiudi") }
        }
    }
}

private fun sim(simulated: Boolean) = if (simulated) " (simulata)" else ""

@Composable
private fun StopButton(onStop: () -> Unit) {
    Button(onClick = onStop, colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.red, contentColor = Color.White)) { Text("Ferma") }
}

/** Dove si vede la mappa adesso, dallo stato vero della lente. */
@Composable
private fun lensLine(): String {
    val ctx = LocalContext.current
    val prefs = remember { NavPrefs(ctx) }
    val attached by GlassesLink.attached.collectAsState()
    val voiceOnly by GlassesLink.navVoiceOnly.collectAsState()
    val note by GlassesLink.navLensNote.collectAsState()
    val lens by GlassesLink.session.status.collectAsState()
    return navLensText(attached && glassesConnected(), voiceOnly, note, lens, prefs.lensMode)
}

/** Riga della lente nel riquadro della navigazione. Pura. */
internal fun navLensText(
    connected: Boolean, voiceOnly: Boolean, note: String?, lens: GlassesSession.Status, mode: LensNavMode,
): String = when {
    !connected -> "Occhiali non collegati"
    voiceOnly -> "Solo voce: mappa tolta dalla lente"
    note != null -> note
    lens == GlassesSession.Status.FAILED -> "Lente non disponibile"
    lens == GlassesSession.Status.PAUSED -> "Lente in pausa"
    // Fra una svolta e l'altra la lente è spenta apposta
    mode == LensNavMode.MANEUVERS_ONLY -> "Mappa sulla lente vicino alle svolte"
    lens == GlassesSession.Status.READY -> "Mappa sulla lente"
    lens == GlassesSession.Status.OPENING || lens == GlassesSession.Status.RECONNECTING -> "Apro la mappa sulla lente..."
    lens == GlassesSession.Status.WAITING_DEVICE -> "Aspetto gli occhiali"
    else -> "Lente spenta in questo momento"
}

@Composable
private fun LensButton() {
    val attached by GlassesLink.attached.collectAsState()
    val voiceOnly by GlassesLink.navVoiceOnly.collectAsState()
    val note by GlassesLink.navLensNote.collectAsState()
    if (!attached) return
    if (voiceOnly || note != null) OutlinedButton(onClick = { GlassesLink.resumeNavLens() }) { Text("Riprendi lente") }
    else OutlinedButton(onClick = { GlassesLink.navVoiceOnlyOn() }) { Text("Solo voce") }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Banner(
    title: String,
    line: String,
    note: String,
    icon: Int = R.drawable.ic_nav_place,
    color: Color = JarvisColors.cyan,
    buttons: @Composable () -> Unit,
) {
    Column(
        Modifier.padding(horizontal = SIDE).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(JarvisColors.panel)
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(18.dp)).padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundIcon(icon, color)
            Column(Modifier.weight(1f)) {
                Text(title, color = JarvisColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (line.isNotEmpty()) Text(line, color = JarvisColors.textPrimary, fontSize = 15.sp)
                if (note.isNotEmpty()) Text(note, color = JarvisColors.textMuted, fontSize = 13.sp)
            }
        }
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) { buttons() }
    }
}
