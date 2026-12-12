package com.jarvis.voice.mobile.glasses

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    Box(
        Modifier.size(34.dp).clip(CircleShape).background(color.copy(alpha = 0.18f)),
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
    Text(text, color = color, fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp))
}

@Composable
fun Hint(text: String) {
    Text(text, color = JarvisColors.textMuted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
}
