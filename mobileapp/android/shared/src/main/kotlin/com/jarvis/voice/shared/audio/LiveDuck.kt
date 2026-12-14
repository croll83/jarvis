package com.jarvis.voice.shared.audio

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Guadagno del parlato del modello con rampa, per abbassare Gemini senza scatti (DESIGN-navigazione.md,
 * 1.6: la voce del navigatore ha la precedenza nella live). Logica pura, testata in JVM.
 *
 * [apply] gira su un solo thread (quello che scrive nell'AudioTrack); [setTarget] da qualsiasi
 * thread. Il guadagno va dal valore attuale al bersaglio in [rampSamples] campioni, così
 * l'abbassamento e il ritorno non fanno clic. A guadagno pieno e fermo [apply] restituisce lo
 * stesso array (nessuna copia, nessun costo nella live normale).
 */
class Ducker(private val rampSamples: Int = DEFAULT_RAMP_SAMPLES) {

    @Volatile
    var target: Float = 1f
        private set

    /** Guadagno raggiunto dall'ultimo campione scritto (thread del player). */
    var current: Float = 1f
        private set

    fun setTarget(gain: Float) {
        target = gain.coerceIn(0f, 1f)
    }

    fun reset() {
        target = 1f
        current = 1f
    }

    fun apply(pcm: ShortArray): ShortArray {
        val t = target
        if (t == 1f && current == 1f) return pcm
        val out = ShortArray(pcm.size)
        var g = current
        val step = if (rampSamples <= 0) 1f else 1f / rampSamples
        for (i in pcm.indices) {
            if (g < t) g = minOf(t, g + step) else if (g > t) g = maxOf(t, g - step)
            out[i] = (pcm[i] * g).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        current = g
        return out
    }

    companion object {
        /** 30 ms a 24 kHz (voce del modello): abbastanza per non sentire il clic, corto per la precedenza. */
        const val DEFAULT_RAMP_SAMPLES = 720

        fun dbToGain(db: Float): Float = 10f.pow(db / 20f)
    }
}

/**
 * Stato condiviso tra la politica audio della navigazione (build glasses) e la live sul telefono
 * (`LocalLiveAudio`, `LiveAudioRouting`): niente dipendenze dal modulo della navigazione.
 *
 * - [ducker]: abbassamento della voce del modello mentre parla il navigatore (circa 12 dB);
 * - [micMuted]: microfono verso l'hub muto per la durata dell'istruzione più la coda, solo se la
 *   preferenza lo chiede ([LiveAudioRouting.filter] manda silenzio).
 *
 * Fuori dalla build glasses nessuno li tocca: guadagno pieno e microfono aperto, come sempre.
 */
object LiveDuck {
    /** Abbassamento di Gemini durante un'istruzione del navigatore (DESIGN 1.6). */
    const val DEFAULT_DUCK_DB = -12f

    val ducker = Ducker()

    @Volatile
    var micMuted: Boolean = false

    /** Accende o spegne l'abbassamento. */
    fun duck(on: Boolean, db: Float = DEFAULT_DUCK_DB) {
        ducker.setTarget(if (on) Ducker.dbToGain(db) else 1f)
    }

    /** Parlato del modello prima dell'AudioTrack (thread del player). */
    fun apply(pcm: ShortArray): ShortArray = ducker.apply(pcm)

    /** Fine navigazione: tutto come prima. */
    fun reset() {
        ducker.setTarget(1f)
        micMuted = false
    }
}
