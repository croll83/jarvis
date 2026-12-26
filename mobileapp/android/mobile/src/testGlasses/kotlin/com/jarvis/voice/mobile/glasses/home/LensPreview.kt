package com.jarvis.voice.mobile.glasses.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.glasses.ConfirmFocus
import com.jarvis.voice.glasses.HomeCards
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.glasses.LensIcon

/**
 * Una card del menu Casa come la disegna GlassesSession.render, ma APPROSSIMATA: i componenti
 * nativi del DAT non girano in JVM, quindi misure, caratteri e icone sono inventati. Testi, ordine,
 * fuoco e righe visibili sono invece quelli veri. Se tutto sta nei 600 px lo dice solo la prova C1.
 */
@Composable
internal fun LensPreview(card: LensCard) {
    BoxWithConstraints(Modifier.fillMaxWidth().background(Color.Black)) {
        val scale = maxWidth / 600.dp
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density * scale)) {
            Column(Modifier.size(600.dp).padding(8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.fillMaxWidth().background(Color(0xFF23262B), RoundedCornerShape(28.dp)).padding(20.dp)) {
                    val icon = GLIFI[card.iconKey] ?: if (card.icon == LensIcon.ERROR) "⚠" else null
                    Text(listOfNotNull(icon, card.title).joinToString("  "), color = Color.White, fontSize = 32.sp)
                    if (card.body.isNotEmpty() && card.kind != LensCard.Kind.LIST) Text(card.body, color = Color.White, fontSize = 26.sp)
                    if (card.meta.isNotEmpty()) Text(card.meta, color = Color(0xFFB0B5BD), fontSize = 22.sp)
                }
                if (card.kind == LensCard.Kind.CONFIRM) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Tasto("✕", "Annulla", card.focus == ConfirmFocus.CANCEL, Modifier.weight(1f))
                        Tasto("✓", "Conferma", card.focus == ConfirmFocus.CONFIRM, Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        card.items.forEachIndexed { i, v -> Tasto(GLIFI[card.itemIcons[i]], v, i == card.focus, Modifier.fillMaxWidth()) }
                    }
                    Tasto(if (card.backLabel) "←" else "✕", card.closeLabel, card.focus == card.items.size, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun Tasto(icon: String?, label: String, focused: Boolean, modifier: Modifier) {
    Row(
        modifier.height(72.dp).background(if (focused) Color.White else Color(0xFF3A3F47), RoundedCornerShape(36.dp)).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(listOfNotNull(icon, label).joinToString("  "), color = if (focused) Color.Black else Color.White, fontSize = 26.sp, maxLines = 1)
    }
}

private val GLIFI = mapOf(
    HomeCards.ICON_HOME to "⌂", HomeCards.ICON_PAGE to "›", HomeCards.ICON_LIGHT to "●", HomeCards.ICON_HEATER to "♨",
    HomeCards.ICON_SCENE to "★", HomeCards.ICON_CLOSED to "▣", HomeCards.ICON_OPEN to "▢", HomeCards.ICON_READING to "ⓘ",
    HomeCards.ICON_WARNING to "⚠", HomeCards.ICON_BUSY to "◷",
)
