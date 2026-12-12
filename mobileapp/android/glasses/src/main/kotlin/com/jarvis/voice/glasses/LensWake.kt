package com.jarvis.voice.glasses

/**
 * Strategia per tenere accesa la lente durante una sessione: il Display si oscura a ~20 s e
 * dorme a ~25 s di inattività, e non è confermato che sendContent lo risvegli (#152).
 *
 * TODO(fase 0 DAT, DAT-FASE0.md T2/T2b): HOOK NON TARATO. Default [None]; il keep-alive
 * reinvia la card corrente ogni N secondi e va scelto (o scartato) con le misure sugli
 * occhiali veri.
 */
sealed class LensWake {
    /** Nessun reinvio: la lente si spegne da sola, il prossimo cambio di stato la aggiorna. */
    object None : LensWake()

    /** Reinvia la card corrente ogni [seconds] secondi mentre la sessione è aperta. */
    data class KeepAlive(val seconds: Int) : LensWake()

    fun encode(): String = when (this) {
        None -> NONE
        is KeepAlive -> "$KEEPALIVE_PREFIX$seconds"
    }

    companion object {
        private const val NONE = "none"
        private const val KEEPALIVE_PREFIX = "keepalive:"
        const val MIN_SECONDS = 5
        const val MAX_SECONDS = 60

        val DEFAULT: LensWake = None

        /** Scelte proposte nelle impostazioni (le prove della fase 0 usano 10, 15 e 20 s). */
        val CHOICES: List<LensWake> = listOf(None, KeepAlive(10), KeepAlive(15), KeepAlive(20))

        /** Valore salvato → strategia; qualsiasi valore non valido torna al default. */
        fun parse(value: String?): LensWake {
            val v = value?.trim()?.lowercase() ?: return DEFAULT
            if (v == NONE) return None
            if (!v.startsWith(KEEPALIVE_PREFIX)) return DEFAULT
            val s = v.removePrefix(KEEPALIVE_PREFIX).toIntOrNull() ?: return DEFAULT
            return if (s in MIN_SECONDS..MAX_SECONDS) KeepAlive(s) else DEFAULT
        }
    }
}
