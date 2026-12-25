package com.droiddeck.launcher.session

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.HomeApp
import com.droiddeck.launcher.LauncherHandoff
import com.droiddeck.launcher.stores.StoreLoginActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PipGuardTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val link = Intent(Intent.ACTION_VIEW, Uri.parse("https://droid-deck.dev/install/?build=stable"))
        .putExtra("kept", 7).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)

    @Before fun setUp() = HomeApp.trackActivities(app)
    @After fun tearDown() { SessionState.pipActive = false }

    @Test fun theFloatingScreensAreTheOnesTheManifestAllows() {
        val activities = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS).activities!!
        for (info in activities.filter { it.targetActivity == null && it.name.startsWith("com.droiddeck.launcher.") }) {
            assertEquals(info.name, ReflectionHelpers.callInstanceMethod<Boolean>(info, "supportsPictureInPicture"), PipPolicy.mayFloat(info.name))
        }
    }

    @Test fun aFrontEndInTheFloatingTaskReopensOutsideItWithItsIntent() {
        val activity = pinned(FrontEndActivity::class.java, link)

        assertTrue(activity.isFinishing)
        val next = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, next.action)
        assertEquals(link.data, next.data)
        assertEquals(7, next.getIntExtra("kept", 0))
        val outside = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
        assertEquals(outside, next.flags and outside)
        assertEquals(0, next.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun aRestoredFrontEndMovesWithoutRunningItsLinkAgain() {
        for ((intent, saved) in listOf(Intent(link).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) to null, Intent(link) to Bundle())) {
            val activity = pinned(FrontEndActivity::class.java, intent, saved)

            assertTrue(activity.isFinishing)
            val next = shadowOf(activity).nextStartedActivity
            assertNull(next.data)
            assertNull(next.action)
        }
    }

    @Test fun aRestoredFrontEndHandsItsStateToTheOneThatReplacesIt() {
        val activity = pinned(FrontEndActivity::class.java, Intent(link), Bundle().apply { putString("queued", "launch") })
        val claim = shadowOf(activity).nextStartedActivity.getStringExtra(FrontEndActivity.EXTRA_HANDOFF)

        assertNull(LauncherHandoff.take(null))
        assertNull(LauncherHandoff.take("another"))
        assertEquals("launch", LauncherHandoff.take(claim)?.getString("queued"))
        assertNull(LauncherHandoff.take(claim))
    }

    @Test fun aScreenThatStillLandsInTheFloatingTaskIsNotMovedAgain() {
        val moved = Intent(shadowOf(pinned(FrontEndActivity::class.java, link)).nextStartedActivity)

        assertFalse(pinned(Plain::class.java, moved).isFinishing)
        assertTrue("the mark counts once, so nobody else can use it to stay", pinned(Plain::class.java, moved).isFinishing)
    }

    @Test fun anotherScreenInTheFloatingTaskReopensOnceItIsGone() {
        val controller = Robolectric.buildActivity(StoreLoginActivity::class.java, Intent().putExtra(StoreLoginActivity.EXTRA_STORE, "gog"))
        controller.get().enterPictureInPictureMode()
        controller.create()

        assertTrue(controller.get().isFinishing)
        assertNull(shadowOf(app).nextStartedActivity)
        controller.destroy()
        assertEquals("gog", shadowOf(app).nextStartedActivity.getStringExtra(StoreLoginActivity.EXTRA_STORE))
    }

    @Test fun aScreenOutsideTheFloatingTaskStays() {
        val activity = Robolectric.buildActivity(Plain::class.java).create().get()

        assertFalse(activity.isFinishing)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun theFrontEndTaskIsNeverTheCallersOwn() {
        val caller = Robolectric.buildActivity(Plain::class.java).create().get()
        val manager = shadowOf(app.getSystemService(ActivityManager::class.java))

        manager.setAppTasks(listOf(frontEndTask(caller.taskId)))
        assertNull(HomeApp.frontEndTask(caller, onTop = true))

        manager.setAppTasks(listOf(frontEndTask(caller.taskId), frontEndTask(caller.taskId + 1)))
        assertEquals(caller.taskId + 1, HomeApp.frontEndTask(caller, onTop = true)!!.taskInfo.taskId)
    }

    @Test fun theFrontEndOpensItsScreensInItsOwnTaskWhileTheSessionFloats() {
        val activity = Robolectric.buildActivity(Plain::class.java).create().get()
        fun flags(target: String): Int {
            val intent = Intent().setClassName(app, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            PipGuard.stayInTask(activity, intent)
            return intent.flags
        }
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, flags("com.droiddeck.launcher.stores.StoreLoginActivity"))
        SessionState.pipActive = true
        assertEquals(0, flags("com.droiddeck.launcher.stores.StoreLoginActivity"))
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, flags("com.droiddeck.launcher.SessionActivity"))
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, flags("com.droiddeck.launcher.agent.AgentStartActivity"))
    }

    private fun <T : Activity> pinned(type: Class<T>, intent: Intent, saved: Bundle? = null): T {
        val controller = Robolectric.buildActivity(type, intent)
        controller.get().enterPictureInPictureMode()
        SessionState.pipActive = true
        return controller.create(saved).get()
    }

    private fun frontEndTask(id: Int) = ShadowAppTask.newInstance().also { task ->
        shadowOf(task).setTaskInfo(ActivityManager.RecentTaskInfo().apply {
            taskId = id
            baseIntent = Intent().setClassName(app, "com.droiddeck.launcher.MainActivity")
            topActivity = ComponentName(app, FrontEndActivity::class.java)
        })
    }

    class Plain : androidx.activity.ComponentActivity()
}
