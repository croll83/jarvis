package com.jarvis.voice.mobile.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.Color
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.core.RiveAvailability
import com.jarvis.voice.mobile.glasses.GlassesBridgeProvider

/**
 * Client standalone del telefono + entry point. Un tap sul volto avvia il turno vocale
 * (stessa UX dello watch). Il widget in home lancia questa Activity con EXTRA_TAP.
 * Le schermate stanno in [AppRoot].
 */
class MainActivity : ComponentActivity() {

    /** Cresce quando un turno parte da fuori (widget, tile): [AppRoot] torna alla home. */
    private val homeRequests = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        JarvisRuntime.init(this)
        RiveAvailability.tryInit(this)  // init Rive guardato; se fallisce RiveFace usa il fallback
        // Occhiali Meta: solo nella build "glasses" (nella standard è un no-op)
        GlassesBridgeProvider.bridge.onActivityCreate(this, intent, savedInstanceState == null)
        // Il foreground service (tipo microphone) va avviato SOLO dopo RECORD_AUDIO
        // (lo fa AppRoot nel callback dei permessi), altrimenti Android 14+ crasha.
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = JarvisColors.cyan,
                    onPrimary = Color(0xFF04141C),
                    secondary = JarvisColors.purple,
                    background = JarvisColors.bgTop,
                    surface = JarvisColors.bgMid,
                    onSurface = JarvisColors.textPrimary,
                    onBackground = JarvisColors.textPrimary,
                )
            ) { JarvisText { AppRoot(homeRequests.intValue) } }
        }
        // Solo alla prima creazione: piegando il telefono l'Activity si ricrea con lo stesso intent,
        // e il tocco del widget ripartirebbe da solo a ogni piega
        if (savedInstanceState == null) maybeAutoTap(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Prima la home, poi il turno: chi parla deve vedere il volto, non la schermata lasciata aperta
        if (intent.getBooleanExtra(EXTRA_TAP, false) || GlassesBridgeProvider.bridge.startsFromOutside(intent)) {
            homeRequests.intValue++
        }
        maybeAutoTap(intent)
        GlassesBridgeProvider.bridge.onNewIntent(this, intent)
    }

    private fun maybeAutoTap(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_TAP, false) == true) {
            JarvisRuntime.controller.relayMode = false
            GlassesBridgeProvider.bridge.beforePhoneTurn()
            JarvisRuntime.controller.onTap()
        }
    }

    companion object {
        const val EXTRA_TAP = "auto_tap"
    }
}
