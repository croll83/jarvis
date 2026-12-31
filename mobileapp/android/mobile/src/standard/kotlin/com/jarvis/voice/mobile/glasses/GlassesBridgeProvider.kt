package com.jarvis.voice.mobile.glasses

import android.content.Context
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.jarvis.voice.mobile.ui.AppNavigator
import com.jarvis.voice.mobile.ws.DialogTurn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Build "standard": nessun occhiale. Ogni aggancio è vuoto, l'app resta quella di sempre. */
object GlassesBridgeProvider {
    val bridge: GlassesBridge = NoGlassesBridge
}

private object NoGlassesBridge : GlassesBridge {
    override val available = false
    override val history: StateFlow<List<DialogTurn>> = MutableStateFlow(emptyList())
    override fun onActivityCreate(activity: ComponentActivity, intent: Intent?, firstCreate: Boolean) {}
    override fun onNewIntent(activity: ComponentActivity, intent: Intent) {}
    override fun onServiceCreate(service: LifecycleService) {}
    override fun onServiceDestroy() {}
    override fun onServiceStart(service: LifecycleService, intent: Intent?): Int = Service.START_STICKY
    // Come sempre: solo microphone, e un rifiuto di Android resta un errore del service
    override fun fgsTypeAttempts(context: Context): IntArray = intArrayOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    override fun onMicArmed(context: Context, armed: Boolean) {}
    override fun beforePhoneTurn() {}
    override fun notificationActions(context: Context): List<NotificationCompat.Action> = emptyList()

    override fun ownsRoute(route: String): Boolean = false

    @Composable
    override fun HomeTop(modifier: Modifier, nav: AppNavigator) {}

    @Composable
    override fun HomeActions(modifier: Modifier) {}

    @Composable
    override fun SettingsSection(nav: AppNavigator) {}

    @Composable
    override fun ModuleScreen(route: String, nav: AppNavigator) {}
}
