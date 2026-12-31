package com.jarvis.voice.mobile.glasses.nav

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Apertura della lente fuori dal pilota (0.7.3): un'apertura lunga non ferma il "pilota" (che
 * continua a disegnare e pubblicare), una sola alla volta, un'eccezione o una scadenza diventano un
 * esito, e dopo cinque navigazioni non resta nessun lavoro vivo.
 */
class NavLensOpenerTest {

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test fun longOpen_doesNotBlockThePilot_andOnlyOneAtATime() = runBlocking {
        val scope = scope()
        val opener = NavLensOpener(scope, System::currentTimeMillis)
        val release = CompletableDeferred<Unit>()
        val done = CompletableDeferred<NavLensOpener.Result>()
        assertTrue(opener.launch("apertura", block = { release.await(); true }) { done.complete(it) })
        // Il pilota intanto gira: 20 giri da 10 ms mentre l'apertura aspetta
        var laps = 0
        repeat(20) {
            delay(10)
            laps++
            assertTrue(opener.busy)
            // Una seconda apertura non parte
            assertFalse(opener.launch("apertura", block = { true }) {})
        }
        assertEquals(20, laps)
        release.complete(Unit)
        val r = withTimeout(2_000) { done.await() }
        assertTrue(r.ok)
        waitIdle(opener)
        assertEquals(1, opener.launched)
        assertEquals(1, opener.done)
        scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun exceptionAndTimeout_becomeResults_andTheOpenerKeepsWorking() = runBlocking {
        val scope = scope()
        val opener = NavLensOpener(scope, System::currentTimeMillis, timeoutMs = 100)
        val failed = CompletableDeferred<NavLensOpener.Result>()
        opener.launch("apertura", block = { throw IllegalStateException("DAT") }) { failed.complete(it) }
        val r1 = withTimeout(2_000) { failed.await() }
        assertFalse(r1.ok)
        assertEquals("IllegalStateException", r1.error)
        waitIdle(opener)
        val late = CompletableDeferred<NavLensOpener.Result>()
        opener.launch("apertura", block = { delay(5_000); true }) { late.complete(it) }
        val r2 = withTimeout(2_000) { late.await() }
        assertFalse(r2.ok)
        assertTrue(r2.error!!.startsWith("scadenza"))
        waitIdle(opener)
        val ok = CompletableDeferred<NavLensOpener.Result>()
        opener.launch("apertura", block = { true }) { ok.complete(it) }
        assertTrue(withTimeout(2_000) { ok.await() }.ok)
        scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun fiveNavigations_noJobLeft() = runBlocking {
        val scope = scope()
        val root = scope.coroutineContext[Job]!!
        val opener = NavLensOpener(scope, System::currentTimeMillis, timeoutMs = 200)
        val results = AtomicInteger()
        for (nav in 1..5) {
            // Ogni navigazione: un'apertura (la seconda lunga e interrotta dalla scadenza, la quarta
            // con un'eccezione) e una ricreazione
            val d1 = CompletableDeferred<Unit>()
            opener.launch("apertura", block = {
                when (nav) {
                    2 -> { delay(10_000); true }
                    4 -> error("occhiali")
                    else -> { delay(5); true }
                }
            }) { results.incrementAndGet(); d1.complete(Unit) }
            withTimeout(2_000) { d1.await() }
            waitIdle(opener)
            val d2 = CompletableDeferred<Unit>()
            opener.launch("ricreazione", block = { delay(5); true }) { results.incrementAndGet(); d2.complete(Unit) }
            withTimeout(2_000) { d2.await() }
            waitIdle(opener)
            assertEquals("lavori vivi dopo la navigazione $nav", 0, root.children.count { it.isActive })
        }
        assertEquals(10, results.get())
        assertEquals(opener.launched, opener.done)
        root.cancel()
    }

    @Test fun cancel_stopsTheOpen() = runBlocking {
        val scope = scope()
        val opener = NavLensOpener(scope, System::currentTimeMillis)
        val started = CompletableDeferred<Unit>()
        val called = AtomicInteger()
        opener.launch("apertura", block = { started.complete(Unit); delay(10_000); true }) { called.incrementAndGet() }
        withTimeout(2_000) { started.await() }
        opener.cancel()
        waitIdle(opener)
        assertFalse(opener.busy)
        assertEquals(0, called.get())
        scope.coroutineContext[Job]!!.cancel()
    }

    private suspend fun waitIdle(opener: NavLensOpener) {
        withTimeout(2_000) { while (opener.busy) delay(5) }
    }
}
