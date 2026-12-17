package com.droiddeck.launcher.wayland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class XrHandoffTest {
    private val lock = Any()
    private val handoff = XrHandoff(lock)
    private val events = mutableListOf<String>()

    private fun transfer(wait: () -> Boolean) = handoff.transfer(
        suspendScreen = {
            events.add("pause")
            val restore: () -> Unit = { events.add("restore") }
            restore
        },
        awaitRelease = {
            assertFalse(Thread.holdsLock(lock))
            wait()
        },
        activate = { events.add("activate") },
    )

    @Test fun refusalRestoresScreenAndAllowsRetry() {
        assertThrows(IllegalStateException::class.java) { transfer { false } }
        transfer { true }
        assertEquals(listOf("pause", "restore", "pause", "activate"), events)
    }

    @Test fun waitExceptionRestoresScreen() {
        assertThrows(IllegalStateException::class.java) { transfer { error("interrupted") } }
        assertEquals(listOf("pause", "restore"), events)
    }

    @Test fun sessionResetRestoresExactlyOnceBeforeTheWaiterReturns() {
        for (accepted in listOf(false, true)) {
            events.clear()
            assertThrows(IllegalStateException::class.java) {
                transfer {
                    handoff.cancelAndRestore()
                    handoff.cancelAndRestore()
                    assertEquals(listOf("pause", "restore"), events)
                    accepted
                }
            }
            transfer { true }
            assertEquals(listOf("pause", "restore", "pause", "activate"), events)
        }
    }

    @Test fun losingTheOutgoingScreenStillAllowsConfirmedActivation() {
        assertFalse(handoff.releaseOutgoingScreen())
        transfer {
            assertTrue(handoff.releaseOutgoingScreen())
            true
        }
        assertFalse(handoff.releaseOutgoingScreen())
        assertEquals(listOf("pause", "activate"), events)
    }

    @Test fun releaseRefusalCannotRestoreADestroyedScreen() {
        assertThrows(IllegalStateException::class.java) {
            transfer {
                assertTrue(handoff.releaseOutgoingScreen())
                false
            }
        }
        transfer { true }
        assertEquals(listOf("pause", "pause", "activate"), events)
    }

    @Test fun sessionResetOrReplacementStillWinsAfterSurfaceDestruction() {
        for (cancel in listOf(handoff::cancelAndRestore, handoff::supersede)) {
            assertThrows(IllegalStateException::class.java) {
                transfer {
                    assertTrue(handoff.releaseOutgoingScreen())
                    cancel()
                    true
                }
            }
        }
        assertEquals(listOf("pause", "pause"), events)
    }

    @Test fun staleResultNeverOverwritesNewOwner() {
        for (accepted in listOf(false, true)) {
            assertThrows(IllegalStateException::class.java) {
                transfer { handoff.supersede(); accepted }
            }
        }
        assertEquals(listOf("pause", "pause"), events)
    }

    @Test fun concurrentAttemptCannotStealPendingScreen() {
        transfer {
            assertThrows(IllegalStateException::class.java) { transfer { true } }
            true
        }
        assertEquals(listOf("pause", "activate"), events)
    }
}
