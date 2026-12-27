package com.jarvis.voice.mobile.glasses.remote

/**
 * Comando `casa` del telecomando: apre il menu Casa e aspetta di vederlo sulla lente, così l'esito
 * mandato alla pagina è vero. Subito dopo un avvio da freddo il DAT non sa ancora degli occhiali:
 * si aspetta anche quello, invece di rispondere "non collegati". Logica pura, si prova sulla JVM.
 */
class RemoteHome(private val env: Env) {

    interface Env {
        fun now(): Long
        fun sleep(ms: Long)
        /** "Casa sugli occhiali" accesa. */
        fun enabled(): Boolean
        /** Occhiali registrati e non scollegati: aprire ha senso. */
        fun usable(): Boolean
        /** Almeno un paio di occhiali davvero collegato. */
        fun connected(): Boolean
        /** Menu aperto, anche se non ancora sulla lente. */
        fun active(): Boolean
        /** Menu sulla lente, o aperto dietro una manovra, un avviso o una conferma. */
        fun onLens(): Boolean
        /** false = rifiutato. Con il menu già aperto rinnova solo il suo tempo. */
        fun open(): Boolean
        fun close(why: String)
    }

    /** Bloccante, al più [waitMs]. null = menu aperto, altrimenti uno di [RemoteReason]. */
    fun open(waitMs: Long): String? {
        if (!env.enabled()) return RemoteReason.HOME_OFF
        val until = env.now() + waitMs
        if (!waitFor(until) { env.usable() }) return RemoteReason.GLASSES_DISCONNECTED
        val mine = !env.active()
        if (!env.open()) return failed()
        // Chiuso da altri mentre si apriva (Stop, medio, una live che parte): inutile aspettare
        waitFor(until) { env.onLens() || !env.active() }
        if (env.onLens()) return null
        // Alla pagina si dice "non aperto": il menu non deve comparire da solo più tardi
        if (mine && env.active()) env.close("mai arrivato sulla lente (telecomando)")
        return failed()
    }

    private fun failed(): String = if (env.connected()) RemoteReason.LENS_FAILED else RemoteReason.GLASSES_DISCONNECTED

    private fun waitFor(until: Long, ok: () -> Boolean): Boolean {
        while (!ok()) {
            if (env.now() >= until) return false
            env.sleep(POLL_MS)
        }
        return true
    }

    companion object {
        private const val POLL_MS = 50L
    }
}
