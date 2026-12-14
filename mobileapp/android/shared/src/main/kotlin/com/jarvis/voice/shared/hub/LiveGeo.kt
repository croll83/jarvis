package com.jarvis.voice.shared.hub

import org.json.JSONObject
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Posizione del telefono per l'hub (opzione "Posizione del telefono per Jarvis" degli occhiali):
 * chiave `geo` {lat, lon, acc_m, age_s} al primo livello dell'offer, accanto a `device` e `video`,
 * e durante la live il messaggio `{"type":"geo","call_id",lat,lon,acc_m,age_s}` (interfaccia
 * fissata con l'hub il 14/12, voice_live_hub/position.py). [accM] null = precisione non nota,
 * [ageS] = età del fix quando parte. Le coordinate non vanno MAI nei log: solo [logFields].
 */
data class LiveGeo(val lat: Double, val lon: Double, val accM: Double?, val ageS: Long) {

    /** Oggetto `geo` dell'offer: coordinate a 6 decimali (circa 10 cm), precisione in metri interi. */
    fun toJson(): JSONObject {
        val o = JSONObject().put("lat", round6(lat)).put("lon", round6(lon))
        accM?.let { o.put("acc_m", it.roundToInt()) }
        o.put("age_s", ageS)
        return o
    }

    /** Quel che un log può dire: mai le coordinate. */
    fun logFields(): String = "has_geo=true acc_m=${accM?.roundToInt() ?: "-"} age_s=$ageS"

    /** Anche un `"$geo"` in un log futuro non stampa le coordinate (data class: sarebbero lì). */
    override fun toString(): String = "LiveGeo(${logFields()})"

    companion object {
        /** Spostamento oltre cui un `geo` nuovo parte subito nella live. */
        const val MIN_MOVE_M = 300.0
        /** Senza spostamenti, un `geo` nuovo nella live al più ogni tanto (età del fix aggiornata). */
        const val MAX_INTERVAL_MS = 5 * 60_000L
        /** Ultima posizione nota del telefono accettata come ripiego, al più così vecchia. */
        const val MAX_FALLBACK_AGE_MS = 10 * 60_000L
        /** Oltre questa età l'hub scarta il fix (position.py, GEO_MAX_AGE_S). */
        const val HUB_MAX_AGE_S = 3_600L
        /** Oltre questa precisione l'hub scarta il fix (position.py, GEO_MAX_ACC_M). */
        const val HUB_MAX_ACC_M = 50_000.0
        private const val EARTH_RADIUS_M = 6_371_000.0

        /** Fix valido per l'hub, altrimenti null (coordinate fuori intervallo, troppo vecchio o vago). */
        fun of(lat: Double, lon: Double, accM: Double?, ageMs: Long): LiveGeo? {
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            val acc = accM?.takeIf { it.isFinite() && it >= 0.0 }
            if (acc != null && acc > HUB_MAX_ACC_M) return null
            val ageS = (ageMs.coerceAtLeast(0L) / 1_000.0).roundToLong()
            if (ageS > HUB_MAX_AGE_S) return null
            return LiveGeo(lat, lon, acc, ageS)
        }

        /** Messaggio `geo` della live (call_id compreso, come gli altri messaggi del peer). */
        fun messageJson(callId: String, geo: LiveGeo): String {
            val o = geo.toJson()
            val m = JSONObject().put("type", "geo").put("call_id", callId)
            for (k in o.keys()) m.put(k, o.get(k))
            return m.toString()
        }

        /** Distanza in metri (haversine). */
        fun distanceM(a: LiveGeo, b: LiveGeo): Double {
            val p1 = Math.toRadians(a.lat)
            val p2 = Math.toRadians(b.lat)
            val dp = p2 - p1
            val dl = Math.toRadians(b.lon - a.lon)
            val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * EARTH_RADIUS_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }

        private fun round6(v: Double): Double = Math.round(v * 1_000_000.0) / 1_000_000.0
    }
}

/**
 * Quando mandare un `geo` nuovo durante la live: al primo fix (se l'offer non l'aveva), quando il
 * telefono si è spostato di più di [LiveGeo.MIN_MOVE_M] (e più della precisione del fix nuovo, così
 * il rumore di un fix da celle non conta come spostamento), o comunque ogni
 * [LiveGeo.MAX_INTERVAL_MS]. Non thread-safe: la usa un solo loop. Tempi in ms di un orologio
 * monotono.
 */
class GeoUpdates {
    var lastSent: LiveGeo? = null
        private set
    private var lastSentAt = 0L

    fun noteSent(geo: LiveGeo, nowMs: Long) {
        lastSent = geo
        lastSentAt = nowMs
    }

    fun shouldSend(fix: LiveGeo, nowMs: Long): Boolean {
        val last = lastSent ?: return true
        if (nowMs - lastSentAt >= LiveGeo.MAX_INTERVAL_MS) return true
        val moved = LiveGeo.distanceM(last, fix)
        return moved > LiveGeo.MIN_MOVE_M && moved > (fix.accM ?: 0.0)
    }
}
