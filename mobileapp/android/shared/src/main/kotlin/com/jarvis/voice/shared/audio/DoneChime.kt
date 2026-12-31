package com.jarvis.voice.shared.audio

import com.jarvis.voice.shared.protocol.AudioFormat
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Suono di "fatto" dei comandi veloci: due note brevi (La5, Mi6), PCM 16 kHz mono come il TTS,
 * calcolato qui invece che da un file. In testa c'è silenzio: un'uscita Bluetooth ferma perde i primi
 * istanti mentre si sveglia (180 ms, come il suono del server per i device personali). In coda c'è silenzio: un AudioTrack in streaming comincia a
 * suonare solo quando il suo buffer (160 ms o più, col Bluetooth) è pieno.
 */
object DoneChime {
    private const val HEAD_MS = 180
    private const val NOTE_MS = 110
    private const val TOTAL_MS = HEAD_MS + 700
    private const val FADE_MS = 12
    private const val LEVEL = 0.25 * Short.MAX_VALUE
    private val NOTES_HZ = doubleArrayOf(880.0, 1318.5)

    val pcm: ShortArray by lazy {
        val perMs = AudioFormat.SAMPLE_RATE / 1000
        val note = NOTE_MS * perMs
        val fade = (FADE_MS * perMs).toDouble()
        ShortArray(TOTAL_MS * perMs) {
            val i = it - HEAD_MS * perMs
            val n = i / note
            if (i < 0 || n >= NOTES_HZ.size) return@ShortArray 0
            val t = i % note
            val gain = min(1.0, min(t, note - 1 - t) / fade)   // attacco e coda sfumati: niente scatti
            (LEVEL * gain * sin(2 * PI * NOTES_HZ[n] * t / AudioFormat.SAMPLE_RATE)).toInt().toShort()
        }
    }
}
