package com.jarvis.voice.mobile.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.glasses.GlassesBridgeProvider
import com.jarvis.voice.mobile.service.JarvisForegroundService

/** Da qui in su due pannelli: Fold aperto, tablet. Vale per tutte le schermate. */
val WIDE_LAYOUT = 720.dp

/** Rotte del guscio, sempre valide. */
private val SHELL_ROUTES = setOf(AppRoutes.HOME, AppRoutes.HISTORY, AppRoutes.SETTINGS)

/**
 * Una pila con una rotta che questa build non conosce (stato salvato da un'altra build, modulo
 * assente) diventa la home.
 */
internal fun ScreenStack.knownOrHome(ownsRoute: (String) -> Boolean): ScreenStack =
    if (routes.all { it in SHELL_ROUTES || ownsRoute(it) }) this else home()

/** Dove si parte: senza configurazione dalle impostazioni, con la home sotto. */
internal fun startStack(configured: Boolean): ScreenStack =
    if (configured) ScreenStack() else ScreenStack().open(AppRoutes.SETTINGS)

private val ScreenStackSaver = listSaver<ScreenStack, String>(
    save = { it.routes },
    restore = { ScreenStack.restore(it) },
)

/**
 * Radice dell'app: pila delle schermate, tasto Indietro, permessi del microfono. Le schermate della
 * navigazione le disegna il modulo che possiede la rotta ([GlassesBridgeProvider]).
 * [homeRequests] cresce quando un turno parte da fuori: si torna alla home.
 */
@Composable
internal fun AppRoot(homeRequests: Int) {
    val context = LocalContext.current
    val config = JarvisRuntime.config
    val bridge = GlassesBridgeProvider.bridge
    var micDenied by remember { mutableStateOf(false) }
    var stack by rememberSaveable(stateSaver = ScreenStackSaver) { mutableStateOf(startStack(config.isConfigured)) }
    // Tornando indietro una schermata si ritrova com'era (scorrimento, gruppi aperti); chiusa, si dimentica
    val screens = rememberSaveableStateHolder()

    // Una rotta può tenere lo stato sotto due chiavi, secondo la larghezza
    fun stateKeys(routes: List<String>) = routes.flatMapTo(HashSet()) { listOf(it, bridge.screenKey(it, wide = true)) }

    val nav = remember {
        object : AppNavigator {
            private fun move(to: ScreenStack) {
                val next = to.knownOrHome(bridge::ownsRoute)
                val closed = stateKeys(stack.routes) - stateKeys(next.routes)
                stack = next
                closed.forEach { screens.removeState(it) }
            }
            override fun open(route: String) = move(stack.open(route))
            override fun back() = move(stack.back())
            override fun home() = move(stack.home())
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            micDenied = false
            JarvisForegroundService.start(context)
        } else {
            micDenied = true
        }
    }

    LaunchedEffect(Unit) {
        val micGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            micDenied = false
            JarvisForegroundService.start(context)
        } else {
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms += Manifest.permission.POST_NOTIFICATIONS
            }
            permLauncher.launch(perms.toTypedArray())
        }
    }

    // Senza configurazione il turno non parte: si resta sulle impostazioni
    LaunchedEffect(homeRequests) { if (homeRequests > 0 && config.isConfigured) nav.home() }

    // Apre la schermata di dettaglio app di sistema (funziona anche dopo "non chiedere più").
    val openAppSettings = {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    AuroraBackground {
        // Prima delle schermate: un BackHandler più interno (dialogo, modifiche da salvare) vince
        BackHandler(stack.canGoBack) { nav.back() }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= WIDE_LAYOUT
            val saved = stack.knownOrHome(bridge::ownsRoute)
            // Fold aperto mentre si è sullo storico: nella home è già a sinistra
            val top = if (wide && saved.top == AppRoutes.HISTORY) AppRoutes.HOME else saved.top
            if (top != stack.top) LaunchedEffect(top) { nav.home() }

            screens.SaveableStateProvider(bridge.screenKey(top, wide)) {
                when (top) {
                    AppRoutes.HOME -> ResponsiveHome(wide, nav, micDenied, openAppSettings)
                    AppRoutes.HISTORY -> HistoryScreen(nav)
                    AppRoutes.SETTINGS -> SettingsScreen(config, nav)
                    else -> bridge.ModuleScreen(top, nav)
                }
            }
        }
    }
}
