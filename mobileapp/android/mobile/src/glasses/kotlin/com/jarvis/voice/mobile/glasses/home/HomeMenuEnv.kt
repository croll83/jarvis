package com.jarvis.voice.mobile.glasses.home

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.jarvis.voice.glasses.LensCard
import com.jarvis.voice.mobile.core.JarvisRuntime
import com.jarvis.voice.mobile.config.httpBaseUrl
import com.jarvis.voice.mobile.glasses.GlassesLink
import com.jarvis.voice.mobile.glasses.GlassesPrefs
import com.jarvis.voice.mobile.glasses.nav.NavLog
import java.util.UUID
import java.util.concurrent.Executors

/** [HomeMenuFlow] sul telefono: server o Casa di prova, lente di [GlassesLink], log esportabile. */
internal class HomeMenuEnv(app: Context) : HomeMenuFlow.Env {
    private val prefs = GlassesPrefs(app)
    private val main = Handler(Looper.getMainLooper())
    private val rete = Executors.newCachedThreadPool { r -> Thread(r, "casa").apply { isDaemon = true } }

    private val api by lazy {
        HomeApi {
            val c = JarvisRuntime.config
            if (c.url.isBlank() || c.token.isBlank()) null
            else HomeApi.Endpoint(httpBaseUrl(c.url), c.token, c.glassesDeviceId)
        }
    }
    private val finta by lazy { HomeProva(::now) { Thread.sleep(it) } }

    override fun now(): Long = SystemClock.elapsedRealtime()
    override fun newId(): String = UUID.randomUUID().toString()
    override fun io(block: () -> Unit) = rete.execute { protetto(block) }
    override fun schedule(delayMs: Long, block: () -> Unit) { main.postDelayed({ protetto(block) }, delayMs) }
    override fun source(): HomeSource = if (prefs.homeProva) finta else api
    override fun prova(): Boolean = prefs.homeProva
    override fun publish(card: LensCard?) = GlassesLink.setHomeCard(card)
    override fun echo() = GlassesLink.homeEcho()
    override fun controls(): Boolean = GlassesLink.navPickControls()
    override fun hint(): Boolean = prefs.homeHints.let { n -> (n > 0).also { if (it) prefs.homeHints = n - 1 } }
    override fun log(line: String) = NavLog.i(HomeMenuFlow.TAG, line)

    private fun protetto(block: () -> Unit) {
        runCatching(block).onFailure { log("lavoro fallito: ${it.javaClass.simpleName}") }
    }
}
