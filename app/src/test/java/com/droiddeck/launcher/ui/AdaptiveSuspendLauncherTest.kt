package com.droiddeck.launcher.ui

import androidx.compose.runtime.mutableStateOf
import com.droiddeck.launcher.LauncherAutoThaw
import com.droiddeck.launcher.session.SessionState
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class AdaptiveSuspendLauncherTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @After fun tearDown() {
        SessionState.autoThawSlot = null
        SessionState.endListener = null
        SessionState.running = false
    }

    @Test fun resumedLauncherWaitsForBothShutdownSignalsInEitherOrder() {
        val launches = mutableListOf<String>()
        compose.setContent { LauncherAutoThaw(true) { launches += it } }
        compose.runOnIdle {
            SessionState.running = true
            SessionState.endListener = {}
            SessionState.autoThawSlot = "first"
        }
        compose.runOnIdle {
            assertTrue(launches.isEmpty())
            SessionState.running = false
        }
        compose.runOnIdle {
            assertNull(SessionState.consumeLauncherThawSlot())
            assertEquals("first", SessionState.autoThawSlot)
            SessionState.endListener = null
        }
        compose.runOnIdle {
            assertEquals(listOf("first"), launches)
            assertNull(SessionState.autoThawSlot)
            SessionState.running = true
            SessionState.endListener = {}
            SessionState.autoThawSlot = "second"
        }
        compose.runOnIdle { SessionState.endListener = null }
        compose.runOnIdle {
            assertEquals("second", SessionState.autoThawSlot)
            SessionState.running = false
        }
        compose.runOnIdle {
            assertEquals(listOf("first", "second"), launches)
            assertNull(SessionState.autoThawSlot)
        }
    }

    @Test fun workerShutdownReleasesThePendingSlotToTheResumedLauncherOnce() {
        val launches = mutableListOf<String>()
        SessionState.running = true
        SessionState.autoThawSlot = "saved"
        compose.setContent { LauncherAutoThaw(true) { launches += it } }
        compose.runOnIdle { assertTrue(launches.isEmpty()) }

        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit { SessionState.running = false }.get(5, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
        compose.runOnIdle {
            assertFalse(SessionState.running)
            assertEquals(listOf("saved"), launches)
            assertNull(SessionState.consumeAutoThawSlot())
        }
    }

    @Test fun backgroundLauncherWaitsUntilItResumes() {
        val inFront = mutableStateOf(false)
        val launches = mutableListOf<String>()
        SessionState.autoThawSlot = "saved"
        compose.setContent { LauncherAutoThaw(inFront.value) { launches += it } }
        compose.runOnIdle {
            assertTrue(launches.isEmpty())
            inFront.value = true
        }
        compose.runOnIdle { assertEquals(listOf("saved"), launches) }
    }
}
