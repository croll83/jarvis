package com.jarvis.voice.mobile.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.R

/*
 * Pezzi comuni delle schermate (DESIGN-ux-app.md 4.2). FIRME FISSATE: le usano il guscio e la
 * navigazione. Bersagli di almeno 48 dp, altezze minime e mai fisse (caratteri ingranditi).
 */

/**
 * Interlinea in proporzione al carattere. Quella di Material3 (24 sp fissi) allunga di un terzo i
 * testi piccoli delle opzioni. Sta alla radice delle due Activity e vale per ogni [Text] dentro.
 */
@Composable
fun JarvisText(content: @Composable () -> Unit) {
    ProvideTextStyle(TextStyle(lineHeight = 1.35.em, letterSpacing = 0.2.sp), content)
}

/** Tema dell'app: colori di [JarvisColors] e testi di [JarvisText]. Uno solo per tutte le Activity. */
@Composable
fun JarvisTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = JarvisColors.cyan,
            onPrimary = Color(0xFF04141C),
            secondary = JarvisColors.purple,
            background = JarvisColors.bgTop,
            surface = JarvisColors.bgMid,
            onSurface = JarvisColors.textPrimary,
            onBackground = JarvisColors.textPrimary,
        ),
    ) { JarvisText(content) }
}

/** Testata di una schermata interna: freccia Indietro, titolo, azioni a destra. */
@Composable
fun ScreenHeader(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Indietro", tint = JarvisColors.textPrimary)
        }
        Text(
            title,
            color = JarvisColors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 22.sp,
            modifier = Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
        )
        actions()
    }
}

/** Larghezza massima delle schermate di opzioni. */
private val PAGE_WIDTH = 640.dp

/**
 * Schermata di opzioni a tutta finestra: testata ferma, contenuto che scorre al centro (al più 640
 * dp), [bottomBar] in fondo. Margini di sistema e tastiera sono già compresi.
 */
@Composable
fun SettingsPage(
    title: String,
    onBack: () -> Unit,
    scroll: ScrollState = rememberScrollState(),
    bottomBar: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = PAGE_WIDTH + 40.dp).fillMaxSize()) {
            ScreenHeader(title, onBack, Modifier.padding(horizontal = 8.dp))
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(horizontal = 20.dp),
            ) {
                content()
                Spacer(Modifier.height(24.dp))
            }
            bottomBar()
        }
    }
}

/** Gruppo di impostazioni sempre aperto: titolo e contenuto in un pannello. */
@Composable
fun SettingsGroup(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().padding(vertical = 6.dp)
            .clip(RoundedCornerShape(18.dp)).background(JarvisColors.panel).padding(14.dp),
    ) {
        Text(
            title,
            color = JarvisColors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
            modifier = Modifier.padding(bottom = 6.dp).semantics { heading() },
        )
        content()
    }
}

/**
 * Gruppo che si apre e si chiude col tocco sul titolo; chiuso mostra solo [summary]. Aperto o
 * chiuso sopravvive alla piega del telefono. [key] distingue i gruppi con lo stesso titolo.
 */
@Composable
fun CollapsibleGroup(
    title: String,
    summary: String = "",
    initiallyOpen: Boolean = false,
    titleColor: Color = JarvisColors.textPrimary,
    key: String = title,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    var open by rememberSaveable(key) { mutableStateOf(initiallyOpen) }
    Column(
        modifier.fillMaxWidth().padding(vertical = 6.dp)
            .clip(RoundedCornerShape(18.dp)).background(JarvisColors.panel),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .clickable(role = Role.Button, onClickLabel = if (open) "Chiudi" else "Apri") { open = !open }
                .semantics { stateDescription = if (open) "Aperto" else "Chiuso" }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title, color = titleColor, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                    modifier = Modifier.semantics { heading() },
                )
                if (summary.isNotEmpty()) Text(summary, color = JarvisColors.textMuted, fontSize = 13.sp)
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                painterResource(R.drawable.ic_expand_more), contentDescription = null,
                tint = JarvisColors.textMuted, modifier = Modifier.rotate(if (open) 180f else 0f),
            )
        }
        AnimatedVisibility(open) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), content = content)
        }
    }
}

/** Interruttore: tutta la riga si tocca. */
@Composable
fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = JarvisColors.textPrimary, fontSize = 15.sp)
            if (subtitle.isNotEmpty()) Text(subtitle, color = JarvisColors.textMuted, fontSize = 13.sp)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(start = 12.dp))
    }
}

/** Una scelta fra più voci: tutta la riga si tocca. */
@Composable
fun ChoiceRow(title: String, subtitle: String = "", selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(end = 10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = JarvisColors.textPrimary, fontSize = 15.sp)
            if (subtitle.isNotEmpty()) Text(subtitle, color = JarvisColors.textMuted, fontSize = 13.sp)
        }
    }
}
