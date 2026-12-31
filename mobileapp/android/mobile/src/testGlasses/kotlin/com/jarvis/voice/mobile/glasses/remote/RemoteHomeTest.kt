package com.jarvis.voice.mobile.glasses.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comando `casa`: apertura del menu e attesa della lente, con un tempo finto. */
class RemoteHomeTest {

    private class FakeEnv : RemoteHome.Env {
        var t = 1_000L
        var on = true
        /** Da quando gli occhiali risultano utilizzabili e il menu è sulla lente (null = mai). */
        var usableAt: Long? = 0L
        var lensAt: Long? = 1_500L
        var link = true
        var openOk = true
        var menu = false
        /** Qualcun altro chiude il menu a quest'ora. */
        var closedAt = Long.MAX_VALUE
        val calls = mutableListOf<String>()
        override fun now() = t
        override fun sleep(ms: Long) { t += ms }
        override fun enabled() = on
        override fun usable() = usableAt?.let { t >= it } ?: false
        override fun connected() = link
        override fun active() = menu && t < closedAt
        override fun onLens() = active() && (lensAt?.let { t >= it } ?: false)
        override fun open(): Boolean { calls += "open@$t"; if (openOk) menu = true; return openOk }
        override fun close(why: String) { calls += "close@$t"; menu = false }
    }

    private val env = FakeEnv()
    private fun open(waitMs: Long = 10_000) = RemoteHome(env).open(waitMs)

    @Test fun `risponde quando il menu e sulla lente`() {
        assertEquals(null, open())
        assertEquals(listOf("open@1000"), env.calls)
        assertEquals(1_500L, env.t)
    }

    @Test fun `casa sugli occhiali spenta`() {
        env.on = false
        assertEquals(RemoteReason.HOME_OFF, open())
        assertTrue(env.calls.isEmpty())
        assertEquals(1_000L, env.t)
    }

    @Test fun `processo appena nato, aspetta che il DAT veda gli occhiali`() {
        env.usableAt = 3_000L
        env.lensAt = 4_000L
        assertEquals(null, open())
        assertEquals(listOf("open@3000"), env.calls)
    }

    @Test fun `occhiali mai visti, il menu non si apre`() {
        env.usableAt = null
        assertEquals(RemoteReason.GLASSES_DISCONNECTED, open(2_000))
        assertTrue(env.calls.isEmpty())
        assertEquals(3_000L, env.t)
    }

    @Test fun `lente occupata, il menu non resta in attesa di comparire`() {
        env.lensAt = null
        assertEquals(RemoteReason.LENS_FAILED, open(2_000))
        assertEquals(listOf("open@1000", "close@3000"), env.calls)
    }

    @Test fun `occhiali persi mentre si apriva`() {
        env.lensAt = null
        env.link = false
        assertEquals(RemoteReason.GLASSES_DISCONNECTED, open(2_000))
        assertEquals(false, env.menu)
    }

    @Test fun `menu gia aperto, ok subito`() {
        env.menu = true
        env.lensAt = 0L
        assertEquals(null, open())
        assertEquals(1_000L, env.t)
    }

    @Test fun `menu aperto prima da altri e non visibile, non lo si chiude`() {
        env.menu = true
        env.lensAt = null
        assertEquals(RemoteReason.LENS_FAILED, open(1_000))
        assertEquals(listOf("open@1000"), env.calls)
    }

    @Test fun `chiuso da altri mentre si apriva, non aspetta fino in fondo`() {
        env.lensAt = null
        env.closedAt = 1_200L
        assertEquals(RemoteReason.LENS_FAILED, open())
        assertEquals(1_200L, env.t)
        assertEquals(listOf("open@1000"), env.calls)
    }

    @Test fun `apertura rifiutata`() {
        env.openOk = false
        assertEquals(RemoteReason.LENS_FAILED, open())
        assertEquals(listOf("open@1000"), env.calls)
    }

    @Test fun `apertura rifiutata perche gli occhiali si sono scollegati`() {
        env.openOk = false
        env.link = false
        assertEquals(RemoteReason.GLASSES_DISCONNECTED, open())
    }
}
