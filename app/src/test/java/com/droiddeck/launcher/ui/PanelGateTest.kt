package com.droiddeck.launcher.ui

import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelGateTest {
    private val inner = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val gate = PanelGate(inner)
    private val scope = CoroutineScope(gate)

    @After fun stop() {
        gate.retire()
        scope.cancel()
        inner.close()
    }

    private fun waitFor(what: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!what() && System.nanoTime() < end) Thread.sleep(5)
        assertTrue(what())
    }

    @Test fun aCoveredPanelStopsItsLoopsAndCarriesOnWhereItLeftOffOnceUncovered() {
        val ticks = AtomicInteger()
        scope.launch { while (true) { ticks.incrementAndGet(); delay(5) } }
        waitFor { ticks.get() >= 3 }
        gate.covered = true
        Thread.sleep(60)
        val held = ticks.get()
        Thread.sleep(150)
        assertEquals(held, ticks.get())
        gate.covered = false
        waitFor { ticks.get() >= held + 3 }
    }

    @Test fun workStartedUnderACoverWaitsForTheCoverToLift() {
        val ran = AtomicBoolean()
        gate.covered = true
        scope.launch { ran.set(true) }
        Thread.sleep(100)
        assertFalse(ran.get())
        gate.covered = false
        waitFor { ran.get() }
    }

    @Test fun aRetiredGateLetsCancelledWorkCleanUpAndNeverClosesAgain() {
        val started = AtomicBoolean()
        val cleaned = AtomicBoolean()
        val job = scope.launch {
            try {
                started.set(true)
                awaitCancellation()
            } finally {
                cleaned.set(true)
            }
        }
        waitFor { started.get() }
        Thread.sleep(50)
        gate.covered = true
        job.cancel()
        Thread.sleep(100)
        assertFalse(cleaned.get())
        gate.retire()
        waitFor { cleaned.get() }
        gate.covered = true
        assertFalse(gate.covered)
    }
}
