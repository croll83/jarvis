package com.jarvis.voice.mobile.glasses.remote

import org.json.JSONArray
import org.json.JSONObject

/**
 * Coda del diario remoto (DIAGNOSI-066.md, sezione 7): eventi brevi dell'app con ora e numero
 * progressivo, mandati a glasses-remote a pacchetti ([RemoteDiary]). Solo logica, senza Android:
 * si prova sulla JVM.
 *
 * Limiti voluti:
 *  - al più [maxEvents] eventi in coda (in memoria): oltre, via i più vecchi, contati nel
 *    prossimo pacchetto con un evento `diary_dropped` (`seq` 0, `d.n` = quanti);
 *  - un pacchetto non supera [maxBytes] di JSON né [MAX_BATCH_EVENTS] eventi (glasses-remote
 *    accetta al più 16 KiB e 50 eventi);
 *  - privacy per costruzione ([clean]): chiavi come quelle del servizio (`[a-z_]{1,24}`), mai
 *    quelle vietate da [forbiddenKey] (coordinate, segreti, trascrizioni, anche come parte
 *    separata da `_`: il servizio rifiuterebbe tutto il pacchetto), valori semplici e stringhe
 *    tagliate a [MAX_STRING]. Chi chiama passa solo stati, nomi di errori, durate e le nostre
 *    frasi fisse.
 *
 * Formato del pacchetto (POST /phone/diary, glasses-remote `diary.py`):
 * ```
 * {"v":1,"app":"0.6.7-glasses",
 *  "events":[{"t":1765734629409,"seq":1,"k":"voice_channel","d":{"state":"LISTENING"}}, ...]}
 * ```
 * `seq` cresce di uno a ogni evento del processo (riparte da 1 a ogni avvio, che apre con
 * l'evento `app`), `t` è l'ora del telefono in ms (epoch), `k` il tipo, `d` i campi del tipo.
 */
