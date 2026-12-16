package com.jarvis.voice.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.GlassesBridgeProvider
import com.jarvis.voice.mobile.ws.DialogTurn
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Da dove arriva un turno dello storico. */
internal enum class TurnSource(val label: String) {
    PHONE("telefono"),
    WATCH("orologio"),
    GLASSES("occhiali"),
}

internal data class SourcedTurn(val turn: DialogTurn, val source: TurnSource)

/** Turni in lista al massimo (ogni dispositivo ne tiene 50, `JarvisController.MAX_HISTORY`). */
internal const val MAX_MERGED_HISTORY = 100

/** Storico unico dei tre dispositivi, in ordine di tempo, i più recenti in fondo. */
internal fun mergeHistory(
    phone: List<DialogTurn>,
    watch: List<DialogTurn>,
    glasses: List<DialogTurn>,
    max: Int = MAX_MERGED_HISTORY,
): List<SourcedTurn> =
    (phone.map { SourcedTurn(it, TurnSource.PHONE) } +
        watch.map { SourcedTurn(it, TurnSource.WATCH) } +
        glasses.map { SourcedTurn(it, TurnSource.GLASSES) })
        .sortedBy { it.turn.ts }
        .takeLast(max)

private val HOUR = DateTimeFormatter.ofPattern("HH:mm", Locale.ITALY)
private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ITALY)

/** Quando, in parole: "oggi 14:02", "ieri 21:10", "12 dic 08:30". */
internal fun turnWhen(ts: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
    val t = Instant.ofEpochMilli(ts).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val day = when (t.toLocalDate()) {
        today -> "oggi"
        today.minusDays(1) -> "ieri"
        else -> DAY.format(t)
    }
    return "$day ${HOUR.format(t)}"
}

/** Storico a tutta schermata, per il telefono stretto: a Fold aperto sta già accanto al volto. */
@Composable
internal fun HistoryScreen(nav: AppNavigator) {
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
            ScreenHeader("Conversazione", onBack = { nav.back() }, Modifier.padding(horizontal = 8.dp))
            HistoryPane(Modifier.fillMaxSize().padding(horizontal = 20.dp), title = false)
        }
    }
}

/**
 * Storico unificato: turni del telefono, dell'orologio e degli occhiali (solo build "glasses"), in
 * ordine di tempo. Sta solo in memoria: alla chiusura dell'app si svuota, e lo dice.
 */
@Composable
internal fun HistoryPane(modifier: Modifier = Modifier, title: Boolean = true) {
    val phone by JarvisRuntime.controller.history.collectAsState()
    val watch by JarvisRuntime.relayController.history.collectAsState()
    val glasses by GlassesBridgeProvider.bridge.history.collectAsState()
    val merged = remember(phone, watch, glasses) { mergeHistory(phone, watch, glasses) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (merged.size - 1).coerceAtLeast(0))
    // L'ultimo turno, non il numero: con la lista piena il numero non cambia più
    LaunchedEffect(merged.lastOrNull()) {
        if (merged.isNotEmpty()) listState.animateScrollToItem(merged.size - 1)
    }
    Column(modifier) {
        if (title) {
            Text(
                "Conversazione", color = JarvisColors.textPrimary,
                fontWeight = FontWeight.Bold, fontSize = 20.sp,
                modifier = Modifier.semantics { heading() },
            )
        }
        Text("Resta finché Jarvis è aperto", color = JarvisColors.textMuted, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
        if (merged.isEmpty()) {
            Text(
                "Nessuna conversazione ancora.\n" +
                    if (title) "Tocca il volto e parla." else "Torna alla home, tocca il volto e parla.",
                color = JarvisColors.textMuted, fontSize = 15.sp,
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(merged) { TurnCard(it) }
                item { Spacer(Modifier.height(4.dp)) }
            }
        }
    }
}

@Composable
private fun TurnCard(item: SourcedTurn) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(JarvisColors.panel)
            .semantics(mergeDescendants = true) {}
            .padding(14.dp),
    ) {
        Text(
            "${turnWhen(item.turn.ts)} · ${item.source.label}",
            color = JarvisColors.textMuted, fontSize = 12.sp,
        )
        item.turn.user?.let { Line("TU", it, JarvisColors.cyan) }
        item.turn.jarvis?.let { Line("JARVIS", it, JarvisColors.green) }
    }
}

@Composable
private fun Line(who: String, text: String, color: Color) {
    Spacer(Modifier.height(8.dp))
    Text(who, color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
    Text(text, color = JarvisColors.textPrimary, fontSize = 15.sp)
}
