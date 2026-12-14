package com.jarvis.voice.mobile.glasses.nav

import org.json.JSONObject

/**
 * Navigazione interrotta dalla morte del processo (DESIGN-navigazione.md 1.8 e 2f): all'avvio di
 * una navigazione reale il motore salva destinazione, modo e ora in [NavPrefs] (file escluso dal
 * backup), alla fine (stop, arrivo, errore) la cancella. Se il processo muore a metà, al riavvio
 * il record c'è ancora: per [MAX_AGE_MS] una notifica offre "Navigazione interrotta, tocca per
 * riprendere". Le simulazioni non si salvano (riprenderle non serve).
 *
 * Logica pura (JSON e scadenza), test JVM. Il contenuto MAI nei log: ha le coordinate.
 */
data class NavResumeRecord(
    val destination: NavDestination,
    val mode: NavTravelMode,
    /** `System.currentTimeMillis()` all'avvio: sopravvive al riavvio, a differenza di elapsedRealtime. */
    val startedEpochMs: Long,
) {
    override fun toString(): String = "NavResumeRecord(mode=$mode)"
}

object NavResume {

    /** Dopo tanto la navigazione interrotta non si offre più. */
    const val MAX_AGE_MS = 30 * 60_000L

    fun toJson(r: NavResumeRecord): String = JSONObject().apply {
        put("label", r.destination.label)
        when (val d = r.destination) {
            is NavDestination.Place -> put("placeId", d.placeId)
            is NavDestination.Coordinates -> put("lat", d.point.lat).put("lng", d.point.lng)
        }
        put("mode", r.mode.name)
        put("startedEpochMs", r.startedEpochMs)
    }.toString()

    fun parse(json: String?): NavResumeRecord? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val o = JSONObject(json)
            val label = o.optString("label")
            val dest: NavDestination = when {
                o.has("placeId") -> NavDestination.Place(o.getString("placeId"), label)
                o.has("lat") && o.has("lng") -> NavDestination.Coordinates(GeoPoint(o.getDouble("lat"), o.getDouble("lng")), label)
                else -> return null
            }
            val mode = NavTravelMode.entries.firstOrNull { it.name == o.optString("mode") } ?: return null
            NavResumeRecord(dest, mode, o.optLong("startedEpochMs", 0L))
        }.getOrNull()
    }

    /** Il record [r] vale ancora a [nowEpochMs] (non più vecchio di [MAX_AGE_MS], non nel futuro). */
    fun fresh(r: NavResumeRecord, nowEpochMs: Long): Boolean {
        val age = nowEpochMs - r.startedEpochMs
        return age in 0..MAX_AGE_MS
    }
}
