package com.jarvis.voice.glasses

/**
 * Sveglia di fine giro del pilota della lente (0.7.4, review punto 10): dopo ogni giro il pilota
 * si risveglia da solo solo per uno spegnimento automatico ancora da venire. Fino alla 0.7.3 (e già
 * nella 0.7.0) la sveglia andava a [LensAutoOff.offAt] anche quando era nel passato: offAt resta
 * sull'istante scaduto finché non arriva una novità, la sveglia "fra 0 ms" rifaceva girare il
 * pilota subito, a ogni giro, per sempre (P2 del 15/12: circa 6000 giri al secondo con la
 * navigazione, 50.000 disegni negli 8 s dell'arrivo).
 *
 * Logica pura, testata in JVM con un pilota simulato (`PilotWakeTest`).
 */
object PilotWake {

    /**
     * Ritardo della sveglia dello spegnimento a fine giro, in ms; null = nessuna sveglia. Mai 0 o
     * negativo: uno spegnimento già passato non sveglia (la lente si spegne al giro che lo vede, e
     * i giri dopo arrivano da eventi veri: tick, posizione, ritmo, comandi).
     */
    fun offDelayMs(offAt: Long?, nowMs: Long): Long? = offAt?.takeIf { it > nowMs }?.let { it - nowMs }
}