class DiaryBuffer(
    private val clock: () -> Long,
    private val maxEvents: Int = MAX_EVENTS,
) {
    class Event(val seq: Long, val json: JSONObject)

    /** Pacchetto pronto: [json] da mandare, poi [confirm] (consegnato o da buttare). */
    class Batch(val json: String, val count: Int, val lastSeq: Long, val dropped: Int)

    private val queue = ArrayDeque<Event>()
    private var seq = 0L
    private var dropped = 0
    /** Ultimo `seq` dell'ultimo pacchetto uscito da [batch] e non ancora confermato (0 = nessuno). */
    private var inFlight = 0L
    /**
     * Eventi del pacchetto in volo tolti per coda piena: persi solo se il pacchetto non arriva
     * (al prossimo [batch]), consegnati con [confirm].
     */
    private var evictedInFlight = 0

    val size: Int @Synchronized get() = queue.size

    /** Eventi persi (coda piena, evento troppo grande) non ancora riportati in un pacchetto. */
    val pendingDropped: Int @Synchronized get() = dropped

    /** Accoda un evento; i campi passano da [clean]. Torna il suo numero progressivo. */
    @Synchronized
    fun add(ev: String, fields: Map<String, Any?> = emptyMap()): Long {
        val n = ++seq
        val d = JSONObject()
        clean(fields).forEach { (k, v) -> d.put(k, v) }
        val o = JSONObject().put("t", clock()).put("seq", n).put("k", cleanName(ev)).put("d", d)
        queue.addLast(Event(n, o))
        while (queue.size > maxEvents) {
            if (queue.removeFirst().seq <= inFlight) evictedInFlight++ else dropped++
        }
        return n
    }

    /**
     * Il prossimo pacchetto per l'app [app], al più [maxBytes] di JSON (in UTF-8) e
     * [MAX_BATCH_EVENTS] eventi, almeno uno; null con la coda vuota. Un evento che da solo non ci
     * sta si butta (e si conta).
     */
    @Synchronized
    fun batch(maxBytes: Int, app: String): Batch? {
        // Il pacchetto di prima non è stato confermato: i suoi eventi tolti dalla coda sono persi
        dropped += evictedInFlight
        evictedInFlight = 0
        inFlight = 0
        while (queue.isNotEmpty()) {
            val lost = dropped
            val events = JSONArray()
            if (lost > 0) {
                events.put(JSONObject().put("t", clock()).put("seq", 0).put("k", "diary_dropped")
                    .put("d", JSONObject().put("n", lost)))
            }
            val first = events.length()
            var last = 0L
            var count = 0
            for (e in queue) {
                if (count >= MAX_BATCH_EVENTS - first) break
                events.put(e.json)
                if (bytes(wrap(app, events)) > maxBytes) {
                    events.remove(events.length() - 1)
                    break
                }
                last = e.seq
                count++
            }
            if (count > 0) {
                inFlight = last
                return Batch(wrap(app, events), count, last, lost)
            }
            // Il primo evento da solo supera il limite: non partirà mai
            queue.removeFirst()
            dropped++
        }
        return null
    }

    /** [b] consegnato, oppure da buttare (rifiutato per sempre): fuori dalla coda. */
    @Synchronized
    fun confirm(b: Batch) {
        while (queue.isNotEmpty() && queue.first().seq <= b.lastSeq) queue.removeFirst()
        dropped = (dropped - b.dropped).coerceAtLeast(0)
        if (b.lastSeq == inFlight) {
            evictedInFlight = 0
            inFlight = 0
        }
    }

    /** Butta tutto (token rifiutato): gli eventi persi si contano nel prossimo pacchetto. */
    @Synchronized
    fun clear() {
        dropped += queue.size + evictedInFlight
        evictedInFlight = 0
        inFlight = 0
        queue.clear()
    }

    private fun wrap(app: String, events: JSONArray): String =
        JSONObject().put("v", 1).put("app", app).put("events", events).toString()

    private fun bytes(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    companion object {
        const val MAX_EVENTS = 120
        /** glasses-remote: al più 50 eventi per pacchetto (DIARY_MAX_EVENTS). */
        const val MAX_BATCH_EVENTS = 50
        const val MAX_FIELDS = 16
        /** glasses-remote taglia comunque a 120 (STR_MAX). */
        const val MAX_STRING = 120
        /** Metà dei 16 KiB di glasses-remote (DIARY_MAX_BODY). */
        const val MAX_BYTES = 8 * 1024

        /**
         * Chiavi vietate, intere ([FORBIDDEN_KEYS]) o come parte separata da `_`
         * ([FORBIDDEN_PARTS]): le stesse di glasses-remote (`diary.py`), che per una sola di
         * queste rifiuta tutto il pacchetto. `lat_ms` (latenza) resta ammessa.
         */
        val FORBIDDEN_KEYS = setOf("lat", "loc", "location")
        val FORBIDDEN_PARTS = setOf(
            "latitude", "longitude", "lon", "lng", "coord", "coords", "gps", "geo", "position",
            "token", "secret", "password", "pwd", "auth", "bearer", "sig", "fid", "cookie",
            "transcript", "transcription", "utterance", "stt", "speech",
        )
        /** Come RE_KEY di glasses-remote: niente cifre, al più 24 caratteri. */
        private val KEY = Regex("^[a-z_]{1,24}$")

        fun forbiddenKey(key: String): Boolean =
            key in FORBIDDEN_KEYS || key.split('_').any { it in FORBIDDEN_PARTS }

        /** Nome dell'evento (`k`): come una chiave, altrimenti "event". */
        fun cleanName(ev: String): String = ev.takeIf { KEY.matches(it) } ?: "event"

        /**
         * Campi ammessi nel diario: chiavi `[a-z_]{1,24}` non vietate ([forbiddenKey]), valori
         * booleani, numeri finiti, enum (il nome) e stringhe stampabili lunghe al più
         * [MAX_STRING]; null si salta, il resto diventa testo tagliato. Al più [MAX_FIELDS].
         */
        fun clean(fields: Map<String, Any?>): Map<String, Any> {
            val out = LinkedHashMap<String, Any>()
            for ((k, v) in fields) {
                if (out.size >= MAX_FIELDS) break
                if (v == null || !KEY.matches(k) || forbiddenKey(k)) continue
                val value: Any = when (v) {
                    is Boolean, is Int, is Long -> v
                    is Double -> if (v.isFinite()) v else continue
                    is Float -> if (v.isFinite()) v.toDouble() else continue
                    is Number -> v.toLong()
                    is Enum<*> -> v.name
                    else -> text(v.toString())
                }
                out[k] = value
            }
            return out
        }

        private fun text(s: String): String {
            val printable = s.filter { !it.isISOControl() }
            return if (printable.length <= MAX_STRING) printable else printable.take(MAX_STRING - 1) + "…"
        }
    }
}
