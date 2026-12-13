package com.jarvis.voice.glasses

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.result.contract.ActivityResultContract
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.ChargingState
import com.meta.wearable.dat.core.types.DatResult
import com.meta.wearable.dat.core.types.Device
import com.meta.wearable.dat.core.types.DeviceIdentifier
import com.meta.wearable.dat.core.types.DonState
import com.meta.wearable.dat.core.types.HingeState
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionError
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Collections

/** Stato della registrazione di Jarvis presso l'app Meta AI (RegistrationState del DAT). */
enum class Registration { UNKNOWN, UNAVAILABLE, AVAILABLE, REGISTERING, REGISTERED, UNREGISTERING }

/** Permesso fotocamera degli occhiali, concesso dentro l'app Meta AI. */
enum class CameraPermission { UNKNOWN, GRANTED, DENIED }

/** Esito della richiesta del permesso fotocamera: [error] già in italiano se non è partita o è fallita. */
data class CameraRequestResult(val permission: CameraPermission, val error: String? = null)

/** Collegamento Bluetooth tra telefono e occhiali (LinkState del DAT). */
enum class GlassesLinkState { DISCONNECTED, CONNECTING, CONNECTED }

/** Occhiali visti dal DAT (metadati del Device), senza tipi DAT. */
data class GlassesInfo(
    val id: String,
    val name: String,
    val model: String,
    val firmware: String,
    val batteryPct: Int,
    val charging: Boolean,
    val link: GlassesLinkState,
    /** null = stato della cerniera sconosciuto. */
    val hingeOpen: Boolean?,
    /** null = non si sa se sono indossati. */
    val worn: Boolean?,
    val compatibility: String,
    val displayCapable: Boolean,
    val thermal: String,
) {
    val firmwareOk: Boolean get() = GlassesRequirements.firmwareOk(firmware)
    val connected: Boolean get() = link == GlassesLinkState.CONNECTED
}

/**
 * SDK DAT a livello di processo: init, registrazione con l'app Meta AI, occhiali visti, permesso
 * fotocamera. Stesse chiamate della lab di fase 0 (dat-lab Dat.kt) e degli esempi ufficiali 1.1.1.
 *
 * [init] richiede BLUETOOTH_CONNECT già concesso (nota di BirdSpotter): senza, ritorna false e va
 * richiamato dopo il permesso.
 */
