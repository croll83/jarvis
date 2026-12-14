package com.jarvis.voice.mobile.glasses

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.voice.mobile.ui.JarvisColors

/**
 * Riga "Posizione del telefono per Jarvis" ([PhoneGeo]): interruttore (solo nelle impostazioni,
 * [withSwitch]), stato del permesso, posizione spenta sul telefono, foreground service con o senza
 * il tipo location. Riletta a ogni ritorno sulla schermata ([resumeTick]). Dopo il permesso il
 * service in corso si riarma (app visibile) per prendere anche la posizione a telefono bloccato.
 */
@Composable
fun PhoneLocationCard(resumeTick: Int, withSwitch: Boolean) {
    val ctx = LocalContext.current
    val prefs = GlassesLink.prefs
    var enabled by remember { mutableStateOf(prefs.phoneLocation) }
    var answers by remember { mutableIntStateOf(0) }
    var asked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked = true
        answers++
        DatGlassesBridge.rearmIfNeeded(ctx)
    }
    val permission = remember(resumeTick, answers) { PhoneGeo.permission(ctx) }
    val locationOn = remember(resumeTick, answers) { PhoneGeo.locationEnabled(ctx) }
    val attached by GlassesLink.attached.collectAsState()
    val fgsLocation = remember(resumeTick, answers) { PhoneGeo.fgsHasLocation }

    val why = "Nella live Jarvis riceve la posizione del telefono all'avvio, poi dopo 300 m o ogni 5 minuti: " +
        "così sa dove sei anche fuori casa (ristoranti, meteo, \"dove sono?\"). A voce Gemini nomina al massimo " +
        "la città o il quartiere; le coordinate esatte vanno solo a Hermes, per le richieste che dipendono dalla " +
        "posizione. Nei turni classici non parte. Nei log dell'app solo precisione ed età, mai le coordinate."
    val status = when (permission) {
        PhoneGeo.Permission.PRECISE -> "Permesso: posizione precisa."
        PhoneGeo.Permission.APPROXIMATE -> "Permesso: posizione approssimativa (qualche km): basta per la città, " +
            "per il quartiere concedi quella precisa."
        PhoneGeo.Permission.NONE -> "Permesso: non concesso. Senza, Jarvis non sa dove sei fuori casa e te lo chiede." +
            if (asked) " Se Android non chiede più, concedilo dalle impostazioni dell'app (Autorizzazioni, Posizione, " +
                "\"Consenti solo mentre l'app è in uso\")." else ""
    }
    val extra = buildList {
        if (permission != PhoneGeo.Permission.NONE && !locationOn) {
            add("La posizione è spenta sul telefono (impostazioni rapide): nessun fix finché non la riaccendi.")
        }
        if (enabled && permission != PhoneGeo.Permission.NONE && attached) {
            add(
                if (fgsLocation) "Servizio di Jarvis con la posizione: funziona anche a telefono bloccato."
                else "Il servizio di Jarvis non ha ancora la posizione: la prende alla prossima apertura dell'app " +
                    "(fino ad allora la posizione si legge solo con l'app aperta)."
            )
        }
    }.joinToString("\n")

    if (withSwitch) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Posizione del telefono per Jarvis", color = JarvisColors.textPrimary, fontSize = 14.sp)
                Text(why, color = JarvisColors.textMuted, fontSize = 12.sp)
            }
            Switch(
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    prefs.phoneLocation = it
                    if (it) DatGlassesBridge.rearmIfNeeded(ctx)
                },
                modifier = Modifier.padding(start = 12.dp),
            )
        }
    }
    CheckCard(
        state = when {
            !enabled -> CheckState.INFO
            permission == PhoneGeo.Permission.NONE -> if (withSwitch) CheckState.KO else CheckState.UNKNOWN
            !locationOn -> CheckState.KO
            permission == PhoneGeo.Permission.APPROXIMATE -> CheckState.UNKNOWN
            else -> CheckState.OK
        },
        title = if (withSwitch) {
            if (enabled) "Posizione: " + permission.label() else "Posizione: spenta in Jarvis"
        } else {
            "Posizione del telefono per Jarvis, facoltativa"
        },
        detail = listOfNotNull(
            if (withSwitch) null else why,
            if (enabled) status else "Spenta: la live non manda la posizione, anche con il permesso.",
            extra.takeIf { it.isNotEmpty() && enabled },
        ).joinToString("\n"),
    ) {
        if (enabled && permission != PhoneGeo.Permission.PRECISE) {
            OutlinedButton(onClick = { launcher.launch(PhoneGeo.PERMISSIONS) }) {
                Text(if (permission == PhoneGeo.Permission.NONE) "Concedi" else "Passa a precisa")
            }
            TextButton(onClick = { GlassesChecks.openAppSettings(ctx) }) { Text("Impostazioni app") }
        }
    }
}

private fun PhoneGeo.Permission.label(): String = when (this) {
    PhoneGeo.Permission.PRECISE -> "precisa"
    PhoneGeo.Permission.APPROXIMATE -> "approssimativa"
    PhoneGeo.Permission.NONE -> "permesso non concesso"
}
