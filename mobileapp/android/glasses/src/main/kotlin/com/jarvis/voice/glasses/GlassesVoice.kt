package com.jarvis.voice.glasses

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.voiceinvocations.isVoiceInvocationsIntent
import com.meta.wearable.dat.core.voiceinvocations.startVoiceInvocationsStream
import com.meta.wearable.dat.core.voiceinvocations.types.SessionState
import com.meta.wearable.dat.core.voiceinvocations.types.actions.LaunchApp
import com.meta.wearable.dat.core.voiceinvocations.types.actions.ResponseHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Un "Hey Meta, apri Jarvis" arrivato sul canale (LaunchApp del DAT). Va risposto una volta sola
 * con [success] o [failure]: senza risposta Meta AI resta in attesa e mostra un ripiego. Anche
 * l'handle del DAT rifiuta la seconda risposta (ResponseHandleImpl, AtomicBoolean.compareAndSet),
 * qui il doppione si vede nel log. [actionOutput] è il testo breve che Meta AI riceve (se lo
 * pronunci non è documentato).
 */
class VoiceLaunch internal constructor(private val handle: ResponseHandle, val seq: Int) {
    private val answered = AtomicBoolean(false)

    /** Arrivo, SystemClock.elapsedRealtime. */
    val receivedAt: Long = SystemClock.elapsedRealtime()

    val isAnswered: Boolean get() = answered.get()

    suspend fun success(actionOutput: String?): Boolean = answer(true, actionOutput)

    suspend fun failure(actionOutput: String?): Boolean = answer(false, actionOutput)

    private suspend fun answer(ok: Boolean, text: String?): Boolean {
        if (!answered.compareAndSet(false, true)) {
            Log.w(TAG, "invocazione #$seq: risposta già data, ignoro ${if (ok) "success" else "failure"} \"$text\"")
            return false
        }
        val delivered = try {
            if (ok) handle.sendSuccess(text) else handle.sendFailure(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "invocazione #$seq: risposta non mandata: ${e.message}")
            false
        }
        val ms = SystemClock.elapsedRealtime() - receivedAt
        Log.i(TAG, "invocazione #$seq: ${if (ok) "sendSuccess" else "sendFailure"}(\"$text\") dopo $ms ms -> consegnata=$delivered")
        return delivered
    }

    private companion object {
        const val TAG = "GlassesVoice"
    }
}

/**
 * Avvio a voce ("Hey Meta, apri Jarvis", guida voice-invocations del DAT 1.1): un flusso a
 * livello di `Wearables`, senza sessione con gli occhiali. Funziona solo da una versione del
 * canale Beta del Developer Center con la capability sperimentale Voice Invocation e la Developer
 * Mode spenta.
 *
 * Come arriva (verificato sull'AAR di mwdat-core 1.1.1):
 *  - Meta AI apre o porta in primo piano l'app con un intent che ha l'extra `source` uguale a
 *    `meta-smart-glasses`: è tutto quello che controlla `isVoiceInvocationsIntent`
 *    (VoiceInvocationsUtilsKt.isValidCaller). Nessun filtro nel manifest dell'SDK: l'activity la
 *    sceglie Meta AI dal package name (nell'esempio BirdSpotter è l'activity del launcher);
 *  - l'invocazione vera (LaunchApp con la risposta) arriva invece sul canale AIActions verso gli
 *    occhiali, aperto da [start]. Il flusso delle invocazioni ha replay 1 (MutableSharedFlow(1,
 *    16, DROP_OLDEST)): un collector arrivato un attimo dopo la riceve lo stesso.
 *
 * Il canale si tiene aperto per tutta la vita del processo, appena Jarvis è registrata (Meta AI
 * instrada solo alle app registrate), e si riapre dopo ogni errore (come BirdSpotter): un errore
 * non chiude le invocazioni, e senza riapertura un canale caduto resterebbe giù per sempre.
 */