object GlassesSdk {
    private const val TAG = "GlassesSdk"

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "coroutine: ${e.message}") }
    )

    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized.asStateFlow()

    private val _registration = MutableStateFlow(Registration.UNKNOWN)
    val registration: StateFlow<Registration> = _registration.asStateFlow()

    private val _registrationError = MutableStateFlow<String?>(null)
    /** Ultimo errore di registrazione, già in italiano; azzerato a ogni nuovo tentativo. */
    val registrationError: StateFlow<String?> = _registrationError.asStateFlow()

    private val _devices = MutableStateFlow<Map<String, GlassesInfo>>(emptyMap())
    val devices: StateFlow<Map<String, GlassesInfo>> = _devices.asStateFlow()

    private val _initError = MutableStateFlow<String?>(null)
    /** Motivo per cui [init] non è riuscito (permesso mancante o errore del DAT). */
    val initError: StateFlow<String?> = _initError.asStateFlow()

    private val knownDevices = Collections.synchronizedSet(mutableSetOf<DeviceIdentifier>())

    /** Intent arrivati prima dell'init (Meta AI che avvia la registrazione): gestiti dopo. */
    private val pendingIntents = Collections.synchronizedList(mutableListOf<Pair<Activity, Intent>>())

    /** BLUETOOTH_CONNECT esiste da Android 12: prima basta il BLUETOOTH del manifest. */
    fun hasBluetoothPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    /** Inizializza il DAT una sola volta. false = non ancora possibile (vedi [initError]). */
    @Synchronized
    fun init(context: Context): Boolean {
        if (_initialized.value) return true
        if (!hasBluetoothPermission(context)) {
            _initError.value = "Serve il permesso \"Dispositivi nelle vicinanze\" (Bluetooth)."
            return false
        }
        var ok = true
        Wearables.initialize(context.applicationContext).onFailure { e, _ ->
            Log.w(TAG, "initialize: ${e.description}")
            _initError.value = "Inizializzazione del DAT non riuscita: ${e.description}"
            ok = false
        }
        if (!ok) return false
        _initError.value = null
        _initialized.value = true
        scope.launch {
            Wearables.registrationState.collect { _registration.value = it.toRegistration() }
        }
        scope.launch {
            Wearables.registrationErrorStream.collect {
                Log.w(TAG, "registrazione: ${it.name} ${it.description}")
                _registrationError.value = GlassesErrors.registration(it.name)
            }
        }
        scope.launch { Wearables.devices.collect { ids -> ids.forEach(::watchDevice) } }
        val queued = synchronized(pendingIntents) { pendingIntents.toList().also { pendingIntents.clear() } }
        queued.forEach { (a, i) -> handleIntent(a, i) }
        return true
    }

    /** I metadati arrivano poco dopo l'identificativo: si riprova per 30 s (come la lab). */
    private fun watchDevice(id: DeviceIdentifier) {
        if (!knownDevices.add(id)) return
        scope.launch {
            var flow = Wearables.devicesMetadata[id]
            var waited = 0
            while (flow == null && waited < 30) {
                delay(1_000)
                waited++
                flow = Wearables.devicesMetadata[id]
            }
            if (flow == null) {
                knownDevices.remove(id)
                return@launch
            }
            flow.collect { d -> _devices.value = _devices.value + (id.identifier to d.toInfo(id.identifier)) }
        }
    }

    /** Primi occhiali noti (Marco ne ha un paio solo). */
    fun firstGlasses(): GlassesInfo? = _devices.value.values.firstOrNull()

    /**
     * Da chiamare in onCreate e onNewIntent dell'activity che riceve il ritorno da Meta AI
     * (version-dependencies: dall'SDK 1.0 anche Meta AI può avviare la registrazione).
     * true = intent gestito dal DAT.
     */
    fun handleIntent(activity: Activity, intent: Intent?): Boolean {
        if (intent == null) return false
        if (!_initialized.value) {
            if (intent.data != null) pendingIntents.add(activity to intent)
            return false
        }
        var handled = false
        Wearables.handleIntent(intent) { req ->
            Log.i(TAG, "registrazione avviata da Meta AI (flow ${req.flowId}): si prosegue")
            req.continueRegistration(activity)
            handled = true
        }.onFailure { e, _ -> Log.i(TAG, "handleIntent: ${e.description}") }
        return handled
    }

    /** Porta l'utente nell'app Meta AI per confermare la registrazione; il ritorno arriva come intent. */
    fun startRegistration(activity: Activity) {
        if (!_initialized.value) return
        _registrationError.value = null
        Wearables.startRegistration(activity)
    }

    /** Annulla la registrazione (dall'SDK 1.1 chiude anche le sessioni attive). */
    fun startUnregistration(activity: Activity) {
        if (!_initialized.value) return
        _registrationError.value = null
        Wearables.startUnregistration(activity)
    }

    /** Apre in Meta AI l'aggiornamento del componente DAT sugli occhiali. false = non riuscito. */
    fun openGlassesAppUpdate(activity: Activity): Boolean =
        _initialized.value && Wearables.openDATGlassesAppUpdate(activity).isSuccess

    /** Apre in Meta AI l'aggiornamento del firmware degli occhiali. false = non riuscito. */
    fun openFirmwareUpdate(activity: Activity): Boolean =
        _initialized.value && Wearables.openFirmwareUpdate(activity).isSuccess

    /** Stato del permesso fotocamera (serve la registrazione). */
    suspend fun cameraPermission(): CameraPermission {
        if (!_initialized.value) return CameraPermission.UNKNOWN
        val r = Wearables.checkPermissionStatus(Permission.CAMERA)
        return r.fold(
            onSuccess = {
                when (it) {
                    PermissionStatus.Granted -> CameraPermission.GRANTED
                    PermissionStatus.Denied -> CameraPermission.DENIED
                    else -> {
                        Log.i(TAG, "permesso fotocamera: stato $it")
                        CameraPermission.UNKNOWN
                    }
                }
            },
            onFailure = { e, _ ->
                Log.w(TAG, "permesso fotocamera non letto: ${e.name} ${e.description}")
                CameraPermission.UNKNOWN
            },
        )
    }

    /**
     * Contratto per chiedere la fotocamera degli occhiali: apre Meta AI ("Consenti sempre" o
     * "Consenti una volta") e torna con l'esito. Da registrare in onCreate dell'activity.
     * Delega anche getSynchronousResult: il DAT lì risponde META_AI_NOT_INSTALLED (invece di
     * un ActivityNotFoundException), NO_DEVICE o REQUEST_IN_PROGRESS senza aprire Meta AI.
     */
    fun cameraPermissionContract(): ActivityResultContract<Unit, CameraRequestResult> = CameraContract()

    private class CameraContract : ActivityResultContract<Unit, CameraRequestResult>() {
        private val inner = Wearables.RequestPermissionContract()
        override fun createIntent(context: Context, input: Unit): Intent =
            inner.createIntent(context, Permission.CAMERA)

        override fun getSynchronousResult(context: Context, input: Unit): SynchronousResult<CameraRequestResult>? =
            inner.getSynchronousResult(context, Permission.CAMERA)?.let { SynchronousResult(it.value.toCameraResult()) }

        override fun parseResult(resultCode: Int, intent: Intent?): CameraRequestResult =
            inner.parseResult(resultCode, intent).toCameraResult()

        private fun DatResult<PermissionStatus, PermissionError>.toCameraResult(): CameraRequestResult = fold(
            onSuccess = {
                CameraRequestResult(if (it == PermissionStatus.Granted) CameraPermission.GRANTED else CameraPermission.DENIED)
            },
            onFailure = { e, _ ->
                Log.w(TAG, "permesso fotocamera: ${e.name} ${e.description}")
                CameraRequestResult(CameraPermission.UNKNOWN, GlassesErrors.permission(e.name))
            },
        )
    }

    private fun RegistrationState.toRegistration(): Registration = when (this) {
        RegistrationState.UNAVAILABLE -> Registration.UNAVAILABLE
        RegistrationState.AVAILABLE -> Registration.AVAILABLE
        RegistrationState.REGISTERING -> Registration.REGISTERING
        RegistrationState.REGISTERED -> Registration.REGISTERED
        RegistrationState.UNREGISTERING -> Registration.UNREGISTERING
    }

    private fun Device.toInfo(id: String) = GlassesInfo(
        id = id,
        name = name,
        model = deviceType.description,
        firmware = firmwareInfo ?: "",
        batteryPct = batteryLevel,
        charging = chargingState == ChargingState.CHARGING,
        link = when (linkState) {
            LinkState.CONNECTED -> GlassesLinkState.CONNECTED
            LinkState.CONNECTING -> GlassesLinkState.CONNECTING
            else -> GlassesLinkState.DISCONNECTED
        },
        hingeOpen = when (hingeState) {
            HingeState.OPEN -> true
            HingeState.CLOSED -> false
            else -> null
        },
        worn = when (donState) {
            DonState.DONNED -> true
            DonState.DOFFED -> false
            else -> null
        },
        compatibility = compatibility.name,
        displayCapable = isDisplayCapable(),
        thermal = thermalLevel.name,
    )
}
