package com.jarvis.voice.mobile.glasses

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.jarvis.voice.shared.hub.LiveGeo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Posizione del telefono per Jarvis" (build "glasses", 14/12): la posizione del telefono va
 * all'hub nell'offer della live (`geo`) e durante la live (messaggio `geo`), così Jarvis sa dove
 * sei anche fuori casa (il 14/12 suggeriva ristoranti a Castel Volturno con Marco a Milano).
 *
 * Fused location di Play services (la build "glasses" li richiede già per FCM e Wearable):
 * `getCurrentLocation` a consumo bilanciato (Wi-Fi e celle, niente GPS acceso apposta), un fix in
 * cache fino a [CACHE_MAX_AGE_MS] vale subito. L'offer aspetta al più [OFFER_WAIT_MS] dall'inizio
 * della lettura (che parte già all'ingresso Live, [prefetch]); senza fix in tempo, l'ultima
 * posizione nota se ha meno di [LiveGeo.MAX_FALLBACK_AGE_MS], altrimenti niente `geo` (il fix
 * arriva poi con il messaggio `geo` della live).
 *
 * Permesso: si chiede la posizione precisa, basta l'approssimativa. Nei turni classici
 * (orchestrator) niente posizione: l'orchestrator non la usa ancora. Le coordinate non vanno MAI
 * nei log: solo has_geo, precisione ed età.
 */
object PhoneGeo {
    private const val TAG = "JarvisGeo"

    /** Attesa massima del fix per l'offer, dall'inizio della lettura. */
    const val OFFER_WAIT_MS = 1_500L
    /** Durata massima di una lettura (poi la usa la live, se l'offer non l'ha aspettata). */
    const val FIX_TIMEOUT_MS = 10_000L
    /** Ogni quanto la live rilegge la posizione (e decide con [com.jarvis.voice.shared.hub.GeoUpdates]). */
    const val LIVE_CHECK_MS = 60_000L
    /** Fix in cache del sistema accettato da getCurrentLocation senza una lettura nuova. */
    private const val CACHE_MAX_AGE_MS = 30_000L
    /** Lettura finita da meno di così: la si riusa invece di farne un'altra. */
    private const val REUSE_MS = 5_000L
    /** Attesa massima dell'ultima posizione nota (di solito risponde in pochi ms). */
    private const val LAST_WAIT_MS = 300L

    enum class Permission { PRECISE, APPROXIMATE, NONE }

    /**
     * Il foreground service ha il tipo location e con esso l'accesso alla posizione a telefono
     * bloccato (vedi DatGlassesBridge.fgsTypeAttempts e [onForegroundType]).
     */
    @Volatile var fgsHasLocation = false
        private set

    private class Reading(val startedAt: Long) {
        val fix = CompletableDeferred<Location?>()
        @Volatile var endedAt = 0L
    }

    private val lock = Any()
    @Volatile private var reading: Reading? = null

    fun permission(context: Context): Permission = when {
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION) -> Permission.PRECISE
        granted(context, Manifest.permission.ACCESS_COARSE_LOCATION) -> Permission.APPROXIMATE
        else -> Permission.NONE
    }

    /** Permessi da chiedere insieme: Android 12+ fa scegliere tra precisa e approssimativa. */
    val PERMISSIONS = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    /** Opzione accesa e permesso concesso (precisa o approssimativa). */
    fun wanted(context: Context): Boolean =
        GlassesPrefs(context.applicationContext).phoneLocation && permission(context) != Permission.NONE

    /** Posizione accesa nelle impostazioni del telefono (spenta = nessun fix, anche col permesso). */
    fun locationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return LocationManagerCompat.isLocationEnabled(lm)
    }

    /**
     * Tipo accettato da startForeground. Su Android 11-13 il tipo location preso da background non
     * lancia eccezioni ma non dà la posizione ("while-in-use"): vale solo se l'app era in primo
     * piano. Da Android 14 un rifiuto è un'eccezione, quindi un tipo accettato vale; su Android 10
     * il limite non c'è.
     */
    fun onForegroundType(context: Context, type: Int) {
        val withType = type and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0
        val sdk = Build.VERSION.SDK_INT
        fgsHasLocation = withType && (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            sdk < Build.VERSION_CODES.R || appInForeground())
        if (withType) Log.i(TAG, "foreground service con il tipo location: posizione ${if (fgsHasLocation) "attiva" else "solo con l'app aperta"}")
    }

    /** L'app ha un'activity in primo piano (importanza FOREGROUND, sotto il foreground service). */
    private fun appInForeground(): Boolean = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    /** Il service gira senza il tipo location ma ora potrebbe averlo (permesso appena concesso). */
    fun fgsUpgradeWanted(context: Context): Boolean = wanted(context) && !fgsHasLocation

    /** Ingresso Live: la lettura parte subito, l'offer arriva dopo la risposta dell'orchestrator. */
    fun prefetch(context: Context) {
        if (wanted(context)) reading(context)
    }

    /**
     * Posizione per l'offer, sul thread dell'hub (blocca al più fino a [OFFER_WAIT_MS] dall'inizio
     * della lettura, più [LAST_WAIT_MS] per il ripiego). null = niente `geo`.
     */
    fun forOffer(context: Context): LiveGeo? {
        if (!GlassesPrefs(context.applicationContext).phoneLocation) return null
        if (permission(context) == Permission.NONE) {
            Log.i(TAG, "offer senza geo: permesso di posizione non concesso")
            return null
        }
        val r = reading(context)
        val wait = (r.startedAt + OFFER_WAIT_MS - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        val geo = runBlocking {
            withTimeoutOrNull(wait) { r.fix.await() }?.let(::toGeo)?.also { log("offer", it, "fix attuale") }
                ?: lastKnown(context)?.also { log("offer", it, "ultima posizione nota") }
        }
        if (geo == null) {
            Log.i(TAG, "offer senza geo: nessun fix in ${OFFER_WAIT_MS} ms né recente" +
                if (locationEnabled(context)) "" else " (posizione spenta sul telefono)")
        }
        return geo
    }

    /**
     * Posizione durante la live (attende fino a [FIX_TIMEOUT_MS]). [allowLast] = senza fix, l'ultima
     * posizione nota recente (quando all'hub non è ancora arrivato niente).
     */
    suspend fun current(context: Context, allowLast: Boolean): LiveGeo? {
        if (!wanted(context)) return null
        val r = reading(context)
        return withTimeoutOrNull(FIX_TIMEOUT_MS + 1_000L) { r.fix.await() }?.let(::toGeo)
            ?: if (allowLast) lastKnown(context) else null
    }

    /**
     * Posizione per la ricerca della navigazione a voce (DESIGN-nav-voce.md 3.4.9). Solo il
     * permesso Android, NON l'opzione "Posizione del telefono per Jarvis" (che riguarda l'invio
     * all'hub e a Hermes): queste coordinate vanno solo a Google Places e restano nel processo,
     * come nella schermata Navigazione. Lettura bilanciata (fix in cache di 30 s), attesa al più
     * [waitMs], poi l'ultima posizione nota di al più 10 minuti. Bloccante: mai dal thread
     * principale. null = permesso assente o nessun fix. Il fix agganciato della guida lo passa il
     * chiamante, quando c'è.
     */
    fun forNav(context: Context, waitMs: Long = NAV_WAIT_MS): LiveGeo? {
        if (permission(context) == Permission.NONE) {
            Log.i(TAG, "navigazione a voce: permesso di posizione non concesso")
            return null
        }
        val r = reading(context)
        val geo = runBlocking {
            withTimeoutOrNull(waitMs.coerceAtLeast(1L)) { r.fix.await() }?.let(::toGeo)?.also { log("navigazione a voce", it, "fix attuale") }
                ?: lastKnown(context)?.also { log("navigazione a voce", it, "ultima posizione nota") }
        }
        if (geo == null) {
            Log.i(TAG, "navigazione a voce: nessun fix in $waitMs ms né recente" +
                if (locationEnabled(context)) "" else " (posizione spenta sul telefono)")
        }
        return geo
    }

    /** Attesa del fix per la ricerca della navigazione a voce (3.6). */
    const val NAV_WAIT_MS = 2_000L

    /** Lettura in corso o appena finita, altrimenti una nuova. */
    @SuppressLint("MissingPermission")
    private fun reading(context: Context): Reading = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        reading?.let { r -> if (!r.fix.isCompleted || now - r.endedAt < REUSE_MS) return r }
        val r = Reading(now)
        reading = r
        try {
            val request = CurrentLocationRequest.Builder()
                .setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY)
                .setMaxUpdateAgeMillis(CACHE_MAX_AGE_MS)
                .setDurationMillis(FIX_TIMEOUT_MS)
                .build()
            LocationServices.getFusedLocationProviderClient(context.applicationContext)
                .getCurrentLocation(request, null)
                .addOnCompleteListener { t ->
                    val loc = if (t.isSuccessful) t.result else null
                    if (!t.isSuccessful) Log.w(TAG, "lettura della posizione fallita: ${t.exception?.javaClass?.simpleName}")
                    r.endedAt = SystemClock.elapsedRealtime()
                    r.fix.complete(loc)
                }
        } catch (e: Exception) {
            // SecurityException (permesso tolto), Play services assenti
            Log.w(TAG, "lettura della posizione non avviata: ${e.javaClass.simpleName}")
            r.endedAt = now
            r.fix.complete(null)
        }
        r
    }

    @SuppressLint("MissingPermission")
    private suspend fun lastKnown(context: Context): LiveGeo? = runCatching {
        withTimeoutOrNull(LAST_WAIT_MS) {
            LocationServices.getFusedLocationProviderClient(context.applicationContext).lastLocation.await()
        }
    }.getOrNull()?.let { loc -> toGeo(loc)?.takeIf { it.ageS * 1_000L <= LiveGeo.MAX_FALLBACK_AGE_MS } }

    private fun toGeo(loc: Location): LiveGeo? {
        val ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
        return LiveGeo.of(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy.toDouble() else null, ageMs)
    }

    /** Mai le coordinate. */
    private fun log(what: String, geo: LiveGeo, source: String) = Log.i(TAG, "$what: ${geo.logFields()} ($source)")

    private fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