object GlassesVoice {
    private const val TAG = "GlassesVoice"

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "coroutine: ${e.message}") }
    )

    private val started = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private val reopen = VoiceReopen()
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    private val _state = MutableStateFlow(VoiceChannelState.OFF)
    val state: StateFlow<VoiceChannelState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    /** Ultimo errore del canale, in italiano (null = nessuno da quando è in ascolto). */
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _launches = MutableStateFlow(0)
    /** Invocazioni ricevute in questo processo (per le impostazioni). */
    val launches: StateFlow<Int> = _launches.asStateFlow()

    /** Segnale dell'errore che chiude il canale corrente e fa riaprire il ciclo. */
    private class Dropped : CancellationException("canale Hey Meta caduto")

    /**
     * true = intent di Meta AI per un avvio a voce. Solo l'extra `source`, mai altro: chi lancia
     * l'app con quell'extra a mano ottiene al più un turno o una live, come dal tile.
     */
    fun isVoiceLaunchIntent(intent: Intent?): Boolean =
        intent != null && runCatching { isVoiceInvocationsIntent(intent) }.getOrDefault(false)

    /**
     * Apre il canale (una volta per processo; le chiamate dopo non fanno niente). [onLaunch]
     * riceve ogni LaunchApp, da un thread del DAT: deve rispondere una volta sola.
     */
    fun start(onLaunch: (VoiceLaunch) -> Unit) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            GlassesSdk.initialized.first { it }
            GlassesSdk.registration
                .map { it == Registration.REGISTERED }
                .distinctUntilChanged()
                .collectLatest { registered ->
                    if (!registered) {
                        _state.value = VoiceChannelState.WAITING_REGISTRATION
                        Log.i(TAG, "canale Hey Meta in attesa della registrazione in Meta AI")
                        return@collectLatest
                    }
                    runChannel(onLaunch)
                }
        }
    }

    /**
     * Avvio a voce visto come intent: se il canale è in attesa di riapertura, si riapre subito
     * (Meta AI aspetta la risposta proprio lì).
     */
    fun kick() {
        reopen.kick()
        kicks.trySend(Unit)
    }

    private suspend fun runChannel(onLaunch: (VoiceLaunch) -> Unit) = coroutineScope {
        while (isActive) {
            _state.value = VoiceChannelState.STARTING
            val stream = try {
                Wearables.startVoiceInvocationsStream(AutoDeviceSelector())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "canale Hey Meta non creato: ${e.message}")
                null
            }
            if (stream != null) {
                Log.i(TAG, "canale Hey Meta aperto, in attesa di Meta AI")
                try {
                    coroutineScope {
                        launch {
                            stream.state.collect { s ->
                                Log.i(TAG, "canale Hey Meta: $s")
                                _state.value = when (s) {
                                    SessionState.STARTING -> VoiceChannelState.STARTING
                                    SessionState.STARTED -> VoiceChannelState.LISTENING
                                    SessionState.STOPPED -> VoiceChannelState.NO_DEVICE
                                }
                                if (s == SessionState.STARTED) {
                                    reopen.onListening()
                                    _lastError.value = null
                                }
                            }
                        }
                        launch {
                            stream.invocations.collect { inv ->
                                if (inv is LaunchApp) {
                                    val vl = VoiceLaunch(inv.responseHandle, seq.incrementAndGet())
                                    _launches.value = vl.seq
                                    Log.i(TAG, "invocazione #${vl.seq}: LaunchApp da Meta AI")
                                    try {
                                        onLaunch(vl)
                                    } catch (e: Exception) {
                                        Log.w(TAG, "invocazione #${vl.seq}: gestione fallita: ${e.message}")
                                        vl.failure("Jarvis ha avuto un errore")
                                    }
                                } else {
                                    // Tipo nuovo di un SDK futuro: senza il suo handle non si può rispondere
                                    Log.w(TAG, "invocazione di tipo sconosciuto ignorata: ${inv.javaClass.simpleName}")
                                }
                            }
                        }
                        // Un canale sano resta qui per tutta la sua vita: il primo errore lo chiude
                        stream.errors.collect { e ->
                            Log.w(TAG, "canale Hey Meta: errore ${e.name}: ${e.description}")
                            _lastError.value = GlassesErrors.voice(e.name)
                            throw Dropped()
                        }
                    }
                } catch (dropped: Dropped) {
                    // si riapre sotto
                } finally {
                    runCatching { stream.close() }
                }
            }
            _state.value = VoiceChannelState.REOPENING
            val wait = reopen.next()
            Log.i(TAG, "canale Hey Meta: riapro tra $wait ms")
            // Un avvio a voce arrivato come intent taglia l'attesa
            withTimeoutOrNull(wait) { kicks.receive() }
        }
    }
}
