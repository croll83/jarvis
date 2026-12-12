package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.jarvis.voice.glasses.GlassesRequirements
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Esito di un controllo dell'onboarding. */
enum class CheckState { OK, KO, UNKNOWN, INFO }

/** Controlli dal vivo e scorciatoie verso le schermate di sistema per l'onboarding degli occhiali. */
object GlassesChecks {

    const val DEVCENTER_URL = "https://wearables.developer.meta.com/devcenter/"
    const val VERIFICATION_URL = "https://wearables.developer.meta.com/docs/develop/verification/"
    const val IDENTITY_URL = "https://wearables.developer.meta.com/docs/develop/verification/identity/"
    /** Settings.ACTION_NOTIFICATION_SETTINGS è nascosta nell'SDK, l'activity di Impostazioni c'è (anche in One UI). */
    private const val ACTION_NOTIFICATION_SETTINGS = "android.settings.NOTIFICATION_SETTINGS"

    /** Nomi Bluetooth tipici degli occhiali Meta (il nome si può cambiare in Meta AI). */
    private val GLASSES_NAME = Regex("ray-?ban|meta|display|glasses|occhiali", RegexOption.IGNORE_CASE)

    fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** BLUETOOTH_CONNECT esiste da Android 12; prima basta BLUETOOTH (normale, già nel manifest). */
    fun bluetoothGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(context, Manifest.permission.BLUETOOTH_CONNECT)

    /** Permessi Android da chiedere nell'onboarding (le notifiche solo da Android 13). */
    fun androidPermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Dispositivi Bluetooth abbinati che sembrano occhiali Meta; null = permesso Bluetooth mancante. */
    @SuppressLint("MissingPermission")
    fun bondedGlasses(context: Context): List<String>? {
        if (!bluetoothGranted(context)) return null
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        return runCatching {
            adapter.bondedDevices.orEmpty().mapNotNull { it.name }.filter { GLASSES_NAME.containsMatchIn(it) }
        }.getOrDefault(emptyList())
    }

    /**
     * Occhiali collegati con il profilo HFP ("Chiamate" attivo nelle impostazioni Bluetooth).
     * true/false; null = non verificabile (permesso mancante, Bluetooth spento, nessuna risposta).
     */
    @SuppressLint("MissingPermission")
    suspend fun hfpConnected(context: Context): Boolean? {
        if (!bluetoothGranted(context)) return null
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        if (!adapter.isEnabled) return null
        return withTimeoutOrNull(3_000) {
            suspendCancellableCoroutine { cont ->
                val ok = adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        val found = runCatching {
                            proxy.connectedDevices.any { d -> d.name?.let { GLASSES_NAME.containsMatchIn(it) } == true }
                        }.getOrNull()
                        runCatching { adapter.closeProfileProxy(BluetoothProfile.HEADSET, proxy) }
                        if (cont.isActive) cont.resume(found)
                    }

                    override fun onServiceDisconnected(profile: Int) {}
                }, BluetoothProfile.HEADSET)
                if (!ok && cont.isActive) cont.resume(null)
            }
        }
    }

    // ── scorciatoie ──────────────────────────────────────────────────────────

    fun openUrl(context: Context, url: String) = start(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    fun openMetaAi(context: Context): Boolean {
        val i = context.packageManager.getLaunchIntentForPackage(GlassesRequirements.META_AI_PACKAGE) ?: return false
        return start(context, i)
    }

    fun openMetaAiStore(context: Context) {
        val id = GlassesRequirements.META_AI_PACKAGE
        if (!start(context, Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id")))) {
            openUrl(context, "https://play.google.com/store/apps/details?id=$id")
        }
    }

    fun openBluetoothSettings(context: Context) = start(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))

    /**
     * Notifiche di Jarvis nascoste sulla schermata di blocco, per quel che Android lascia leggere:
     * notifiche dell'app spente, canale del servizio con visibilità PRIVATE o SECRET, oppure (se le
     * impostazioni di sistema si leggono) notifiche o contenuti nascosti per tutte le app. Il
     * motivo in italiano; null = niente di nascosto visto (non vuol dire OK: One UI ha impostazioni
     * sue che un'app non legge, per questo il passo si conferma anche a mano).
     */
    fun lockScreenHidden(context: Context): String? {
        val compat = NotificationManagerCompat.from(context)
        if (!compat.areNotificationsEnabled()) return "Le notifiche di Jarvis sono spente."
        GlassesActions.serviceChannel(context)
        when (compat.getNotificationChannel(GlassesActions.CHANNEL_SERVICE)?.lockscreenVisibility) {
            Notification.VISIBILITY_SECRET -> return "La notifica \"Jarvis e occhiali\" non compare sulla schermata di blocco."
            Notification.VISIBILITY_PRIVATE -> return "La notifica \"Jarvis e occhiali\" nasconde il contenuto sulla schermata di blocco."
        }
        val cr = context.contentResolver
        val show = runCatching { Settings.Secure.getInt(cr, "lock_screen_show_notifications", -1) }.getOrDefault(-1)
        if (show == 0) return "Le notifiche sulla schermata di blocco sono spente per tutte le app."
        val content = runCatching { Settings.Secure.getInt(cr, "lock_screen_allow_private_notifications", -1) }.getOrDefault(-1)
        if (content == 0) return "Sulla schermata di blocco le notifiche nascondono il contenuto."
        return null
    }

    /** Impostazioni delle notifiche di sistema (One UI: lì c'è "Notifiche schermata di blocco"). */
    fun openLockScreenNotificationSettings(context: Context) {
        if (!start(context, Intent(ACTION_NOTIFICATION_SETTINGS))) openAppNotificationSettings(context)
    }

    /** Notifiche di Jarvis (per app: canali, schermata di blocco). */
    fun openAppNotificationSettings(context: Context) {
        val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        if (!start(context, i)) openAppSettings(context)
    }

    fun openAppSettings(context: Context) = start(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
    )

    private fun start(context: Context, i: Intent): Boolean = try {
        context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
