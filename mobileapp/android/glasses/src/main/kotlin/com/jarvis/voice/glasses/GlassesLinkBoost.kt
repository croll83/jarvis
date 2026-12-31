package com.jarvis.voice.glasses

import android.os.SystemClock
import com.meta.wearable.acdc.sdk.api.Subscription

/**
 * Collegamento veloce con gli occhiali durante la navigazione (DESIGN-navigazione.md, sezione 9).
 *
 * P1 del 15/12: la stessa mappa da 23-37 KiB andava sulla lente in 4-5 s nella prima sessione e in
 * 0,5-0,9 s dopo, circa 8 volte più veloce. Il DAT manda la lente sul collegamento che c'è in quel
 * momento, e la lente da sola non chiede mai quello veloce: lo chiede solo la fotocamera (MEDIUM,
 * Bluetooth classico). Qui la navigazione fa la stessa richiesta della fotocamera finché la mappa
 * serve, e la rilascia quando non serve (mappa nascosta, "Solo voce", fine della navigazione).
 *
 * API interna del DAT ([DatLink]): tutto protetto, un errore vuol dire "senza collegamento veloce"
 * e la navigazione va avanti come prima. Da verificare in P2: che Meta AI conceda il collegamento
 * senza la fotocamera, e quanto costa in batteria.
 *
 * Un solo thread (il pilota della lente in GlassesLink).
 */
object GlassesLinkBoost {

    private var lease: Subscription? = null
    @Volatile private var leaseState: String? = null
    private var since = 0L
    private var deviceId: String? = null

    /** Richiesta aperta (non vuol dire concessa: vedi [state]). */
    val active: Boolean get() = lease != null

    /** Ultimo stato della richiesta dal DAT (ACTIVE, TERMINATED), null se nessuna. */
    val requestState: String? get() = leaseState

    /**
     * La richiesta è aperta ma il DAT l'ha chiusa (TERMINATED: occhiali scollegati, Meta AI che la
     * revoca): non vale più, va rilasciata e chiesta di nuovo dopo una pausa (il chiamante decide
     * quando). Review della 0.7.1: prima restava "attiva" per sempre senza collegamento veloce.
     */
    val terminated: Boolean get() = lease != null && leaseState == STATE_TERMINATED

    /** Da quando è aperta la richiesta (`elapsedRealtime`), 0 se nessuna. */
    val activeSinceMs: Long get() = since

    /** Livello del collegamento adesso (LOW, MEDIUM, HIGH, DISCONNECTED...), null se non si sa. */
    fun state(): String? = GlassesSdk.firstGlasses()?.id?.let { DatLink.state(it) }

    /** Collegamento almeno MEDIUM (Bluetooth classico o Wi-Fi). */
    fun fast(state: String?): Boolean = state == "MEDIUM" || state == "HIGH"

    /**
     * Apre la richiesta di collegamento MEDIUM per [caller] (nel log del DAT). Idempotente. false =
     * non aperta (occhiali sconosciuti, API del DAT cambiata).
     */
    fun acquire(caller: String): Boolean {
        if (lease != null) return true
        val id = GlassesSdk.firstGlasses()?.id ?: return false
        val s = DatLink.lease(id, LEVEL_MEDIUM) { st -> leaseState = st } ?: return false
        lease = s
        deviceId = id
        since = SystemClock.elapsedRealtime()
        return true
    }

    /** Chiude la richiesta. Idempotente. */
    fun release() {
        val s = lease ?: return
        lease = null
        leaseState = null
        since = 0L
        deviceId = null
        DatLink.release(s)
    }

    /** Gli occhiali sono cambiati (altro id): la richiesta vecchia non vale più. */
    fun staleDevice(): Boolean {
        val id = deviceId ?: return false
        return GlassesSdk.firstGlasses()?.id != id
    }

    /** Stato `LeaseState.TERMINATED` del DAT. */
    const val STATE_TERMINATED = "TERMINATED"

    /** Livello MEDIUM di `createLinkLease` (0 LOW, 1 MEDIUM, 2 HIGH). */
    const val LEVEL_MEDIUM = 1
}
