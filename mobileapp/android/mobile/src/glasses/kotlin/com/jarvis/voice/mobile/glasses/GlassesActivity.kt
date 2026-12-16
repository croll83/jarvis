package com.jarvis.voice.mobile.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.jarvis.voice.glasses.GlassesSdk
import com.jarvis.voice.mobile.ui.AuroraBackground
import com.jarvis.voice.mobile.ui.JarvisColors
import com.jarvis.voice.mobile.ui.JarvisText

/**
 * Occhiali Meta (build "glasses"): configurazione guidata al primo avvio (riapribile dalle
 * impostazioni) e impostazioni degli occhiali. Riceve anche il ritorno dall'app Meta AI dopo la
 * registrazione (schema jarvisglasses) e le registrazioni avviate da Meta AI (handleIntent).
 */
class GlassesActivity : ComponentActivity() {

    /** Cresce a ogni onResume: i controlli dal vivo si rifanno al ritorno da Meta AI o dalle impostazioni. */
    private val resumes = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GlassesLink.init(this)
        // Solo alla prima creazione: dopo una ricreazione (piega del Fold, rotazione) l'intent è lo
        // stesso e una registrazione avviata da Meta AI verrebbe continuata due volte (come la lab).
        // Un avvio a voce arriva a MainActivity (launcher); qui solo per sicurezza, se Meta AI
        // riportasse in primo piano questa activity invece della radice del task
        if (savedInstanceState == null && !HeyMeta.onIntent(this, intent, claimService = true)) GlassesSdk.handleIntent(this, intent)
        val requested = if (intent.hasExtra(EXTRA_WIZARD)) intent.getBooleanExtra(EXTRA_WIZARD, false) else null
        val wizard = opensWizard(requested, GlassesLink.prefs.onboardingDone)
        setContent {
            GlassesTheme {
                AuroraBackground {
                    var showWizard by rememberSaveable { mutableStateOf(wizard) }
                    // Salvato a parte: il ritorno da Meta AI cambia l'intent, e dopo una piega non si
                    // saprebbe più che la configurazione era stata aperta da queste impostazioni
                    var fromSettings by rememberSaveable { mutableStateOf(false) }
                    if (showWizard) {
                        val leave = { if (fromSettings) showWizard = false else finish() }
                        OnboardingScreen(resumes.intValue, onDone = leave, onBack = leave)
                    } else {
                        GlassesSettingsScreen(
                            resumes.intValue,
                            onWizard = { fromSettings = true; showWizard = true },
                            onClose = { finish() },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
        DatGlassesBridge.rearmIfNeeded(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (HeyMeta.onIntent(this, intent, claimService = true)) return
        // Ritorno da Meta AI (registrazione o permesso): lo stato arriva dai flow del DAT
        GlassesSdk.handleIntent(this, intent)
    }

    companion object {
        private const val EXTRA_WIZARD = "wizard"

        fun intent(context: Context, wizard: Boolean): Intent =
            Intent(context, GlassesActivity::class.java).putExtra(EXTRA_WIZARD, wizard).apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}

/**
 * Cosa apre [GlassesActivity]: la configurazione guidata se è stata chiesta ([requested] true), le
 * impostazioni se sono state chieste loro (false). Se l'intent non lo dice (ritorno da Meta AI con
 * il processo ripartito) decide lo stato: la configurazione non finita riprende dov'era.
 */
internal fun opensWizard(requested: Boolean?, onboardingDone: Boolean): Boolean = requested ?: !onboardingDone

/** Stessi colori di MainActivity. */
@Composable
fun GlassesTheme(content: @Composable () -> Unit) {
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
