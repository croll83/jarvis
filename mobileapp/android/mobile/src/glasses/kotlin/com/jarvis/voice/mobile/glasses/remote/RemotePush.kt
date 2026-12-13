package com.jarvis.voice.mobile.glasses.remote

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Messaggi FCM di glasses-remote (TELECOMANDO.md, sezione 11.3): solo `data`, tutti firmati.
 *
 *   K_push = HMAC-SHA256(PHONE_TOKEN in UTF-8, "jr-push-v1")
 *   sig    = base64url senza padding(HMAC-SHA256(K_push, "jrp1\n" + t + "\n" + a + "\n" + id + "\n" + exp))
 *
 * `a` è `cmd` per i comandi, `kind` per gli avvisi, vuoto per `pair`, `test` e `show`. Ogni messaggio ha
 * `t`, `v` ("1"), `id`, `exp` (millisecondi epoch dell'orologio del servizio) e `sig`. Né Google
 * né chi ruba le credenziali FCM del servizio può accendere il microfono: senza il token del
 * telefono la firma non torna e il messaggio si scarta in silenzio.
 */
object RemotePush {
    const val VERSION = "1"
    private const val KEY_LABEL = "jr-push-v1"
    private const val SIG_VERSION = "jrp1"

    /** Validità di un comando sull'orologio del servizio (`exp` = invio + 4 s). */
    const val CMD_TTL_MS = 4_000L

    sealed interface Msg {
        val id: String
        val exp: Long
    }

    data class Cmd(override val id: String, val cmd: RemoteCmd, override val exp: Long) : Msg
    data class Pair(override val id: String, val pairId: String, override val exp: Long) : Msg
    data class Alert(override val id: String, val kind: String, val n: Int, override val exp: Long) : Msg
    data class Test(override val id: String, override val exp: Long) : Msg
    /** Contenuto per la lente (D): solo l'id, il contenuto si scarica da glasses-remote in tailnet. */
    data class Show(override val id: String, override val exp: Long) : Msg

    fun pushKey(phoneToken: String): ByteArray = hmac(phoneToken.toByteArray(Charsets.UTF_8), KEY_LABEL)

    fun canonical(t: String, a: String, id: String, exp: String): String = "$SIG_VERSION\n$t\n$a\n$id\n$exp"

    /** `a` del messaggio: il comando, il tipo di avviso, oppure vuoto. */
    fun subject(data: Map<String, String>): String = when (data["t"]) {
        "cmd" -> data["cmd"].orEmpty()
        "alert" -> data["kind"].orEmpty()
        else -> ""
    }

    fun sign(key: ByteArray, data: Map<String, String>): String =
        b64u(hmac(key, canonical(data["t"].orEmpty(), subject(data), data["id"].orEmpty(), data["exp"].orEmpty())))

    /** Firma a tempo costante; accetta anche base64url con il padding. */
    fun verify(key: ByteArray, data: Map<String, String>): Boolean {
        val got = data["sig"]?.trimEnd('=') ?: return false
        if (got.isEmpty() || got.length > 64) return false
        return MessageDigest.isEqual(sign(key, data).toByteArray(), got.toByteArray())
    }

    private fun hmac(key: ByteArray, msg: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(msg.toByteArray(Charsets.UTF_8))
    }

    private fun b64u(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
}

/**
 * Filtro dei messaggi FCM in arrivo: firma, versione, id già visti (ultimi [capacity]), scadenza.
 * Un comando arrivato tardi non deve mai accendere il microfono: `exp` è l'orario del servizio
 * + 4 s; [RemoteDispatcher] ricontrolla sul thread principale. Si assume l'orologio del telefono
 * allineato a quello del server entro circa 1 s (NTP).
 */
class RemotePushGate(
    private val clock: () -> Long,
    private val capacity: Int = 64,
) {
    sealed interface Verdict {
        data class Accept(val msg: RemotePush.Msg) : Verdict
        /** Comando valido ma da rifiutare con un ack (scaduto, sconosciuto). */
        data class Reject(val id: String, val reason: String) : Verdict
        /** Firma sbagliata, malformato, ripetuto, scaduto senza ack: nessuna risposta. */
        data class Drop(val why: String) : Verdict
    }

    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun check(data: Map<String, String>, key: ByteArray): Verdict {
        if (!RemotePush.verify(key, data)) return Verdict.Drop("firma non valida")
        if (data["v"] != RemotePush.VERSION) return Verdict.Drop("versione ${data["v"]}")
        val id = data["id"].orEmpty()
        if (id.isEmpty() || id.length > MAX_ID_LEN) return Verdict.Drop("id non valido")
        val exp = data["exp"]?.toLongOrNull() ?: return Verdict.Drop("exp non valido")
        if (!seen.add(id)) return Verdict.Drop("id già visto")
        while (seen.size > capacity) seen.remove(seen.first())
        val now = clock()
        // Scaduto, oppure troppo nel futuro (orologio di uno dei due sbagliato): mai eseguire
        val future = if (data["t"] == "show") SHOW_MAX_FUTURE_MS else MAX_FUTURE_MS
        val expired = exp <= now || exp > now + future
        return when (data["t"]) {
            "cmd" -> {
                if (expired) return Verdict.Reject(id, RemoteReason.EXPIRED)
                val cmd = RemoteCmd.of(data["cmd"]) ?: return Verdict.Reject(id, RemoteReason.UNKNOWN_CMD)
                Verdict.Accept(RemotePush.Cmd(id, cmd, exp))
            }
            "pair" -> {
                val pairId = data["pair_id"].orEmpty()
                // pair_id non è nella firma: deve coincidere con l'id firmato (il servizio li manda uguali)
                if (pairId.isEmpty() || pairId != id) return Verdict.Drop("pair_id non valido")
                if (exp <= now) return Verdict.Drop("abbinamento scaduto")
                Verdict.Accept(RemotePush.Pair(id, pairId, exp))
            }
            // Avvisi a priorità normale: in Doze arrivano anche ore dopo, quindi niente scadenza
            "alert" -> Verdict.Accept(
                RemotePush.Alert(id, data["kind"].orEmpty().take(40), data["n"]?.toIntOrNull()?.coerceIn(0, 1_000_000) ?: 1, exp)
            )
            "test" -> if (expired) Verdict.Reject(id, RemoteReason.EXPIRED) else Verdict.Accept(RemotePush.Test(id, exp))
            // L'id finisce nell'URL di GET /phone/show/<id>: solo base64url
            "show" -> when {
                !SHOW_ID.matches(id) -> Verdict.Drop("id del contenuto non valido")
                expired -> Verdict.Reject(id, RemoteReason.EXPIRED)
                else -> Verdict.Accept(RemotePush.Show(id, exp))
            }
            else -> Verdict.Drop("tipo ${data["t"]} sconosciuto")
        }
    }

    companion object {
        const val MAX_ID_LEN = 64
        /** Il servizio manda exp = ora + 4 s (10 s la prova): oltre 15 s l'orologio di uno dei due è sbagliato. */
        const val MAX_FUTURE_MS = 15_000L
        /** `show` ha exp = invio + 20 s (DESIGN-fase3-4.md, 7.4): margine come per i comandi. */
        const val SHOW_MAX_FUTURE_MS = 25_000L
        val SHOW_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
