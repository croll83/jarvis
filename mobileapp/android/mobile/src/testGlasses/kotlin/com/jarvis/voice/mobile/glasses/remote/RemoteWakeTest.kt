package com.jarvis.voice.mobile.glasses.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class RemoteWakeTest {

    private class FakeEnv : RemoteWake.Env {
        var ready = false
        var overlay = true
        var activityOk = true
        /** Chiamato all'avvio dell'activity: in produzione il service arriva su un altro thread. */
        var onActivity: (RemotePush.Cmd) -> Unit = {}
        val calls = mutableListOf<String>()
        override fun serviceReady() = ready
        override fun canDrawOverlays() = overlay
        override fun dispatchWarm(cmd: RemotePush.Cmd) { calls += "warm:${cmd.id}" }
        override fun startWakeActivity(cmd: RemotePush.Cmd): Boolean {
            calls += "activity:${cmd.id}"
            if (activityOk) onActivity(cmd)
            return activityOk
        }
        override fun fallback(cmd: RemotePush.Cmd) { calls += "fallback:${cmd.id}" }
    }

    private val env = FakeEnv()
    private val wake = RemoteWake(env)
    private fun cmd(id: String) = RemotePush.Cmd(id, RemoteCmd.ASK, Long.MAX_VALUE)

    @Test fun `percorso scelto`() {
        env.ready = true
        assertEquals(RemoteWake.Path.WARM, wake.choose())
        env.ready = false
        assertEquals(RemoteWake.Path.WAKE, wake.choose())
        env.overlay = false
        assertEquals(RemoteWake.Path.TAP, wake.choose())
    }

    @Test fun `service gia acceso`() {
        env.ready = true
        assertEquals(RemoteWake.Outcome.WARM, wake.handle(cmd("w1")))
        assertEquals(listOf("warm:w1"), env.calls)
    }

    @Test fun `activity e service in tempo`() {
        env.onActivity = { c -> thread { Thread.sleep(50); assertEquals(RemoteWake.Claims.Claim.EXPECTED, wake.claim(c.id)) } }
        assertEquals(RemoteWake.Outcome.WOKEN, wake.handle(cmd("a1"), timeoutMs = 2_000))
        assertEquals(listOf("activity:a1"), env.calls)
    }

    @Test fun `service piu veloce dell'attesa`() {
        env.onActivity = { c -> wake.claim(c.id) }
        assertEquals(RemoteWake.Outcome.WOKEN, wake.handle(cmd("a2"), timeoutMs = 1))
    }

    @Test fun `activity bloccata, notifica`() {
        env.activityOk = false
        assertEquals(RemoteWake.Outcome.FELL_BACK, wake.handle(cmd("b1"), timeoutMs = 50))
        assertEquals(listOf("activity:b1", "fallback:b1"), env.calls)
        assertEquals(RemoteWake.Claims.Claim.ABANDONED, wake.claim("b1"))
    }

    @Test fun `service in ritardo dopo il ripiego non esegue`() {
        assertEquals(RemoteWake.Outcome.FELL_BACK, wake.handle(cmd("s1"), timeoutMs = 50))
        assertEquals(listOf("activity:s1", "fallback:s1"), env.calls)
        assertEquals(RemoteWake.Claims.Claim.ABANDONED, wake.claim("s1"))
    }

    @Test fun `senza Mostra sopra altre app, notifica`() {
        env.overlay = false
        assertEquals(RemoteWake.Outcome.TAP, wake.handle(cmd("t1")))
        assertEquals(listOf("fallback:t1"), env.calls)
    }

    @Test fun `comando mai visto dal processo`() {
        assertEquals(RemoteWake.Claims.Claim.UNKNOWN, wake.claim("x1"))
    }

    @Test fun `ricorda solo gli ultimi abbandonati`() {
        val claims = RemoteWake.Claims(capacity = 2)
        for (id in listOf("a", "b", "c")) {
            claims.expect(id)
            claims.abandon(id)
        }
        assertEquals(RemoteWake.Claims.Claim.UNKNOWN, claims.claim("a"))
        assertTrue(claims.claim("c") == RemoteWake.Claims.Claim.ABANDONED)
    }
}
