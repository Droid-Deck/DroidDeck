package com.droiddeck.launcher.session

import android.app.Application
import android.content.Intent
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.input.FakeInputWriter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowProcess
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.function.Consumer

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33], application = Application::class,
    instrumentedPackages = [
        "com.droiddeck.launcher.core.DeviceSupport",
        "com.droiddeck.launcher.core.HostProcess",
        "com.droiddeck.launcher.input.FakeInputWriter",
    ],
    shadows = [
        SessionStartCleanupTest.StartupDeviceShadow::class,
        SessionStartCleanupTest.HostLaunchShadow::class,
        SessionStartCleanupTest.InputReleaseShadow::class,
    ],
)
class SessionStartCleanupTest {
    private lateinit var service: SessionService
    private var wasRunning = false
    private var previousMode = SessionService.MODE_STEAM
    private val components get() = ReflectionHelpers.getField<MutableList<SessionPart>>(service, "components")
    private val sessionDir get() = File(service.cacheDir, "unused-session")
    private val stopped = mutableListOf<String>()

    @Before fun setup() {
        wasRunning = SessionState.running
        previousMode = SessionState.mode
        SessionState.running = false
        SessionState.mode = SessionService.MODE_RUN
        SessionState.failureCode = null
        SessionState.failureMessage = null
        SessionState.failureStatus = null
        service = Robolectric.buildService(SessionService::class.java).get()
        ReflectionHelpers.setField(service, "sessionGen", 3)
    }

    @After fun cleanup() {
        SessionState.running = wasRunning
        SessionState.mode = previousMode
        SessionState.failureCode = null
        SessionState.failureMessage = null
        SessionState.failureStatus = null
        StartupDeviceShadow.isMali = { true }
        HostLaunchShadow.launch = { -1 }
    }

    @Test fun cancelledStartStopsStartedComponentsInReverseOrderDespiteStopFailure() {
        val parts = listOf(part("audio"), part("renderer", fails = true), part("network"))
        components.addAll(parts)
        abandon(3, parts)
        assertEquals(listOf("network", "renderer", "audio"), stopped)
        assertTrue(components.isEmpty())
    }

    @Test fun staleOrStillRunningStartCannotClearCurrentComponents() {
        val parts = listOf(part("current"))
        components.addAll(parts)
        abandon(2, parts)
        assertEquals(parts, components)
        assertTrue(stopped.isEmpty())
        SessionState.running = true
        abandon(3, parts)
        assertEquals(parts, components)
        assertTrue(stopped.isEmpty())
    }

    @Test fun maliPreflightAfterStopAbandonsStartWithoutRecordingFailure() {
        SessionState.running = true
        stop()
        val lateSessionDir = SessionPaths.beginOrCurrent(service, "late-start")

        try {
            File(lateSessionDir, "wayland.log").writeText("test compositor log\n")
            assertFalse(preflightMaliGraphics(dir = lateSessionDir))

            assertFalse(SessionState.running)
            assertNull(SessionPaths.current())
            assertNull(SessionState.failureCode)
            assertNull(SessionState.failureMessage)
            assertNull(SessionState.failureStatus)
        } finally {
            SessionPaths.take()
            SessionArtifacts.awaitCollections()
        }
    }

    @Test fun activeMaliPreflightFailureStopsWithTheProbeMessage() {
        SessionState.running = true

        assertFalse(preflightMaliGraphics())

        assertFalse(SessionState.running)
        assertEquals("MALI_GRAPHICS_FAILED", SessionState.failureCode)
        assertEquals(service.getString(R.string.mali_bridge_unsupported), SessionState.failureMessage)
        assertEquals(-1, SessionState.failureStatus)
    }

    @Test fun lateMaliPreflightDoesNotReplaceAnEarlierFailure() {
        SessionState.running = true
        SessionEvents.fail("MALI_GRAPHICS_FAILED", "earlier graphics failure", -1)
        stop()

        assertFalse(preflightMaliGraphics())

        assertEquals("MALI_GRAPHICS_FAILED", SessionState.failureCode)
        assertEquals("earlier graphics failure", SessionState.failureMessage)
        assertEquals(-1, SessionState.failureStatus)
    }

    @Test fun staleMaliPreflightCannotChangeTheCurrentSession() {
        SessionState.running = true
        val current = part("current")
        components.add(current)

        assertFalse(preflightMaliGraphics(gen = 2))

        assertTrue(SessionState.running)
        assertNull(SessionState.failureCode)
        assertEquals(listOf(current), components)
        assertTrue(stopped.isEmpty())
    }

    @Test fun stoppingVenusAfterLaunchDoesNotInvalidateTheLaunchResult() {
        val venus = venus()
        val launchPid = 4321
        HostLaunchShadow.launch = { launchPid }
        StartupDeviceShadow.isMali = {
            venus.stop()
            true
        }

        venus.start()

        assertTrue(ShadowProcess.wasKilled(launchPid))
    }

    @Test fun venusFailureAfterStopDoesNotRecordAGraphicsFailure() {
        HostLaunchShadow.launch = {
            stop()
            -1
        }

        assertNull(startComponents(venus(), isMali = true))

        assertFalse(SessionState.running)
        assertNull(SessionState.failureCode)
        assertTrue(components.isEmpty())
    }

