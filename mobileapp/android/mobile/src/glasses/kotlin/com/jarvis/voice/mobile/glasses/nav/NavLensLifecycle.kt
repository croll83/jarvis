package com.jarvis.voice.mobile.glasses.nav

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

/**
 * Stato del motore col numero della navigazione, per chi lo raccoglie (GlassesLink). Uno StateFlow
 * non riemette un valore uguale, e [NavState.Routing] e [NavState.Error] sono data class: la stessa
 * destinazione riavviata durante il calcolo, o due errori uguali di fila, non arrivavano al
 * collector e il confine fra le due navigazioni si perdeva (review della 0.7.3, punto 2). Qui ogni
 * numero nuovo è un'emissione anche con lo stato uguale. Il motore cambia il numero prima dello
 * stato: per un attimo può arrivare lo stato vecchio col numero nuovo (o il contrario), e
 * [NavLensLifecycle] lo regge (una pulizia per numero).
 */
fun navStatesWithId(state: StateFlow<NavState>, navId: StateFlow<Long>): Flow<Pair<NavState, Long>> =
    combine(state, navId) { st, id -> st to id }

/**
 * Inizio e fine di ogni navigazione per la lente (0.7.3). Logica pura, test JVM.
 *
 * P1 bis del 15/12: dalla seconda navigazione nello stesso processo la lente e l'anteprima restavano
 * su "calcolo il percorso" mentre la voce guidava già, e dopo il riavvio dell'app tutto andava. Il
 * pilota della lente riconosceva la fine di una navigazione solo se si svegliava mentre lo stato era
 * Idle: un avvio da una guida, da un arrivo o da un errore passa direttamente al calcolo (e un Idle
 * breve lo StateFlow lo salta), un pilota fermo in un'apertura lunga lo perdeva, e la pulizia
 * (nascosta, "Solo voce", ritmo, misura della mappa, collegamento, fotogrammi, disegno) non
 * partiva: la navigazione nuova ereditava tutto da quella vecchia.
 *
 * Qui il confine si riconosce dal numero della navigazione del motore ([NavEngine.navId]): ogni
 * numero nuovo con la navigazione attiva è una navigazione nuova (pulizia di quella vecchia, se
 * c'era, e della nuova), la navigazione non più attiva è una fine (pulizia). Una pulizia per
 * confine, mai due per lo stesso.
 */
class NavLensLifecycle {

    sealed interface Change {
        /** Niente di nuovo. */
        data object None : Change
        /** Navigazione [id] cominciata; [previous] = quella che era ancora in corso per la lente, se c'era. */
        data class Started(val id: Long, val previous: Long?) : Change
        /** Navigazione [id] finita (Idle, errore scaduto). */
        data class Ended(val id: Long) : Change
    }

    /** Navigazione in corso per la lente, null se nessuna (letta anche dal tick, altro thread). */
    @Volatile var current: Long? = null
        private set

    /** Pulizie fatte da quando esiste (per i contatori del log e i test). */
    var cleanups = 0
        private set

    /** Navigazioni cominciate da quando esiste. */
    var started = 0
        private set

    /**
     * Stato a un giro del pilota: [id] = numero della navigazione del motore, [active] =
     * navigazione attiva per la lente. Con [Change.Started] e [Change.Ended] il chiamante pulisce.
     */
    fun observe(id: Long, active: Boolean): Change {
        val cur = current
        if (!active) {
            if (cur == null) return Change.None
            current = null
            cleanups++
            return Change.Ended(cur)
        }
        if (cur == id) return Change.None
        current = id
        cleanups++
        started++
        return Change.Started(id, cur)
    }
}
