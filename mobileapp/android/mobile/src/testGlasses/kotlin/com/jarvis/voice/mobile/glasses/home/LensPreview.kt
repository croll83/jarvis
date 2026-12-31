package com.jarvis.voice.mobile.glasses.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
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
 * nativi del DAT non girano in JVM, quindi misure, caratteri e disegno delle icone ([ICONE_LENTE])
 * sono inventati. Testi, ordine, fuoco, righe visibili e quale icona sono invece quelli veri. Se tutto sta nei 600 px lo dice solo la prova C1.
 */
@Composable
internal fun LensPreview(card: LensCard) {
    BoxWithConstraints(Modifier.fillMaxWidth().background(Color.Black)) {
        val scale = maxWidth / 600.dp
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density * scale)) {
            Column(Modifier.size(600.dp).padding(8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.fillMaxWidth().background(Color(0xFF23262B), RoundedCornerShape(28.dp)).padding(20.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icona(card.iconKey.ifEmpty { if (card.icon == LensIcon.ERROR) HomeCards.ICON_WARNING else "" }, Color.White)
                        Text(card.title, color = Color.White, fontSize = 32.sp)
                    }
                    if (card.body.isNotEmpty() && card.kind != LensCard.Kind.LIST) Text(card.body, color = Color.White, fontSize = 26.sp)
                    if (card.meta.isNotEmpty()) Text(card.meta, color = Color(0xFFB0B5BD), fontSize = 22.sp)
                }
                if (card.kind == LensCard.Kind.CONFIRM) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Tasto("X", "Annulla", card.focus == ConfirmFocus.CANCEL, Modifier.weight(1f))
                        Tasto("CHECKMARK", card.actionLabel.ifEmpty { "Conferma" }, card.focus == ConfirmFocus.CONFIRM, Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        card.items.forEachIndexed { i, v -> Tasto(card.itemIcons[i], v, i == card.focus, Modifier.fillMaxWidth(), card.itemOff[i]) }
                    }
                    Tasto(if (card.backLabel) "ARROW_LEFT" else "X", card.closeLabel, card.focus == card.items.size, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun Tasto(icon: String, label: String, focused: Boolean, modifier: Modifier, off: Boolean = false) {
    val forma = RoundedCornerShape(36.dp)
    val colore = if (focused) Color.Black else Color.White
    // Spenta e senza fuoco: solo il bordo (ButtonStyle.OUTLINE)
    val sfondo = if (off && !focused) Modifier.border(2.dp, Color(0xFF6A707A), forma) else Modifier.background(if (focused) Color.White else Color(0xFF3A3F47), forma)
    Row(
        modifier.height(72.dp).then(sfondo).padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icona(icon, colore)
        Text(label, color = colore, fontSize = 26.sp, maxLines = 1)
    }
}

/** Disegno dell'icona [name]; un nome senza disegno è un errore del test, non un vuoto. */
@Composable
private fun Icona(name: String, color: Color) {
    if (name.isEmpty()) return
    val path = remember(name) { PathParser().parsePathString(ICONE_LENTE.getValue(name)).toPath() }
    Canvas(Modifier.size(36.dp)) { scale(size.width / 24f, Offset.Zero) { drawPath(path, color) } }
}
