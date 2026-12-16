package com.jarvis.voice.mobile.glasses

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.jarvis.voice.glasses.GlassesLinkState
import com.jarvis.voice.glasses.Registration
import com.jarvis.voice.mobile.R
import com.jarvis.voice.mobile.ui.JarvisColors

/** Pallino di stato: OK verde, KO rosso, da verificare oro, informazione grigio. */
@Composable
fun StateBadge(state: CheckState) {
    val (label, color) = when (state) {
        CheckState.OK -> "OK" to JarvisColors.green
        CheckState.KO -> "KO" to JarvisColors.red
        CheckState.UNKNOWN -> "?" to JarvisColors.gold
        CheckState.INFO -> "i" to JarvisColors.textMuted
    }
    val spoken = when (state) {
        CheckState.OK -> "A posto"
        CheckState.KO -> "Da sistemare"
        CheckState.UNKNOWN -> "Da controllare"
        CheckState.INFO -> "Informazione"
    }
    Box(
        Modifier.sizeIn(minWidth = 34.dp, minHeight = 34.dp).clip(CircleShape).background(color.copy(alpha = 0.18f))
            .clearAndSetSemantics { contentDescription = spoken },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = color, fontWeight = FontWeight.Bold, fontSize = 12.sp)
    }
}

/**
 * Un controllo dell'onboarding: stato, titolo, spiegazione (come si fa / perché è KO) e azioni
 * (riprova, apri la schermata giusta, conferma a mano).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CheckCard(
    state: CheckState,
    title: String,
    detail: String,
    actions: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp)).background(JarvisColors.panel).padding(12.dp),
    ) {
        StateBadge(state)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = JarvisColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            if (detail.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(detail, color = JarvisColors.textMuted, fontSize = 13.sp)
            }
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        }
    }
}

@Composable
fun SectionTitle(text: String, color: Color = JarvisColors.textPrimary) {
    Text(text, color = color, fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp).semantics { heading() })
}

@Composable
fun Hint(text: String) {
    Text(text, color = JarvisColors.textMuted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
}

/** Sottotitolo dentro un gruppo di impostazioni. */
@Composable
fun GroupLabel(text: String) {
    Text(
        text, color = JarvisColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
        modifier = Modifier.padding(top = 12.dp, bottom = 2.dp).semantics { heading() },
    )
}

/**
 * Pulsante grande delle impostazioni: icona in un quadrato colorato, titolo, riga di stato e
 * freccia. [stacked] = icona sopra e testi sotto, per tre pulsanti affiancati.
 */
@Composable
fun NavTile(
    icon: Int,
    color: Color,
    title: String,
    status: String,
    modifier: Modifier = Modifier,
    stacked: Boolean = false,
    onClick: () -> Unit,
) {
    val box = modifier.heightIn(min = 64.dp).clip(RoundedCornerShape(16.dp)).background(color.copy(alpha = 0.10f))
        .border(1.dp, color.copy(alpha = 0.28f), RoundedCornerShape(16.dp))
        .clickable(role = Role.Button, onClick = onClick).padding(12.dp)
    val badge: @Composable () -> Unit = {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.22f)),
            contentAlignment = Alignment.Center,
        ) { Icon(painterResource(icon), contentDescription = null, tint = color, modifier = Modifier.size(24.dp)) }
    }
    val arrow: @Composable () -> Unit = {
        Icon(painterResource(R.drawable.ic_gl_chevron), contentDescription = null, tint = JarvisColors.textMuted)
    }
    val texts: @Composable () -> Unit = {
        // Affiancati, "Impostazioni navigazione" sta su una riga come gli altri due
        Text(title, color = JarvisColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = if (stacked) 14.sp else 15.sp, letterSpacing = 0.sp)
        if (status.isNotEmpty()) Text(status, color = JarvisColors.textMuted, fontSize = 13.sp)
    }
    if (stacked) {
        Column(box) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                badge()
                Spacer(Modifier.weight(1f))
                arrow()
            }
            Spacer(Modifier.height(8.dp))
            texts()
        }
    } else {
        Row(box.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            badge()
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) { texts() }
            Spacer(Modifier.width(8.dp))
            arrow()
        }
    }
}

/** Stato degli occhiali in una riga, per la card delle impostazioni. */
internal fun glassesStatusLine(registration: Registration, link: GlassesLinkState?, batteryPct: Int?): String = when (registration) {
    Registration.REGISTERED -> when (link) {
        GlassesLinkState.CONNECTED -> "Collegati" + (batteryPct?.takeIf { it in 0..100 }?.let { ", batteria $it%" } ?: "")
        GlassesLinkState.CONNECTING -> "In collegamento..."
        else -> "Non collegati"
    }
    Registration.REGISTERING -> "Registrazione in corso..."
    Registration.UNREGISTERING -> "Annullo la registrazione..."
    Registration.AVAILABLE -> "Da configurare"
    Registration.UNAVAILABLE -> "Meta AI non è pronta: apri la configurazione guidata"
    Registration.UNKNOWN -> "Stato non ancora disponibile"
}

/** Riga di stato del pulsante "Configurazione guidata". [step] parte da 0. */
internal fun wizardStatus(done: Boolean, step: Int, steps: Int): String = when {
    done -> "Completata"
    step <= 0 -> "Da fare"
    else -> "Da finire, passo ${step.coerceAtMost(steps - 1) + 1} di $steps"
}

/** Cresce a ogni ritorno sulla schermata: per rileggere quello che non avvisa da solo (preferenze, permessi). */
@Composable
fun rememberResumeTick(): Int {
    val owner = LocalContext.current as? LifecycleOwner ?: return 0
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(o)
        onDispose { owner.lifecycle.removeObserver(o) }
    }
    return tick
}
