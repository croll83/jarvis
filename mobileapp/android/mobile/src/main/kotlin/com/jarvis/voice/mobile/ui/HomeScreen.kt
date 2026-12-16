package com.jarvis.voice.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.GlassesBridgeProvider
import com.jarvis.voice.shared.HeadState

/**
 * Home (DESIGN-ux-app.md 5.1 e 5.2). Schermo largo (Fold aperto, tablet): due pannelli, storico a
 * sinistra e volto a destra. Stretto: solo il volto, e lo storico si apre col suo tasto.
 */
@Composable
internal fun ResponsiveHome(wide: Boolean, nav: AppNavigator, micDenied: Boolean, onFixPermission: () -> Unit) {
    if (wide) {
        Row(Modifier.fillMaxSize().safeDrawingPadding()) {
            HistoryPane(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 20.dp, vertical = 16.dp))
            Box(Modifier.width(1.dp).fillMaxHeight().background(JarvisColors.panelBorder))
            HomeScreen(Modifier.weight(1.1f).fillMaxHeight(), nav, historyButton = false, micDenied, onFixPermission)
        }
    } else {
        HomeScreen(Modifier.fillMaxSize().safeDrawingPadding(), nav, historyButton = true, micDenied, onFixPermission)
    }
}

@Composable
private fun HomeScreen(
    modifier: Modifier,
    nav: AppNavigator,
    historyButton: Boolean,
    micDenied: Boolean,
    onFixPermission: () -> Unit,
) {
    Column(modifier) {
        // Il volto sta al centro dello spazio che resta; se l'altezza non basta (caratteri grandi,
        // telefono in orizzontale, schermo diviso) scorre tutto e niente si sovrappone
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                HomeBar(nav, historyButton)
                // Navigazione (solo build "glasses"): casella "Dove andiamo?", preferiti, navigazione in corso
                GlassesBridgeProvider.bridge.HomeTop(Modifier.fillMaxWidth().padding(horizontal = 20.dp), nav)
                Spacer(Modifier.weight(1f))
                FaceAndState()
                // Occhiali Meta (solo build "glasses")
                GlassesBridgeProvider.bridge.HomeActions(Modifier.padding(top = 18.dp))
                Spacer(Modifier.height(16.dp))
                Spacer(Modifier.weight(1f))
            }
        }
        if (micDenied) MicDeniedBanner(onFixPermission)
    }
}

/** Barra superiore: nome, storico (solo schermo stretto), impostazioni. */
@Composable
private fun HomeBar(nav: AppNavigator, historyButton: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "JARVIS",
            color = JarvisColors.textPrimary,
            fontWeight = FontWeight.Bold,
            fontSize = 22.sp,
            letterSpacing = 4.sp,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        if (historyButton) {
            IconButton(onClick = { nav.open(AppRoutes.HISTORY) }) {
                Icon(
                    painterResource(R.drawable.ic_history),
                    contentDescription = "Conversazione",
                    tint = JarvisColors.textMuted,
                )
            }
        }
        IconButton(onClick = { nav.open(AppRoutes.SETTINGS) }) {
            Icon(
                painterResource(R.drawable.ic_settings),
                contentDescription = "Impostazioni",
                tint = JarvisColors.textMuted,
            )
        }
    }
}

/** Volto, stato del turno e, durante una live, le due voci e la chiusura. */
@Composable
private fun FaceAndState() {
    val controller = JarvisRuntime.controller
    val state by controller.state.collectAsState()
    val amplitude by controller.amplitude.collectAsState()
    val errorMsg by controller.statusMessage.collectAsState()
    val liveHub by controller.liveHub.collectAsState()
    val jarvisLevel by controller.jarvisLevel.collectAsState()

    RiveFace(
        state = state,
        amplitude = amplitude,
        onTap = {
            controller.relayMode = false
            GlassesBridgeProvider.bridge.beforePhoneTurn()
            controller.onTap()
        },
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = when {
            liveHub -> "Sessione live: parla quando vuoi"
            state == HeadState.ERROR && !errorMsg.isNullOrBlank() -> errorMsg!!
            else -> state.label()
        },
        color = state.labelColor(),
        fontSize = 17.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 28.dp),
    )
    // Sessione live hub (full-duplex): corsie JARVIS/TU + chiusura esplicita.
    if (liveHub) {
        Spacer(Modifier.height(14.dp))
        Text("● LIVE", color = JarvisColors.red, fontSize = 12.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Spacer(Modifier.height(8.dp))
        LiveLanes(
            jarvisLevel = jarvisLevel,
            userLevel = amplitude,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedButton(onClick = { controller.endLiveSession() }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Termina sessione")
        }
    }
}

/** Permesso microfono negato: senza mic l'app non può funzionare. */
@Composable
private fun MicDeniedBanner(onFixPermission: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().padding(20.dp)
            .clip(RoundedCornerShape(14.dp)).background(JarvisColors.red.copy(alpha = 0.16f))
            .selectable(selected = false, onClick = onFixPermission).padding(16.dp),
    ) {
        Text(
            "Permesso microfono negato. Tocca per abilitarlo nelle impostazioni di sistema.",
            color = JarvisColors.red, fontSize = 14.sp,
        )
    }
}

private fun HeadState.label(): String = when (this) {
    HeadState.IDLE -> "Tocca il volto per parlare"
    HeadState.CONNECTING -> "Connessione…"
    HeadState.LISTENING -> "Ti ascolto…"
    HeadState.THINKING -> "Sto pensando…"
    HeadState.SPEAKING -> "Rispondo…"
    HeadState.ERROR -> "Connessione persa"
}

private fun HeadState.labelColor(): Color = when (this) {
    HeadState.ERROR -> JarvisColors.red
    HeadState.IDLE -> JarvisColors.textMuted
    HeadState.CONNECTING -> JarvisColors.gold
    else -> JarvisColors.cyanSoft
}
