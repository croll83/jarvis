package com.jarvis.voice.glasses

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.voiceinvocations.VoiceInvocationsStream
import com.meta.wearable.dat.core.voiceinvocations.isVoiceInvocationsIntent
import com.meta.wearable.dat.core.voiceinvocations.startVoiceInvocationsStream
import com.meta.wearable.dat.core.voiceinvocations.types.SessionState
import com.meta.wearable.dat.core.voiceinvocations.types.actions.LaunchApp
import com.meta.wearable.dat.core.voiceinvocations.types.actions.ResponseHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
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
 *
 * Il true di sendSuccess/sendFailure vuol dire "presa in carico", non "consegnata": l'invio vero
 * è asincrono e, se fallisce, l'SDK lo dice solo sul flusso degli errori (vedi
 * [VoiceErrorPolicy.answerLost], che [GlassesVoice] scrive nel log).
 */
class VoiceLaunch internal constructor(
    private val handle: ResponseHandle,
    val seq: Int,
    private val onAnswered: (VoiceLaunch) -> Unit,
) {
    private val answered = AtomicBoolean(false)

    /** Arrivo, SystemClock.elapsedRealtime. */
    val receivedAt: Long = SystemClock.elapsedRealtime()

    /** Momento della risposta (SystemClock.elapsedRealtime), 0 = non ancora. */
    @Volatile var answeredAt: Long = 0L
        private set

    val isAnswered: Boolean get() = answered.get()

    suspend fun success(actionOutput: String?): Boolean = answer(true, actionOutput)

    suspend fun failure(actionOutput: String?): Boolean = answer(false, actionOutput)

    private suspend fun answer(ok: Boolean, text: String?): Boolean {
        if (!answered.compareAndSet(false, true)) {
            Log.w(TAG, "invocazione #$seq: risposta già data, ignoro ${if (ok) "success" else "failure"} \"$text\"")
            return false
        }
        val accepted = try {
            if (ok) handle.sendSuccess(text) else handle.sendFailure(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "invocazione #$seq: risposta non mandata: ${e.message}")
            false
        } finally {
            answeredAt = SystemClock.elapsedRealtime()
            onAnswered(this)
        }
        val ms = answeredAt - receivedAt
        Log.i(
            TAG,
            "invocazione #$seq: ${if (ok) "sendSuccess" else "sendFailure"}(\"$text\") dopo $ms ms -> " +
                "accettata=$accepted (consegna asincrona: un CHANNEL_NOT_CONNECTED o FAIL_TO_SEND_MESSAGE " +
                "entro ${VoiceErrorPolicy.DELIVERY_WINDOW_MS} ms vuol dire persa)",
        )
        return accepted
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
 *    sceglie Meta AI dal package name (nell'esempio BirdSpotter è l'activity del launcher).
 *    L'intent si può falsificare (basta l'extra): da solo prepara, non avvia (vedi HeyMeta);
 *  - l'invocazione vera (LaunchApp con la risposta) arriva invece sul canale AIActions verso gli
 *    occhiali, aperto da [start]. Il flusso delle invocazioni ha replay 1 (MutableSharedFlow(1,
 *    16, DROP_OLDEST)): un collector arrivato un attimo dopo la riceve lo stesso.
 *
 * Il canale si tiene aperto per tutta la vita del processo, appena Jarvis è registrata (Meta AI
 * instrada solo alle app registrate). Dopo un errore di canale ([VoiceErrorPolicy.reopens]) si
 * chiude e si riapre (come BirdSpotter), ma solo dopo aver mandato le risposte ancora in sospeso:
 * la chiusura ferma il coordinatore dell'SDK, e una risposta mandata dopo non arriverebbe più. Gli
 * errori di un solo messaggio lasciano il canale aperto. Selettore: AutoDeviceSelector(), lo
 * stesso della sessione con la lente (GlassesSession), quindi canale e sessione guardano lo
 * stesso paio di occhiali. L'attesa della riapertura la tagliano anche gli occhiali che si
 * ricollegano e l'app che torna in primo piano ([kick], 0.6.7).
 *
 * Dalla 0.7.3 un canale fermo senza errori (STOPPED, o appeso in apertura) con gli occhiali
 * collegati si ricrea subito e poi a distanze crescenti fino a 30 s ([VoiceRevive]); l'intent di
 * Meta AI col canale fermo lo ricrea al momento, così il LaunchApp in sospeso trova un canale.
 *
 * [diary] riceve stati, errori, riaperture e risposte per il diario remoto dell'app: solo nomi,
 * numeri e le nostre frasi fisse per Meta AI.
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
    private val revive = VoiceRevive()
    /** Numero del flusso aperto adesso (cresce a ogni apertura). */
    private val streamGen = AtomicInteger(0)
    /**
     * Ultimo flusso da ricreare (numero di [streamGen] al momento della richiesta): vale per quel
     * flusso, uno aperto dopo è già nuovo. Un numero e non un istante: due richieste nello stesso
     * millisecondo non chiudono il flusso appena riaperto.
     */
    private val recreateGen = MutableStateFlow(0)
    /** Da quando il canale è nello stato attuale (elapsedRealtime; STARTING: dall'apertura del flusso). */
    @Volatile private var stateSince = SystemClock.elapsedRealtime()
    /** Apertura del flusso attuale (elapsedRealtime). */
    @Volatile private var streamOpenedAt = SystemClock.elapsedRealtime()
    /** Occhiali appena ricollegati e canale non ancora ricreato: motivo per il diario. */
    @Volatile private var linkUpPending = false
    /** Ultimo cambio del collegamento degli occhiali (elapsedRealtime), per l'attesa di [VoiceRevive]. */
    @Volatile private var linkChangedAt = 0L
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    /** Cadute ripetute del canale: nel diario un riepilogo, non ogni giro. */
    private val digest = DropDigest()
    /** Ultimo segnale di fondo accettato (occhiali ricollegati, primo piano), elapsedRealtime. */
    @Volatile private var lastSignalAt: Long? = null

    /** LaunchApp ricevuti e non ancora risposti: la chiusura del canale li aspetta. */
    private val pending = MutableStateFlow(0)

    /** Ultima risposta mandata, per attribuirle un errore di invio che arriva subito dopo. */
    @Volatile private var lastAnswered: VoiceLaunch? = null

    private val _state = MutableStateFlow(VoiceChannelState.OFF)
    val state: StateFlow<VoiceChannelState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    /** Ultimo errore del canale, in italiano (null = nessuno da quando è in ascolto). */
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _launches = MutableStateFlow(0)
    /** Invocazioni ricevute in questo processo (per le impostazioni). */
    val launches: StateFlow<Int> = _launches.asStateFlow()

    /**
     * Eventi per il diario remoto dell'app (tipo, campi), da qualunque thread. Mai testi di Meta
     * AI: solo stati, nomi di errori, durate e le risposte che mandiamo noi.
     */
    @Volatile var diary: ((String, Map<String, Any?>) -> Unit)? = null

    internal fun note(ev: String, vararg fields: Pair<String, Any?>) {
        val d = diary ?: return
        runCatching { d(ev, fields.toMap()) }.onFailure { Log.w(TAG, "diario: ${it.message}") }
    }

    private fun setState(s: VoiceChannelState) {
        if (_state.value == s) return
        val now = SystemClock.elapsedRealtime()
        // Il conto delle ricreazioni riparte solo dopo un ascolto durato ([VoiceRevive.onLeftListening])
        if (_state.value == VoiceChannelState.LISTENING) revive.onLeftListening(now)
        if (s == VoiceChannelState.LISTENING) revive.onListening(now)
        stateSince = now
        _state.value = s
        // Cadute ripetute con lo stesso errore: gli stati del giro li riassume [digest]
        if (digest.quiet && s != VoiceChannelState.LISTENING) return
        note("voice_channel", "state" to s)
    }

    private fun noteDigest(r: DropDigest.Report) =
        note("voice_retry", "name" to r.name, "muted" to r.muted, "total" to r.total)

    /**
     * Segnale dell'errore che chiude il canale corrente e fa riaprire il ciclo; [forced] = canale
     * fermo ricreato ([VoiceRevive]), che riapre senza attesa.
     */
    private class Dropped(val initError: Boolean, val forced: Boolean = false) : CancellationException("canale Hey Meta caduto")

    /**
     * true = intent con il marcatore di Meta AI per un avvio a voce. Solo l'extra `source`, che
     * chiunque può mettere: chi lo riceve non deve avviare niente finché non arriva il LaunchApp.
     */
    fun isVoiceLaunchIntent(intent: Intent?): Boolean =
        intent != null && runCatching { isVoiceInvocationsIntent(intent) }.getOrDefault(false)

    /**
     * Apre il canale (una volta per processo; le chiamate dopo non fanno niente). [onLaunch]
     * riceve ogni LaunchApp, da un thread del DAT: deve rispondere una volta sola.
     */
    fun start(onLaunch: (VoiceLaunch) -> Unit) {
        if (!started.compareAndSet(false, true)) return
        // Occhiali ricollegati: il canale caduto intanto non aspetta il resto dell'attesa, e uno
        // fermo (STOPPED o appeso in apertura) si ricrea subito e poi a distanze crescenti (0.7.3)
        scope.launch {
            var was: Boolean? = null
            val link = GlassesSdk.devices.map { d -> d.values.any { it.connected } }.distinctUntilChanged()
            combine(link, _state) { connected, _ -> connected }.collectLatest { connected ->
                if (connected != was) {
                    if (VoiceReopen.kickOnLink(was, connected)) {
                        linkUpPending = true
                        kick(KICK_GLASSES)
                    }
                    if (was != null) revive.reset()
                    if (!connected) linkUpPending = false
                    linkChangedAt = SystemClock.elapsedRealtime()
                    was = connected
                }
                // Ricalcolo a ogni passo: lo stato si rilegge, un cambio di stato riparte da qui
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    val since = now - maxOf(stateSince, linkChangedAt)
                    val due = revive.dueIn(connected, _state.value, since, now) ?: break
                    if (due > 0) {
                        delay(due)
                        continue
                    }
                    requestRecreate(if (linkUpPending) KICK_GLASSES else "stuck")
                }
            }
        }
        scope.launch {
            GlassesSdk.initialized.first { it }
            GlassesSdk.registration
                .map { it == Registration.REGISTERED }
                .distinctUntilChanged()
                .collectLatest { registered ->
                    if (!registered) {
                        setState(VoiceChannelState.WAITING_REGISTRATION)
                        Log.i(TAG, "canale Hey Meta in attesa della registrazione in Meta AI")
                        return@collectLatest
                    }
                    runChannel(onLaunch)
                }
        }
    }

    /**
     * Avvio a voce visto come intent ([KICK_INTENT]), occhiali ricollegati ([KICK_GLASSES]) o app
     * tornata in primo piano ([KICK_FOREGROUND]): se il canale è in attesa di riapertura, si
     * riapre subito (Meta AI aspetta la risposta proprio lì) e dall'attesa minima. I segnali di
     * fondo (occhiali, primo piano) valgono solo durante l'attesa e al più uno ogni
     * [VoiceReopen.SIGNAL_GAP_MS] ([VoiceReopen.acceptsSignal]).
     */
    fun kick(reason: String = KICK_INTENT) {
        val intent = reason == KICK_INTENT
        val st = _state.value
        val now = SystemClock.elapsedRealtime()
        if (!VoiceReopen.acceptsSignal(intent, st, lastSignalAt?.let { now - it })) {
            Log.d(TAG, "canale Hey Meta: segnale $reason ignorato ($st)")
            return
        }
        if (intent) {
            // Avvio a voce: il prossimo giro del canale va nel diario per intero
            digest.wake()?.let(::noteDigest)
        } else {
            lastSignalAt = now
        }
        reopen.kick()
        kicks.trySend(Unit)
        if (VoiceReopen.cutsWait(st)) {
            Log.i(TAG, "canale Hey Meta: riapro subito ($reason)")
            note("voice_kick", "reason" to reason, "state" to st)
        }
        // Canale fermo all'arrivo di un "Hey Meta": si ricrea adesso, il LaunchApp aspetta lì
        if (intent && VoiceRevive.recreatesOnIntent(st, now - stateSince, now - streamOpenedAt)) requestRecreate(KICK_INTENT)
    }

    /**
     * Chiude il canale fermo e ne apre uno nuovo subito ([VoiceRevive]), dopo le risposte ancora
     * in sospeso. Vale per il flusso aperto adesso: uno aperto dopo è già nuovo.
     */
    private fun requestRecreate(reason: String) {
        val now = SystemClock.elapsedRealtime()
        val st = _state.value
        val inState = now - stateSince
        revive.onRecreate(now)
        linkUpPending = false
        val gen = streamGen.get()
        recreateGen.update { maxOf(it, gen) }
        Log.i(TAG, "canale Hey Meta: lo ricreo subito ($reason, $st da $inState ms, ricreazione ${revive.recreations})")
        // Un canale che resta fermo si ricrea ogni 30 s: nel diario per intero solo i primi giri
        val v = digest.onDrop("recreate_$st")
        v.report?.let(::noteDigest)
        if (v.loud) note("voice_recreate", "reason" to reason, "state" to st, "in_state_ms" to inState, "n" to revive.recreations)
    }

    const val KICK_INTENT = "intent"
    const val KICK_GLASSES = "glasses_connected"
    const val KICK_FOREGROUND = "foreground"

    private fun onAnswered(v: VoiceLaunch) {
        lastAnswered = v
        pending.update { (it - 1).coerceAtLeast(0) }
    }

    private suspend fun runChannel(onLaunch: (VoiceLaunch) -> Unit) = coroutineScope {
        while (isActive) {
            val openedAt = SystemClock.elapsedRealtime()
            val gen = streamGen.incrementAndGet()
            streamOpenedAt = openedAt
            setState(VoiceChannelState.STARTING)
            // Anche da STARTING a STARTING (canale ricreato mentre era appeso): l'età è del flusso nuovo
            stateSince = openedAt
            var initError = false
            var forced = false
            var stream: VoiceInvocationsStream? = null
            try {
                val s = Wearables.startVoiceInvocationsStream(AutoDeviceSelector())
                stream = s
                Log.i(TAG, "canale Hey Meta aperto, in attesa di Meta AI")
                listen(s, onLaunch, gen)
            } catch (dropped: Dropped) {
                initError = dropped.initError
                forced = dropped.forced
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Un'eccezione imprevista non deve spegnere il canale per tutta la vita del processo
                Log.w(TAG, "canale Hey Meta: eccezione ${e.javaClass.simpleName}: ${e.message}")
                val v = digest.onDrop("exception_${e.javaClass.simpleName}")
                v.report?.let(::noteDigest)
                if (v.loud) note("voice_error", "name" to "exception", "detail" to e.javaClass.simpleName)
            } finally {
                stream?.let { runCatching { it.close() } }
                // Un intent arrivato col canale sano non deve tagliare l'attesa della prossima caduta
                while (kicks.tryReceive().isSuccess) Unit
            }
            // Canale fermo ricreato: si riapre adesso, senza toccare l'attesa delle cadute
            if (forced) continue
            setState(VoiceChannelState.REOPENING)
            val wait = reopen.next(initError)
            Log.i(TAG, "canale Hey Meta: riapro tra $wait ms")
            if (!digest.quiet) note("voice_reopen", "wait_ms" to wait, "init" to initError)
            // Un avvio a voce arrivato come intent taglia l'attesa
            withTimeoutOrNull(wait) { kicks.receive() }
        }
    }

    /**
     * Ascolta un canale finché un errore di canale o una richiesta di ricreare proprio questo flusso
     * ([gen]) non lo chiude ([Dropped]).
     */
    private suspend fun listen(stream: VoiceInvocationsStream, onLaunch: (VoiceLaunch) -> Unit, gen: Int): Unit = coroutineScope {
        val drop = CompletableDeferred<Dropped>()
        launch {
            stream.state.collect { s ->
                Log.i(TAG, "canale Hey Meta: $s")
                if (s == SessionState.STARTED) digest.onListening()?.let(::noteDigest)
                setState(when (s) {
                    SessionState.STARTING -> VoiceChannelState.STARTING
                    SessionState.STARTED -> VoiceChannelState.LISTENING
                    SessionState.STOPPED -> VoiceChannelState.NO_DEVICE
                })
                if (s == SessionState.STARTED) {
                    reopen.onListening()
                    _lastError.value = null
                }
            }
        }
        launch {
            stream.invocations.collect { inv ->
                if (inv is LaunchApp) {
                    pending.update { it + 1 }
                    val vl = VoiceLaunch(inv.responseHandle, seq.incrementAndGet(), ::onAnswered)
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
        // Canale fermo da ricreare ([VoiceRevive]): prima le risposte in sospeso
        launch {
            recreateGen.first { it >= gen }
            drainPending()
            drop.complete(Dropped(initError = false, forced = true))
        }
        // Un canale sano resta aperto per tutta la sua vita: il primo errore di canale lo chiude
        launch { stream.errors.collect { e ->
            Log.w(TAG, "canale Hey Meta: errore ${e.name}: ${e.description}")
            _lastError.value = GlassesErrors.voice(e.name)
            val reopens = VoiceErrorPolicy.reopens(e.name)
            // Solo gli errori che chiudono il canale si ripetono a ogni giro: quelli si riassumono
            val verdict = if (reopens) digest.onDrop(e.name) else null
            verdict?.report?.let(::noteDigest)
            if (verdict?.loud != false) {
                note("voice_error", "name" to e.name, "reopens" to reopens,
                    "init" to VoiceErrorPolicy.isInitError(e.name), "pending" to pending.value)
            }
            lastAnswered?.let { v ->
                val since = SystemClock.elapsedRealtime() - v.answeredAt
                if (VoiceErrorPolicy.answerLost(e.name, since)) {
                    Log.w(TAG, "invocazione #${v.seq}: risposta probabilmente NON consegnata a Meta AI (${e.name} dopo $since ms)")
                    note("voice_answer_lost", "inv" to v.seq, "name" to e.name, "since_ms" to since)
                }
            }
            if (!reopens) {
                Log.i(TAG, "canale Hey Meta: ${e.name} riguarda un solo messaggio, il canale resta aperto")
                return@collect
            }
            if (drop.isCompleted) return@collect
            drainPending()
            drop.complete(Dropped(VoiceErrorPolicy.isInitError(e.name)))
        } }
        throw drop.await()
    }

    /** Prima di chiudere il canale, le risposte ancora da mandare (al più [VoiceErrorPolicy.PENDING_DRAIN_MS]). */
    private suspend fun drainPending() {
        if (pending.value == 0) return
        Log.i(TAG, "canale Hey Meta: ${pending.value} risposte in sospeso, chiudo dopo (al più ${VoiceErrorPolicy.PENDING_DRAIN_MS} ms)")
        withTimeoutOrNull(VoiceErrorPolicy.PENDING_DRAIN_MS) { pending.first { it == 0 } }
    }
}
