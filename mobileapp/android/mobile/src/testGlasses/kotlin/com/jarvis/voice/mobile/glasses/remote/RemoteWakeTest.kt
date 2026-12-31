package com.jarvis.voice.mobile.glasses.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

class RemoteWakeTest {

    private class FakeEnv : RemoteWake.Env {
        var ready = false
        /** Service acceso ma senza microfono. */
        var attached = false
        /** Android accetta l'avvio del service da FCM. */
        var serviceOk = true
        var onService: (RemotePush.Cmd) -> Unit = {}
        var overlay = true
        var activityOk = true
        /** Chiamato all'avvio dell'activity: in produzione il service arriva su un altro thread. */
        var onActivity: (RemotePush.Cmd) -> Unit = {}
        val calls = mutableListOf<String>()
        override fun serviceReady(cmd: RemoteCmd) = ready || (attached && cmd == RemoteCmd.CASA)
        override fun canDrawOverlays() = overlay
        override fun dispatchWarm(cmd: RemotePush.Cmd) { calls += "warm:${cmd.id}" }
        override fun startService(cmd: RemotePush.Cmd): Boolean {
            calls += "service:${cmd.id}"
            if (serviceOk) onService(cmd)
            return serviceOk
        }
        override fun startWakeActivity(cmd: RemotePush.Cmd): Boolean {
            calls += "activity:${cmd.id}"
            if (activityOk) onActivity(cmd)
            return activityOk
        }
        override fun fallback(cmd: RemotePush.Cmd) { calls += "fallback:${cmd.id}" }
    }

    private val env = FakeEnv()
    private val wake = RemoteWake(env)
    private fun cmd(id: String, c: RemoteCmd = RemoteCmd.ASK) = RemotePush.Cmd(id, c, Long.MAX_VALUE)
    private fun casa(id: String) = cmd(id, RemoteCmd.CASA)

    @Test fun `percorso scelto`() {
        env.ready = true
        for (c in RemoteCmd.values()) assertEquals(RemoteWake.Path.WARM, wake.choose(c))
        env.ready = false
        assertEquals(RemoteWake.Path.WAKE, wake.choose(RemoteCmd.ASK))
        assertEquals(RemoteWake.Path.DIRECT, wake.choose(RemoteCmd.CASA))
        env.overlay = false
        assertEquals(RemoteWake.Path.TAP, wake.choose(RemoteCmd.LIVE))
        assertEquals(RemoteWake.Path.DIRECT, wake.choose(RemoteCmd.CASA))
    }

    @Test fun `service acceso senza microfono, basta per casa e non per chiedi`() {
        env.attached = true
        assertEquals(RemoteWake.Path.WARM, wake.choose(RemoteCmd.CASA))
        assertEquals(RemoteWake.Path.WAKE, wake.choose(RemoteCmd.ASK))
    }

    @Test fun `casa a service spento parte da FCM, senza accendere lo schermo`() {
        env.onService = { c -> thread { Thread.sleep(50); assertEquals(RemoteWake.Claims.Claim.EXPECTED, wake.claim(c.id)) } }
        assertEquals(RemoteWake.Outcome.WOKEN, wake.handle(casa("c1"), timeoutMs = 2_000))
        assertEquals(listOf("service:c1"), env.calls)
    }

    @Test fun `casa, avvio da FCM rifiutato, si passa dall'activity e il comando vale ancora`() {
        env.serviceOk = false
        env.onActivity = { c -> assertEquals(RemoteWake.Claims.Claim.EXPECTED, wake.claim(c.id)) }
        assertEquals(RemoteWake.Outcome.WOKEN, wake.handle(casa("c2"), timeoutMs = 500))
        assertEquals(listOf("service:c2", "activity:c2"), env.calls)
    }

    @Test fun `casa, rifiutato e senza Mostra sopra altre app, notifica`() {
        env.serviceOk = false
        env.overlay = false
        assertEquals(RemoteWake.Outcome.TAP, wake.handle(casa("c3"), timeoutMs = 50))
        assertEquals(listOf("service:c3", "fallback:c3"), env.calls)
        assertEquals(RemoteWake.Claims.Claim.ABANDONED, wake.claim("c3"))
    }

    @Test fun `casa, service in ritardo, notifica e niente doppia apertura`() {
        assertEquals(RemoteWake.Outcome.FELL_BACK, wake.handle(casa("c4"), timeoutMs = 50))
        assertEquals(listOf("service:c4", "fallback:c4"), env.calls)
        assertEquals(RemoteWake.Claims.Claim.ABANDONED, wake.claim("c4"))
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
