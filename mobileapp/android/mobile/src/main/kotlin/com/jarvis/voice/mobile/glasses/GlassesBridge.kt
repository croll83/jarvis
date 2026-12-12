package com.jarvis.voice.mobile.glasses

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.mobile.ws.DialogTurn
import kotlinx.coroutines.flow.StateFlow

/**
 * Aggancio degli occhiali Meta (DAT) nel codice comune di :mobile. Lo fornisce
 * `GlassesBridgeProvider.bridge`, definito con lo stesso nome in entrambi i flavor:
 *  - "standard" (src/standard): implementazione vuota, nessuna dipendenza DAT, l'app resta
 *    quella di sempre (notifica, home e impostazioni identiche);
 *  - "glasses" (src/glasses): occhiali sempre attivi, nessun interruttore (build dedicata).
 */
interface GlassesBridge {
    /** true solo nella build "glasses". */
    val available: Boolean

    /** Storico dei turni fatti dagli occhiali (vuoto nella build standard). */
    val history: StateFlow<List<DialogTurn>>

    /** onCreate di MainActivity; [firstCreate] = savedInstanceState nullo (non una ricreazione). */
    fun onActivityCreate(activity: ComponentActivity, intent: Intent?, firstCreate: Boolean)

    fun onNewIntent(activity: ComponentActivity, intent: Intent)

    /** Foreground service del mic creato: da qui gli occhiali possono usare il microfono. */
    fun onServiceCreate(service: LifecycleService)

    fun onServiceDestroy()

    /**
     * Sta per partire un turno o una live del telefono (tap sul volto, auto_tap): un turno o una
     * live degli occhiali in corso si chiude, un solo microfono e una sola modalità audio.
     */
    fun beforePhoneTurn()

    /** Azioni in più nella notifica del foreground service. */
    fun notificationActions(context: Context): List<NotificationCompat.Action>

    /** Comandi degli occhiali nella home (sotto il volto). */
    @Composable
    fun HomeActions(modifier: Modifier)

    /** Sezione nelle impostazioni dell'app. */
    @Composable
    fun SettingsSection()
}
