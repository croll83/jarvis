package com.jarvis.voice.mobile.glasses.nav

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Apertura della lente con la navigazione, fuori dal pilota (0.7.3).
 *
 * Prima il pilota della lente apriva sessione e lente dentro il suo giro: `GlassesSession.open`
 * tiene il mutex per tutte le attese del DAT (ripresa, occhiali, sessione, lente: fino a un minuto o
 * più), e intanto il pilota non disegnava né pubblicava l'anteprima. Finita l'apertura mandava il
 * fotogramma disegnato PRIMA, cioè "Calcolo il percorso" anche a guida partita (P1 bis del 15/12,
 * dalla seconda navigazione: il collegamento veloce chiesto di nuovo cambiava livello proprio
 * durante l'apertura).
 *
 * Qui l'apertura (con l'attesa del collegamento veloce) gira in un lavoro suo, una alla volta, con
 * una scadenza ([timeoutMs]); il pilota intanto continua a disegnare e a pubblicare l'anteprima e
 * manda appena la sessione è pronta. Un'eccezione non esce: diventa un esito fallito.
 */
class NavLensOpener(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val timeoutMs: Long = TIMEOUT_MS,
) {

    /** Esito di un'apertura: [ok], durata, [error] = eccezione o "scadenza". */
    data class Result(val what: String, val ok: Boolean, val ms: Long, val error: String? = null)

    @Volatile private var job: Job? = null
    @Volatile var startedAtMs = 0L
        private set
    @Volatile var what: String = ""
        private set

    private val launchedCount = AtomicInteger()
    private val doneCount = AtomicInteger()

    /** Aperture lanciate e finite (contatori del log: la differenza è al più 1). */
    val launched: Int get() = launchedCount.get()
    val done: Int get() = doneCount.get()

    /** Un'apertura è in corso. */
    val busy: Boolean get() = job?.isActive == true

    /** Da quanto dura l'apertura in corso (0 = nessuna). */
    fun busyForMs(nowMs: Long): Long = if (busy) nowMs - startedAtMs else 0L

    /**
     * Lancia [block] (true = lente pronta) se non c'è già un'apertura in corso; [onDone] con
     * l'esito, dal lavoro stesso. false = già in corso, non lanciata.
     */
    fun launch(what: String, block: suspend () -> Boolean, onDone: (Result) -> Unit): Boolean {
        if (busy) return false
        val t0 = clock()
        startedAtMs = t0
        this.what = what
        launchedCount.incrementAndGet()
        job = scope.launch {
            val r = try {
                when (withTimeoutOrNull(timeoutMs) { block() }) {
                    true -> Result(what, true, clock() - t0)
                    false -> Result(what, false, clock() - t0)
                    null -> Result(what, false, clock() - t0, "scadenza di ${timeoutMs / 1000} s")
                }
            } catch (e: CancellationException) {
                doneCount.incrementAndGet()
                throw e
            } catch (e: Exception) {
                Result(what, false, clock() - t0, e.javaClass.simpleName)
            }
            doneCount.incrementAndGet()
            runCatching { onDone(r) }
        }
        return true
    }

    /** Ferma l'apertura in corso (servizio fermato). */
    fun cancel() {
        job?.cancel()
        job = null
    }

    companion object {
        /**
         * Oltre questa durata l'apertura si interrompe (GlassesSession smonta e va in FAILED) e la
         * ripresa della lente decide quando riprovare. Un'apertura normale dura 0,8-3,5 s.
         */
        const val TIMEOUT_MS = 45_000L
    }
}
