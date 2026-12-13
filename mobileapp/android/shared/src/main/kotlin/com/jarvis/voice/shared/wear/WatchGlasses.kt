package com.jarvis.voice.shared.wear

import org.json.JSONObject
import java.security.SecureRandom

/**
 * Pulsante "Jarvis occhiali" dell'orologio (DESIGN-fase3-4.md, 6.1 e 7.4): comando dall'orologio
 * al telefono su [DataLayer.PATH_GLASSES] ed esito su [DataLayer.PATH_GLASSES_ACK]. Logica pura,
 * condivisa tra :wear e :mobile.
 */
object WatchGlasses {
    const val CMD_LIVE = "live"
    const val CMD_ASK = "ask"
    const val CMD_STOP = "stop"
    val COMMANDS = setOf(CMD_LIVE, CMD_ASK, CMD_STOP)

    const val RESULT_STARTED = "started"
    const val RESULT_STOPPED = "stopped"

    const val REASON_TAP_NEEDED = "tap_needed"
    const val REASON_GLASSES_DISCONNECTED = "glasses_disconnected"
    const val REASON_BUSY = "busy"
    const val REASON_MIC_DENIED = "mic_denied"
    const val REASON_NO_GLASSES_APP = "no_glasses_app"

    /**
     * Attesa dell'esito sull'orologio: più di [CMD_TTL_MS], perché il percorso WAKE (fino a 2,5 s
     * di attesa più l'avvio del service) e il Data Layer nei due sensi si sommano, e `exp` parte
     * dalla ricezione sul telefono (review 13/12: con 4 s l'orologio diceva "Telefono non
     * raggiungibile" a comando partito).
     */
    const val ACK_TIMEOUT_MS = 8_000L
    /** Validità del comando sul telefono (come `exp` del telecomando). */
    const val CMD_TTL_MS = 4_000L

    private val ID = Regex("^[0-9a-f]{8}$")
    private val rng = SecureRandom()

    data class Command(val cmd: String, val id: String)

    data class Ack(val id: String, val ok: Boolean, val result: String? = null, val reason: String? = null) {
        companion object {
            fun ok(id: String, result: String) = Ack(id, true, result = result)
            fun fail(id: String, reason: String) = Ack(id, false, reason = reason)
        }
    }

    /** Id del comando: 8 cifre esadecimali. */
    fun newId(): String = "%08x".format(rng.nextInt())

    fun commandBytes(cmd: String, id: String): ByteArray =
        JSONObject().put("cmd", cmd).put("id", id).toString().toByteArray(Charsets.UTF_8)

    /** null = comando sconosciuto, id non valido o JSON rotto. */
    fun parseCommand(payload: ByteArray): Command? {
        val o = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return null
        val cmd = o.optString("cmd")
        val id = o.optString("id")
        if (cmd !in COMMANDS || !ID.matches(id)) return null
        return Command(cmd, id)
    }

    fun ackBytes(ack: Ack): ByteArray {
        val o = JSONObject().put("id", ack.id).put("ok", ack.ok)
        if (ack.ok) o.put("result", ack.result ?: RESULT_STARTED) else o.put("reason", ack.reason ?: "")
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    fun parseAck(payload: ByteArray): Ack? {
        val o = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return null
        val id = o.optString("id")
        if (id.isEmpty()) return null
        val ok = o.optBoolean("ok", false)
        return if (ok) Ack(id, true, result = o.optString("result").ifEmpty { RESULT_STARTED })
        else Ack(id, false, reason = o.optString("reason"))
    }

    /** Testo breve sull'orologio per un esito ([cmd] = comando mandato); null = nessuna risposta. */
    fun message(cmd: String, ack: Ack?): String = when {
        ack == null -> "Telefono non raggiungibile"
        ack.ok && ack.result == RESULT_STOPPED -> "Occhiali fermati"
        ack.ok -> if (cmd == CMD_ASK) "Ti ascolto dagli occhiali" else "Live avviata"
        ack.reason == REASON_TAP_NEEDED -> "Tocca la notifica sul telefono"
        ack.reason == REASON_GLASSES_DISCONNECTED -> "Occhiali non collegati"
        ack.reason == REASON_BUSY -> "Jarvis è già occupato"
        ack.reason == REASON_MIC_DENIED -> "Microfono negato: apri Jarvis sul telefono"
        ack.reason == REASON_NO_GLASSES_APP -> "Sul telefono manca Jarvis per gli occhiali"
        else -> "Non avviato (${ack.reason})"
    }
}
