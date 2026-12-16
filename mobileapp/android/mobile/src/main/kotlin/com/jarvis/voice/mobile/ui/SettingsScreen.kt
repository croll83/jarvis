package com.jarvis.voice.mobile.ui

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import com.jarvis.voice.mobile.config.JarvisConfig
import com.jarvis.voice.mobile.glasses.GlassesBridgeProvider

/**
 * Impostazioni dell'app (DESIGN-ux-app.md 5.6): per prima la card degli occhiali con i suoi
 * pulsanti (build "glasses"), poi collegamento, conversazione, orologio e Avanzate. Alla prima
 * configurazione il collegamento viene prima di tutto.
 */
@Composable
internal fun SettingsScreen(config: JarvisConfig, nav: AppNavigator) {
    val context = LocalContext.current
    val draft = remember(context) {
        ViewModelProvider(context as ComponentActivity)[SettingsDraft::class.java]
            .apply { open(ConfigSettingsStore(config)) }
    }
    val v = draft.values
    val firstSetup = remember { !config.isConfigured }
    var asking by rememberSaveable { mutableStateOf(false) }

    val leave = { if (draft.hasChanges) asking = true else nav.back() }
    val save = {
        draft.save().also { ok ->
            if (ok) Toast.makeText(context, "Impostazioni salvate", Toast.LENGTH_SHORT).show()
        }
    }
    BackHandler(draft.hasChanges) { asking = true }

    SettingsPage(
        title = "Impostazioni",
        onBack = leave,
        bottomBar = {
            if (draft.hasChanges) {
                SaveBar(
                    error = if (draft.minutesWrong) "In Avanzate, \"Resta collegato\": scrivi almeno 1 minuto" else null,
                    onCancel = if (firstSetup) null else ({ draft.cancel() }),
                    onSave = { if (save() && firstSetup && config.isConfigured) nav.home() },
                )
            }
        },
    ) {
        // Occhiali Meta e navigazione (solo build "glasses"): prima di tutto il resto
        if (!firstSetup) GlassesBridgeProvider.bridge.SettingsSection(nav)

        SettingsGroup("Collegamento a Jarvis") {
            OutlinedTextField(
                value = v.url, onValueChange = { s -> draft.edit { it.copy(url = s) } },
                label = { Text("Indirizzo di Jarvis") },
                supportingText = { Text("Per esempio ws://100.x.y.z:5000") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = v.token, onValueChange = { s -> draft.edit { it.copy(token = s) } },
                label = { Text("Codice di accesso") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (firstSetup) GlassesBridgeProvider.bridge.SettingsSection(nav)

        SettingsGroup("Conversazione") {
            SwitchRow(
                title = "Il tocco apre la live",
                subtitle = "Toccando il volto, o l'orologio, parte una conversazione continua, se Jarvis la permette " +
                    "su quel dispositivo. Spento: ogni tocco è una domanda sola.",
                checked = v.liveOnTap,
                onChange = { on -> draft.edit { it.copy(liveOnTap = on) } },
            )
        }

        SettingsGroup("Orologio") {
            SwitchRow(
                title = "Audio pieno nella live",
                subtitle = "Spento: suono da telefonata, ma meno eco. Spegnilo se Jarvis si interrompe da solo " +
                    "perché sente la sua voce.",
                checked = v.watchMedia,
                onChange = { on -> draft.edit { it.copy(watchMedia = on) } },
            )
            SwitchRow(
                title = "Voce più nitida",
                subtitle = "Usa il 50% in più del Bluetooth verso l'orologio: se l'audio si spezza, spegnila.",
                checked = v.watch24k,
                onChange = { on -> draft.edit { it.copy(watch24k = on) } },
            )
        }

        CollapsibleGroup(
            title = "Avanzate",
            summary = "Identificativi dei dispositivi, durata della connessione",
            key = "avanzate",
        ) { Advanced(draft, config) }
    }

    if (asking) {
        LeaveDialog(
            // Minuti sbagliati: si resta qui, l'errore è nella barra in fondo
            onSave = { asking = false; if (save()) nav.back() },
            onDiscard = { asking = false; draft.cancel(); nav.back() },
            onStay = { asking = false },
        )
    }
}

@Composable
private fun ColumnScope.Advanced(draft: SettingsDraft, config: JarvisConfig) {
    val v = draft.values
    val autoId = remember { config.autoDeviceId }
    Label("Identificativo del telefono")
    Note("Il codice con cui Jarvis riconosce questo telefono. Quello automatico resta sempre lo stesso.")
    ChoiceRow(
        title = "Automatico", subtitle = autoId, selected = v.idMode == JarvisConfig.MODE_AUTO,
        onSelect = { draft.edit { it.copy(idMode = JarvisConfig.MODE_AUTO) } },
    )
    ChoiceRow(
        title = "Scelto da te", subtitle = "Per riusare quello di un altro dispositivo",
        selected = v.idMode == JarvisConfig.MODE_CUSTOM,
        onSelect = { draft.edit { it.copy(idMode = JarvisConfig.MODE_CUSTOM) } },
    )
    if (v.idMode == JarvisConfig.MODE_CUSTOM) {
        OutlinedTextField(
            value = v.customId, onValueChange = { s -> draft.edit { it.copy(customId = s.uppercase()) } },
            label = { Text("Identificativo del telefono") },
            supportingText = if (v.customId.isBlank()) ({ Text("Vuoto: resta quello automatico") }) else null,
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
    }

    Spacer(Modifier.height(12.dp))
    Label("Identificativo dell'orologio")
    OutlinedTextField(
        value = v.wearId, onValueChange = { s -> draft.edit { it.copy(wearId = s.uppercase()) } },
        label = { Text("Identificativo dell'orologio") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
    Note(
        "Per Jarvis l'orologio è un dispositivo a parte: nel suo pannello va acceso l'altoparlante interno, " +
            "altrimenti l'orologio non parla."
    )

    Spacer(Modifier.height(12.dp))
    Label("Durata della connessione")
    OutlinedTextField(
        value = v.ttlMin,
        onValueChange = { s -> draft.edit { it.copy(ttlMin = s.filter(Char::isDigit).take(5)) } },
        label = { Text("Resta collegato per (minuti)") },
        isError = draft.minutesWrong,
        supportingText = {
            Text(if (draft.minutesWrong) "Scrivi almeno 1 minuto" else "Dopo l'ultima domanda: la successiva parte subito")
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Label(text: String) {
    Text(text, color = JarvisColors.textPrimary, fontSize = 15.sp)
}

@Composable
private fun Note(text: String) {
    Text(text, color = JarvisColors.textMuted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
}

/** Annulla e Salva, solo con qualcosa da salvare; sta sopra la tastiera. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SaveBar(error: String?, onCancel: (() -> Unit)?, onSave: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)).background(JarvisColors.bgMid)
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        error?.let { Text(it, color = JarvisColors.red, fontSize = 13.sp) }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
        ) {
            onCancel?.let { OutlinedButton(onClick = it, modifier = Modifier.heightIn(min = 48.dp)) { Text("Annulla") } }
            Button(
                onClick = onSave,
                enabled = error == null,
                colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.cyan),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Salva") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LeaveDialog(onSave: () -> Unit, onDiscard: () -> Unit, onStay: () -> Unit) {
    AlertDialog(
        onDismissRequest = onStay,
        title = { Text("Salvare le modifiche?") },
        text = { Text("Hai cambiato qualcosa nelle impostazioni.") },
        confirmButton = { TextButton(onClick = onSave) { Text("Salva") } },
        dismissButton = {
            FlowRow {
                TextButton(onClick = onStay) { Text("Resta qui") }
                TextButton(onClick = onDiscard) { Text("Non salvare") }
            }
        },
    )
}