    @Test fun venusLaunchedAfterStopIsCleanedUpWithoutStartingMoreComponents() {
        val launchPid = 4321
        HostLaunchShadow.launch = {
            stop()
            launchPid
        }
        val next = part("network", onStart = { throw AssertionError("started after Stop") })

        assertNull(startComponents(venus(), next, isMali = true))

        assertTrue(ShadowProcess.wasKilled(launchPid))
        assertNull(SessionState.failureCode)
    }

    @Test fun componentFailureAfterStopStillCleansUpWithoutRecordingAFailure() {
        val renderer = part("renderer", onStart = {
            stop()
            error("renderer could not start")
        })

        assertNull(startComponents(part("audio"), renderer))

        assertFalse(SessionState.running)
        assertNull(SessionState.failureCode)
        assertEquals(listOf("renderer", "audio", "renderer", "audio"), stopped)
        assertTrue(components.isEmpty())
    }

    @Test fun invalidVenusPidWhileRunningRecordsTheMaliFailure() {
        assertNull(startComponents(venus(), isMali = true))

        assertFalse(SessionState.running)
        assertEquals("MALI_GRAPHICS_FAILED", SessionState.failureCode)
        assertEquals(service.getString(R.string.mali_venus_start_failed), SessionState.failureMessage)
        assertEquals(-1, SessionState.failureStatus)
    }

    @Test fun genericStartupFailureDoesNotReplaceAnEarlierMaliFailure() {
        SessionEvents.fail("MALI_GRAPHICS_FAILED", "earlier graphics failure", -1)

        assertNull(startComponents(part("audio", onStart = { error("audio could not start") })))

        assertFalse(SessionState.running)
        assertEquals("MALI_GRAPHICS_FAILED", SessionState.failureCode)
        assertEquals("earlier graphics failure", SessionState.failureMessage)
    }

    @Test fun activeGenericFailureRetainsTheFallbackMessage() {
        assertNull(startComponents(part("audio", onStart = { throw IllegalStateException() })))

        assertFalse(SessionState.running)
        assertEquals("COMPONENT_START_FAILED", SessionState.failureCode)
        assertEquals("Session component could not be started", SessionState.failureMessage)
        assertEquals(-1, SessionState.failureStatus)
    }

    @Test fun nonMaliVenusRetainsItsBestEffortStartup() {
        val venus = venus()
        StartupDeviceShadow.isMali = { false }

        assertEquals(listOf(venus), startComponents(venus))

        assertTrue(SessionState.running)
        assertNull(SessionState.failureCode)
    }

    private fun part(name: String, fails: Boolean = false, onStart: () -> Unit = {}) = object : SessionPart() {
        override fun start() = onStart()
        override fun stop() {
            stopped.add(name)
            if (fails) error("stop failed")
        }
    }

    private fun abandon(generation: Int, parts: List<SessionPart>) {
        SessionService::class.java.getDeclaredMethod("abandonStart", Int::class.javaPrimitiveType, File::class.java, List::class.java)
            .apply { isAccessible = true }.invoke(service, generation, sessionDir, parts)
    }

    private fun preflightMaliGraphics(gen: Int = 3, dir: File = sessionDir): Boolean =
        ReflectionHelpers.callInstanceMethod(
            service, "preflightMaliGraphics",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, gen),
            ReflectionHelpers.ClassParameter.from(File::class.java, dir),
            ReflectionHelpers.ClassParameter.from(MaliGraphicsMode::class.java, MaliGraphicsMode.BRIDGE),
        )

    private fun startComponents(vararg parts: SessionPart, isMali: Boolean = false): List<SessionPart>? {
        SessionState.running = true
        components.addAll(parts)
        return ReflectionHelpers.callInstanceMethod(
            service, "startComponents",
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 3),
            ReflectionHelpers.ClassParameter.from(File::class.java, sessionDir),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, isMali),
        )
    }

    private fun stop() {
        service.onStartCommand(Intent(SessionService.ACTION_STOP), 0, 1)
        assertFalse(SessionState.running)
    }

    private fun venus(): VenusComponent {
        File(service.filesDir, "venus/libvulkan_virtio.so").apply {
            parentFile!!.mkdirs()
            writeText("ICD fixture")
        }
        return VenusComponent(null).apply { attach(service) }
    }

    @Implements(value = DeviceSupport::class, isInAndroidSdk = false)
    class StartupDeviceShadow {
        @Implementation fun mali() = isMali()
        @Implementation fun bridgeUsable() = false

        companion object {
            var isMali: () -> Boolean = { true }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    @Implements(value = HostProcess::class, isInAndroidSdk = false)
    class HostLaunchShadow {
        companion object {
            var launch: () -> Int = { -1 }

            @JvmStatic @Implementation
            fun start(command: String, env: Array<String>?, dir: File?, onExit: Consumer<Int>?, onLine: Consumer<String>?): Int = launch()
        }
    }

    @Implements(value = FakeInputWriter::class, isInAndroidSdk = false)
    class InputReleaseShadow {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
            @JvmStatic @Implementation fun releaseAllRingSlots() = Unit
        }
    }
}
