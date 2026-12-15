package com.jarvis.voice.mobile.glasses.nav

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * [MapTileSource] su Map Tiles API via OkHttp (DESIGN-navigazione.md, 1.3; compito 5 di N0). Le
 * chiamate REST stanno in [MapTilesClient] (provato coi test JVM); qui cache, coda e decodifica.
 *
 * - Tile da 512 px (`scaleFactor2x`), stile monocromatico, sessione salvata nel file `jarvis_nav`
 *   (escluso da backup e trasferimento) con chiavi `tiles_*`.
 * - Cache SOLO in memoria e su due livelli: i PNG come arrivano ([TileByteCache], 64 tile, al più
 *   6 MB) e le bitmap decodificate dell'ultima vista (24, circa 12 MB in RGB_565). Niente disco,
 *   niente prefetch: si scarica solo ciò che il disegno chiede con [cached], cioè i tile visibili.
 * - Scadenza da `max-age` (oggi 1 giorno) ed ETag: un tile scaduto si usa lo stesso e si rivalida
 *   in background (304 = stessi byte).
 * - Intestazioni [NavKeys.androidHeaders] (pacchetto e SHA-1 del certificato che ha firmato
 *   l'APK, letto a runtime): senza, la chiave ristretta ad Android dà 403.
 * - Contatori in [TileStats] per M4. Nei log solo stato e contatori.
 */
class HttpMapTileSource(private val app: Application) : MapTileSource {

    override val tileSizePx: Int = MapTilesClient.TILE_SIZE

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val client = MapTilesClient(
        http = http,
        apiKey = { NavKeys.mapsApiKey(app) },
        headers = { NavKeys.androidHeaders(app) },
        store = PrefsSessionStore(app),
    )

    private val bytes = TileByteCache(MAX_ENTRIES, MAX_BYTES)
    private val decoded = LruCache<TileKey, Bitmap>(MAX_DECODED)

    /** Tile in coda o in download, per non chiederli due volte. */
    private val inFlight: MutableSet<TileKey> = ConcurrentHashMap.newKeySet()
    /** Tile falliti (404, errori): non si richiedono fino alla scadenza. */
    private val failedUntil = ConcurrentHashMap<TileKey, Long>()
    /** Cresce a ogni [clear]: i download partiti prima non riempiono la cache nuova. */
    private val generation = AtomicInteger()

    private val executor = ThreadPoolExecutor(
        WORKERS, WORKERS, 30, TimeUnit.SECONDS, LinkedBlockingQueue(),
    ) { r -> Thread(r, "JarvisNavTiles").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

    private val requests = AtomicLong()
    private val hits = AtomicLong()
    private val downloaded = AtomicLong()
    private val failed = AtomicLong()
    private val byteCount = AtomicLong()

    @Volatile private var attributionText = ""
    private val attributionBusy = AtomicBoolean(false)
    @Volatile private var lastStatus = TileSourceStatus.IDLE

    override fun status(): TileSourceStatus =
        if (!NavKeys.hasMapsApiKey(app)) TileSourceStatus.MISSING_KEY else client.status

    override fun cached(key: TileKey): Bitmap? {
        requests.incrementAndGet()
        val now = SystemClock.elapsedRealtime()
        decoded.get(key)?.let { bmp ->
            hits.incrementAndGet()
            if (bytes.get(key)?.expired(now) == true) enqueue(key)
            return bmp
        }
        bytes.get(key)?.let { entry ->
            val bmp = decode(entry.bytes) ?: return null
            decoded.put(key, bmp)
            hits.incrementAndGet()
            if (entry.expired(now)) enqueue(key)
            return bmp
        }
        enqueue(key)
        return null
    }

    override fun peek(key: TileKey): Bitmap? = cachedQuiet(key)

    override suspend fun fetch(key: TileKey): Bitmap? = withContext(Dispatchers.IO) {
        cachedQuiet(key) ?: run {
            download(key, generation.get())
            cachedQuiet(key)
        }
    }

    override fun attribution(): String = attributionText

    override fun requestAttribution(zoom: Int, north: Double, south: Double, east: Double, west: Double) {
        if (!attributionBusy.compareAndSet(false, true)) return
        val gen = generation.get()
        try {
            executor.execute {
                try {
                    val s = client.session() ?: return@execute
                    client.viewport(s.token, zoom, north, south, east, west)?.let { if (gen == generation.get()) attributionText = it }
                } finally {
                    if (gen == generation.get()) attributionBusy.set(false)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            attributionBusy.set(false)
        }
    }

    override fun stats(): TileStats = TileStats(
        requests = requests.get(),
        cacheHits = hits.get(),
        downloaded = downloaded.get(),
        failed = failed.get(),
        bytes = byteCount.get(),
        sessions = client.sessionsCreated,
    )

    override fun clear() {
        generation.incrementAndGet()
        // La richiesta dell'attribuzione in coda sparisce con la coda senza passare dal suo finally:
        // senza questo restava "occupata" per tutto il processo e il testo della navigazione prima
        // non si aggiornava più (0.7.3)
        executor.queue.clear()
        attributionBusy.set(false)
        attributionText = ""
        inFlight.clear()
        failedUntil.clear()
        decoded.evictAll()
        bytes.clear()
    }

    // --- Interni ----------------------------------------------------------------------------

    private fun cachedQuiet(key: TileKey): Bitmap? =
        decoded.get(key) ?: bytes.get(key)?.let { e -> decode(e.bytes)?.also { decoded.put(key, it) } }

    private fun enqueue(key: TileKey) {
        val now = SystemClock.elapsedRealtime()
        failedUntil[key]?.let { if (now < it) return else failedUntil.remove(key) }
        if (inFlight.size >= MAX_IN_FLIGHT || !inFlight.add(key)) return
        val gen = generation.get()
        try {
            executor.execute {
                try {
                    download(key, gen)
                } finally {
                    inFlight.remove(key)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            inFlight.remove(key)
        }
    }

    /** Scarica (o rivalida) [key]; al più un rinnovo della sessione su un 4xx. */
    private fun download(key: TileKey, gen: Int) {
        val stale = bytes.get(key)
        for (attempt in 0..1) {
            val session = client.session()
            if (session == null) {
                noteStatus()
                return
            }
            val res = client.tile(key, session.token, stale?.etag)
            if (gen != generation.get()) return
            val now = SystemClock.elapsedRealtime()
            when (res) {
                is TileFetch.Ok -> {
                    downloaded.incrementAndGet()
                    byteCount.addAndGet(res.bytes.size.toLong())
                    bytes.put(key, TileByteCache.Entry(res.bytes, res.etag, now + ttlMs(res.maxAgeS)))
                    decoded.remove(key)
                    noteStatus()
                    return
                }
                is TileFetch.NotModified -> {
                    bytes.refresh(key, now + ttlMs(res.maxAgeS))
                    return
                }
                is TileFetch.Failed -> {
                    // 400/401/403 sul tile: token scaduto o revocato, se ne chiede uno nuovo una volta
                    if (attempt == 0 && res.code in 400..403) {
                        client.invalidate(session.token)
                        continue
                    }
                    failed.incrementAndGet()
                    // Rete (code -1): pausa breve, il buco nero non resta un minuto; 4xx/5xx: lunga
                    failedUntil[key] = now + failurePauseMs(res.code)
                    noteStatus()
                    return
                }
            }
        }
    }

    private fun decode(data: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(data, 0, data.size, DECODE_OPTIONS)
    } catch (e: OutOfMemoryError) {
        decoded.evictAll()
        null
    }

    /** Log solo ai cambi di stato: niente URL, niente chiave, niente coordinate. */
    private fun noteStatus() {
        val s = status()
        if (s == lastStatus) return
        lastStatus = s
        NavLog.i(TAG, "Map Tiles: stato $s, ${stats()}")
    }

    private fun failurePauseMs(code: Int): Long = if (code < 0) NETWORK_FAILED_PAUSE_MS else FAILED_PAUSE_MS

    private fun ttlMs(maxAgeS: Long?): Long = (maxAgeS ?: DEFAULT_TTL_S).coerceIn(60L, 7 * 86_400L) * 1000L

    /** Sessione nel file delle preferenze della navigazione (escluso dal backup). */
    private class PrefsSessionStore(context: Context) : TileSessionStore {
        private val prefs = context.getSharedPreferences(NavPrefs.FILE, Context.MODE_PRIVATE)

        override fun load(): StoredTileSession? {
            val token = prefs.getString(K_TOKEN, null) ?: return null
            return StoredTileSession(
                token = token,
                expiryEpochMs = prefs.getLong(K_EXPIRY, 0L),
                requestHash = prefs.getString(K_HASH, "").orEmpty(),
                tileSize = prefs.getInt(K_SIZE, MapTilesClient.TILE_SIZE),
            )
        }

        override fun save(session: StoredTileSession?) {
            val e = prefs.edit()
            if (session == null) {
                e.remove(K_TOKEN).remove(K_EXPIRY).remove(K_HASH).remove(K_SIZE)
            } else {
                e.putString(K_TOKEN, session.token)
                    .putLong(K_EXPIRY, session.expiryEpochMs)
                    .putString(K_HASH, session.requestHash)
                    .putInt(K_SIZE, session.tileSize)
            }
            e.apply()
        }

        private companion object {
            const val K_TOKEN = "tiles_session_token"
            const val K_EXPIRY = "tiles_session_expiry_ms"
            const val K_HASH = "tiles_session_request"
            const val K_SIZE = "tiles_session_tile_size"
        }
    }

    private companion object {
        const val TAG = "JarvisNavTiles"
        const val WORKERS = 3
        const val MAX_ENTRIES = 64
        const val MAX_BYTES = 6L * 1024 * 1024
        /** Bitmap decodificate: una vista ne usa al più una dozzina. */
        const val MAX_DECODED = 24
        const val MAX_IN_FLIGHT = 32
        const val FAILED_PAUSE_MS = 60_000L
        /** Tile fallito per rete (timeout, nessuna connessione): si riprova presto. */
        const val NETWORK_FAILED_PAUSE_MS = 8_000L
        const val DEFAULT_TTL_S = 86_400L

        val DECODE_OPTIONS = BitmapFactory.Options().apply {
            // Tile opachi in grigi: 565 dimezza la memoria, sul Canvas ARGB non si vede
            inPreferredConfig = Bitmap.Config.RGB_565
        }
    }
}
