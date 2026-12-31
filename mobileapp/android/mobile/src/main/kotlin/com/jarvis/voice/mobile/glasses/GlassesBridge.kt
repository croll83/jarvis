package com.jarvis.voice.mobile.glasses

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.google.android.gms.wearable.Wearable
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ws.DialogTurn
import com.jarvis.voice.shared.wear.DataLayer
import com.jarvis.voice.shared.wear.WatchGlasses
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
     * onStartCommand del foreground service, dopo l'eventuale riarmo del microfono: il risultato
     * è quello di onStartCommand. Standard: START_STICKY, come sempre. "glasses": comandi del
     * telecomando (azione propria, da WakeActivity o dalla notifica "tocca per parlare") e
     * START_NOT_STICKY.
     */
    fun onServiceStart(service: LifecycleService, intent: Intent?): Int

    /**
     * Tipi del foreground service da provare in ordine (Android 10+): vale il primo che Android
     * accetta. Da Android 14 il tipo microphone si ottiene solo con l'app visibile o dal tocco di
     * una notifica; un avvio da background ripiega sui tipi successivi. Standard: solo microphone.
     * [context] per leggere i permessi (glasses: location solo se concessa).
     */
    fun fgsTypeAttempts(context: Context): IntArray

    /** Tipo del foreground service appena accettato da Android (avvio o riarmo). Standard: niente. */
    fun onForegroundType(context: Context, type: Int) {}

    /**
     * Il service gira senza un accesso alla posizione che ora potrebbe avere (glasses: permesso
     * concesso o opzione accesa dopo l'avvio): un riarmo con l'app visibile lo aggiunge. Standard: mai.
     */
    fun locationUpgradeWanted(context: Context): Boolean = false

    /**
     * Il service ha il tipo location ma non serve più (glasses: navigazione finita con "Posizione
     * del telefono per Jarvis" spenta): un riarmo lo toglie. Standard: mai.
     */
    fun locationDowngradeWanted(context: Context): Boolean = false

    /**
     * Esito di startForeground: [armed] = il service ha il tipo microphone (il microfono si può
     * usare anche a telefono bloccato). Chiamato a ogni avvio e a ogni riarmo, prima di
     * [onServiceCreate] al primo avvio.
     */
    fun onMicArmed(context: Context, armed: Boolean)

    /**
     * Il riarmo del microfono di un service già vivo è stato rifiutato per [intent] (per esempio
     * un'azione della notifica a telefono bloccato). true = il service si ferma, e chi implementa
     * ha già proposto di ripetere l'azione (un service nuovo avviato da una notifica ha il
     * microfono, provato in fase 0 T6b). Standard: false (il riarmo non serve mai).
     */
    fun onRearmFailed(context: Context, intent: Intent): Boolean = false

    /**
     * [intent] vuole il service ma non il microfono (glasses: "Casa" del telecomando): niente
     * riarmo, e un service nato per lui lascia il microfono se l'ha avuto. Standard: mai.
     */
    fun startsWithoutMic(intent: Intent): Boolean = false

    /**
     * Sta per partire un turno o una live del telefono (tap sul volto, auto_tap): un turno o una
     * live degli occhiali in corso si chiude, un solo microfono e una sola modalità audio.
     */
    fun beforePhoneTurn()

    /**
     * Fase 4: contenuto per la lente arrivato con FCM, onStartCommand del foreground service con
     * l'azione LENS_SHOW. Standard: niente (FCM non c'è).
     */
    fun onLensShow(service: LifecycleService, intent: Intent) {}

    /**
     * Fase 4: comando "Jarvis occhiali" dall'orologio ([DataLayer.PATH_GLASSES]), dal thread del
     * WearableListenerService. Standard: risponde subito `no_glasses_app`.
     */
    fun onWatchCommand(context: Context, nodeId: String, payload: ByteArray) {
        val cmd = WatchGlasses.parseCommand(payload) ?: return
        Log.i("GlassesBridge", "comando dell'orologio ${cmd.cmd}: build senza occhiali")
        runCatching {
            Wearable.getMessageClient(context).sendMessage(
                nodeId, DataLayer.PATH_GLASSES_ACK,
                WatchGlasses.ackBytes(WatchGlasses.Ack.fail(cmd.id, WatchGlasses.REASON_NO_GLASSES_APP)),
            )
        }
    }

    /** Azioni in più nella notifica del foreground service. */
    fun notificationActions(context: Context): List<NotificationCompat.Action>

    /**
     * Canale della notifica del foreground service, già creato; null = il canale di sempre
     * (`jarvis_voice`, IMPORTANCE_LOW), come nella standard.
     */
    fun serviceNotificationChannel(context: Context): String? = null

    /** Ritocchi alla notifica del foreground service (glasses: visibile sulla schermata di blocco). */
    fun decorateServiceNotification(builder: NotificationCompat.Builder) {}

    /**
     * [intent] fa partire da solo un turno o una live (glasses: tile "Jarvis occhiali"): MainActivity
     * torna alla home prima di passarlo a [onNewIntent]. Standard: mai.
     */
    fun startsFromOutside(intent: Intent): Boolean = false

    /** Home, sotto la barra in alto, a tutta larghezza (i margini li mette lei): ricerca e navigazione in corso. Standard: niente. */
    @Composable
    fun HomeTop(modifier: Modifier, nav: AppNavigator)

    /** Comandi degli occhiali nella home (sotto il volto). */
    @Composable
    fun HomeActions(modifier: Modifier)

    /** Card nelle impostazioni dell'app. Standard: niente. */
    @Composable
    fun SettingsSection(nav: AppNavigator)

    /** La build conosce questa rotta (schermate fuori dal guscio). Standard: false. */
    fun ownsRoute(route: String): Boolean

    /**
     * Schermata che tiene lo stato di [route] (scorrimento, gruppi aperti). A schermo largo ([wide]) due
     * rotte disegnate insieme ne hanno una sola, così passare dall'una all'altra non la ricostruisce.
     */
    fun screenKey(route: String, wide: Boolean): String = route

    /** Schermata di una rotta propria, a tutta finestra. */
    @Composable
    fun ModuleScreen(route: String, nav: AppNavigator)
}
