package com.droiddeck.launcher.xr

import android.content.Intent
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.compose.ui.platform.ComposeView
import com.droiddeck.launcher.AndroidXrActivity
import com.droiddeck.launcher.AuraXrActivity
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.input.XrGamepadInput
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowLog
import java.lang.ref.WeakReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AuraXrMenuTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val originalSession = SessionState.sessionId
    private val originalRunning = SessionState.running
    private val originalStopRequested = SessionState.stopRequested
    private val originalMode = SessionState.mode

    @Before fun setup() {
        ShadowBuild.setManufacturer("XREAL")
        ShadowBuild.setModel("Android XR Puck")
        ShadowBuild.setDevice("axrpuck")
        SessionState.sessionId = "current-steam-session"
        SessionState.running = true
        SessionState.stopRequested = false
        SessionState.mode = SessionService.MODE_STEAM
    }

    @After fun tearDown() {
        SessionState.sessionId = originalSession
        SessionState.running = originalRunning
        SessionState.stopRequested = originalStopRequested
        SessionState.mode = originalMode
    }

    @Test fun unavailableMenuFallsBackToExitOnlyForUncancelledBack() {
        val activity = Robolectric.buildActivity(AuraXrActivity::class.java).get()
        val pad = XrGamepadInput(context) { null }
        ReflectionHelpers.setField(activity, "sessionId", SessionState.sessionId)
        ReflectionHelpers.setField(activity, "gamepad", pad)
        assertTrue(activity.onXrMenuSupported())
        assertFalse(activity.onXrBack())
        assertTrue(activity.onXrBack(canceled = true))
        activity.onXrMenuAvailable(true)
        assertTrue(activity.onXrBack())
        assertTrue(activity.onXrMenuRequested())
        assertTrue(ReflectionHelpers.getField<Boolean>(pad, "menuOpen"))
        activity.onXrMenuClosed()
        assertFalse(ReflectionHelpers.getField<Boolean>(pad, "menuOpen"))
        activity.onXrMenuAvailable(false)
        pad.close()
        assertFalse(activity.onXrBack())
        assertFalse(activity.onXrMenuRequested())
    }

    @Test fun missingHostAllowsRetryAndOnlyARealCreationFailureDisablesTheMenu() {
        val activity = Robolectric.buildActivity(AuraXrActivity::class.java).get()
        val pad = XrGamepadInput(context) { null }
        ReflectionHelpers.setField(activity, "sessionId", SessionState.sessionId)
        ReflectionHelpers.setField(activity, "gamepad", pad)
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        val originalHost = ReflectionHelpers.getStaticField<WeakReference<SessionActivity>?>(
            SessionActivity::class.java, "auraMenuHost",
        )
        try {
            ReflectionHelpers.setStaticField(SessionActivity::class.java, "auraMenuHost", null)
            activity.onXrMenuAvailable(true)
            assertTrue(activity.onXrBack())
            assertFalse(activity.onXrMenuSurface(surface, 1280, 960))
            assertTrue(activity.onXrMenuRequested())
            assertTrue(activity.onXrBack())
            assertFalse(activity.onXrMenuRequested())
            assertFalse(ReflectionHelpers.getField<Boolean>(pad, "menuOpen"))

            assertTrue(activity.onXrBack())
            assertFalse(activity.onXrMenuSurface(surface, 1280, 960))
            val host = Robolectric.buildActivity(SessionActivity::class.java).get()
            ReflectionHelpers.setField(host, "auraMenuSessionId", SessionState.sessionId)
            ReflectionHelpers.setField(host, "sessionOverlay", ComposeView(host))
            ReflectionHelpers.setStaticField(SessionActivity::class.java, "auraMenuHost", WeakReference(host))
            assertFalse(activity.onXrMenuSurface(surface, 0, 960))
            assertTrue(ShadowLog.getLogsForTag("DroidDeckXR").any { it.throwable is IllegalArgumentException })
            assertFalse(activity.onXrMenuRequested())
            assertFalse(ReflectionHelpers.getField<Boolean>(pad, "menuOpen"))
            assertFalse(activity.onXrBack())
        } finally {
            ReflectionHelpers.setStaticField(SessionActivity::class.java, "auraMenuHost", originalHost)
            activity.onXrMenuClosed()
            surface.release()
            texture.release()
            pad.close()
        }
    }

    @Test fun menuRequiresItsCurrentNonemptySession() {
        assertTrue(AuraXrMenu.matchesSession(SessionState.sessionId))
        assertFalse(AuraXrMenu.matchesSession(null))
        assertFalse(AuraXrMenu.matchesSession(""))
        assertFalse(AuraXrMenu.matchesSession("old-session"))
    }

    @Test fun menuRequiresRunningNonstoppingSteamSession() {
        val session = SessionState.sessionId
        SessionState.running = false
        assertFalse(AuraXrMenu.matchesSession(session))
        SessionState.running = true
        SessionState.stopRequested = true
        assertFalse(AuraXrMenu.matchesSession(session))
        SessionState.stopRequested = false
        SessionState.mode = SessionService.MODE_DESKTOP
        assertFalse(AuraXrMenu.matchesSession(session))
        SessionState.mode = SessionService.MODE_STEAM
        assertTrue(AuraXrMenu.matchesSession(session))
    }

    @Test fun aNewSessionInvalidatesTheStoppedMenuHost() {
        val original = SessionState.sessionId
        SessionState.sessionId = "replacement-session"
        assertFalse(AuraXrMenu.matchesSession(original))
        assertTrue(AuraXrMenu.matchesSession(SessionState.sessionId))
    }

    @Test fun genericHeadsetsKeepTheirOriginalLaunchAndCannotOpenAuraMenu() {
        for ((manufacturer, model, device) in listOf(
            Triple("Samsung", "Galaxy XR", "other-headset"),
            Triple("XREAL", "Other headset", "axrpuck"),
            Triple("Other", "Android XR Puck", "axrpuck"),
            Triple("XREAL", "Android XR Puck", "other-device"),
        )) {
            ShadowBuild.setManufacturer(manufacturer)
            ShadowBuild.setModel(model)
            ShadowBuild.setDevice(device)
            val intent = AndroidXrActivity.launchIntent(context)
            assertEquals(AndroidXrActivity::class.java.name, intent.component?.className)
            assertEquals(0, intent.flags)
            assertFalse(AuraXrMenu.matchesSession(SessionState.sessionId))
        }
    }

    @Test fun caseInsensitiveAuraIdentityUsesItsDedicatedXrTask() {
        ShadowBuild.setManufacturer("xreal")
        ShadowBuild.setModel("ANDROID XR PUCK")
        ShadowBuild.setDevice("AXRPUCK")
        val intent = AndroidXrActivity.launchIntent(context)
        assertEquals(AuraXrActivity::class.java.name, intent.component?.className)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
        assertTrue(AuraXrMenu.matchesSession(SessionState.sessionId))
    }
}
