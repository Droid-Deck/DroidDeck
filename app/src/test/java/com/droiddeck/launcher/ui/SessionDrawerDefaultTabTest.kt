package com.droiddeck.launcher.ui

import android.app.Application
import androidx.compose.runtime.MutableState
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.agent.AgentDrawer
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SessionDrawerDefaultTabTest {
    private val context = RuntimeEnvironment.getApplication()
    private val previousMode = SessionState.mode

    @Before
    fun setUp() {
        DrawerPages.reset(context)
        SessionState.mode = SessionService.MODE_STEAM
    }

    @After
    fun tearDown() {
        DrawerPages.reset(context)
        SessionState.mode = previousMode
    }

    @Test
    fun defaultDrawerPageFollowsRearrangedAndHiddenOrder() {
        assertEquals(SessionDrawerPage.CONTROLLER, defaultDrawerPage(hasAgent = false))

        val reordered = offeredDrawerPages(hasAgent = false).toMutableList().apply {
            remove(SessionDrawerPage.SESSION)
            add(0, SessionDrawerPage.SESSION)
        }
        DrawerPages.rearrange(context, reordered)
        assertEquals(SessionDrawerPage.SESSION, defaultDrawerPage(hasAgent = false))

        DrawerPages.reset(context)
        DrawerPages.setHidden(context, SessionDrawerPage.CONTROLLER, true)
        assertEquals(SessionDrawerPage.HUD, defaultDrawerPage(hasAgent = false))
    }

    @Test
    fun defaultDrawerPageUsesAchievementsWhenFirstAndAvailable() {
        val reordered = offeredDrawerPages(hasAchievements = true, hasAgent = false).toMutableList().apply {
            remove(SessionDrawerPage.ACHIEVEMENTS)
            add(0, SessionDrawerPage.ACHIEVEMENTS)
        }
        DrawerPages.rearrange(context, reordered)

        assertEquals(SessionDrawerPage.ACHIEVEMENTS, defaultDrawerPage(hasAchievements = true, hasAgent = false))
        assertEquals(SessionDrawerPage.CONTROLLER, defaultDrawerPage(hasAchievements = false, hasAgent = false))
    }

    @Test
    fun openingDrawerDefaultsToFirstConfiguredTabOnInitialAndRepeatOpens() {
        val reordered = offeredDrawerPages(hasAgent = false).toMutableList().apply {
            remove(SessionDrawerPage.SESSION)
            add(0, SessionDrawerPage.SESSION)
        }
        DrawerPages.rearrange(context, reordered)

        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        assertEquals(SessionDrawerPage.SESSION, drawerPage(activity))

        // Open via back action -> lands on SESSION.
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "performBackAction",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
        assertTrue(drawerOpen(activity))
        assertEquals(SessionDrawerPage.SESSION, drawerPage(activity))

        // Switch to another tab, close, and reopen -> returns to first tab (SESSION).
        setDrawerPage(activity, SessionDrawerPage.DISPLAY)
        setDrawerOpen(activity, false)
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "performBackAction",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
        assertEquals(SessionDrawerPage.SESSION, drawerPage(activity))

        // Rearranging tabs mid-session takes effect on the next open.
        val hudFirst = offeredDrawerPages(hasAgent = false).toMutableList().apply {
            remove(SessionDrawerPage.HUD)
            add(0, SessionDrawerPage.HUD)
        }
        DrawerPages.rearrange(context, hudFirst)
        setDrawerOpen(activity, false)
        setDrawerOpen(activity, true)
        assertEquals(SessionDrawerPage.HUD, drawerPage(activity))
    }

    @Test
    fun explicitPageOpenAndAgentDrawerPreserveRequestedPage() {
        val reordered = offeredDrawerPages(hasAgent = false).toMutableList().apply {
            remove(SessionDrawerPage.SESSION)
            add(0, SessionDrawerPage.SESSION)
        }
        DrawerPages.rearrange(context, reordered)

        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "openDrawer",
            ReflectionHelpers.ClassParameter.from(SessionDrawerPage::class.java, SessionDrawerPage.VR),
        )
        assertTrue(drawerOpen(activity))
        assertEquals(SessionDrawerPage.VR, drawerPage(activity))

        setDrawerOpen(activity, false)
        setDrawerPage(activity, SessionDrawerPage.SESSION)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "openGlassesSettings")
        assertTrue(drawerOpen(activity))
        assertEquals(SessionDrawerPage.VR, drawerPage(activity))

        setDrawerOpen(activity, false)
        val agentHost = ReflectionHelpers.getField<AgentDrawer.Host>(activity, "agentDrawerHost")
        agentHost.drawer(open = true, page = "display")
        assertTrue(drawerOpen(activity))
        assertEquals(SessionDrawerPage.DISPLAY, drawerPage(activity))

        setDrawerOpen(activity, false)
        agentHost.drawer(open = true, page = null)
        assertTrue(drawerOpen(activity))
        assertEquals(SessionDrawerPage.SESSION, drawerPage(activity))
    }

    @Test
    fun focusingPinnedBottomMenuKeepsVisiblePage() {
        val reordered = offeredDrawerPages(hasAgent = false).toMutableList().apply {
            remove(SessionDrawerPage.SESSION)
            add(0, SessionDrawerPage.SESSION)
        }
        DrawerPages.rearrange(context, reordered)

        val activity = Robolectric.buildActivity(SessionActivity::class.java).get()
        setDrawerPage(activity, SessionDrawerPage.DISPLAY)
        state<Boolean>(activity, "drawerPinned").value = true
        setDrawerOpen(activity, true)

        assertTrue(drawerOpen(activity))
        assertEquals(SessionDrawerPage.DISPLAY, drawerPage(activity))
    }

    private fun <T> state(activity: SessionActivity, name: String): MutableState<T> =
        ReflectionHelpers.getField(activity, "$name\$delegate")

    private fun drawerOpen(activity: SessionActivity): Boolean = state<Boolean>(activity, "drawerOpenState").value

    private fun drawerPage(activity: SessionActivity): SessionDrawerPage = state<SessionDrawerPage>(activity, "drawerPage").value

    private fun setDrawerPage(activity: SessionActivity, page: SessionDrawerPage) {
        state<SessionDrawerPage>(activity, "drawerPage").value = page
    }

    private fun setDrawerOpen(activity: SessionActivity, open: Boolean) {
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity,
            "setDrawerOpen",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, open),
        )
    }
}
