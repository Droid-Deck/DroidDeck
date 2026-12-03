package com.droiddeck.launcher

import android.app.Activity
import android.app.Application
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowActivity

@Implements(Activity::class)
class XrShutdownActivityShadow : ShadowActivity() {
    var finishes = 0
    var taskRemovals = 0

    @Implementation
    public override fun finish() {
        finishes++
        super.finish()
    }

    @Implementation
    public override fun finishAndRemoveTask() {
        taskRemovals++
        super.finishAndRemoveTask()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], manifest = Config.NONE, application = Application::class,
    shadows = [XrShutdownActivityShadow::class])
class QuestXrActivityShutdownTest {
    private fun finishShadow(activity: Activity): XrShutdownActivityShadow = Shadow.extract(activity)

    @Test
    fun finishWaitsForNativeCleanup() {
        val activity = Robolectric.buildActivity(QuestXrActivity::class.java).get()
        activity.finish()
        assertTrue(activity.onXrExitRequested())
        assertFalse(activity.isFinishing)
        assertEquals(0, finishShadow(activity).finishes)
        activity.onXrShutdownComplete()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.isFinishing)
        assertEquals(1, finishShadow(activity).finishes)
        assertEquals(0, finishShadow(activity).taskRemovals)
    }

    @Test
    fun openXrOwnerFinishRemovesTaskOnlyAfterCleanup() {
        val activity = Robolectric.buildActivity(OpenXrActivity::class.java).get()
        activity.finish()
        assertTrue(activity.onXrExitRequested())
        assertFalse(activity.isFinishing)
        assertEquals(0, finishShadow(activity).taskRemovals)
        activity.onXrShutdownComplete()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, finishShadow(activity).taskRemovals)
        assertEquals(0, finishShadow(activity).finishes)
    }

    @Test
    fun directTaskRemovalAlsoWaitsForNativeCleanup() {
        val activity = Robolectric.buildActivity(QuestXrActivity::class.java).get()
        activity.finishAndRemoveTask()
        assertTrue(activity.onXrExitRequested())
        assertFalse(activity.isFinishing)
        activity.onXrShutdownComplete()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, finishShadow(activity).taskRemovals)
    }

    @Test
    fun duplicateRequestsAndCallbacksDoNotReenterFinish() {
        val activity = Robolectric.buildActivity(OpenXrActivity::class.java).get()
        activity.finish()
        activity.finishAndRemoveTask()
        activity.finish()
        activity.onXrShutdownComplete()
        activity.onXrShutdownComplete()
        shadowOf(Looper.getMainLooper()).idle()
        activity.finish()
        assertEquals(1, finishShadow(activity).taskRemovals)
        assertEquals(0, finishShadow(activity).finishes)
    }

    @Test
    fun nativeInitializationFailureCanFinishWithoutAnExitRequest() {
        val activity = Robolectric.buildActivity(QuestXrActivity::class.java).get()
        assertFalse(activity.onXrExitRequested())
        activity.onXrShutdownComplete()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.isFinishing)
        assertEquals(1, finishShadow(activity).finishes)
        assertFalse(activity.onXrExitRequested())
    }

    @Test
    fun nativeFinishFallbackDoesNotWaitForAStoppedLoop() {
        val activity = Robolectric.buildActivity(QuestXrActivity::class.java).get()
        QuestXrActivity::class.java.getDeclaredField("xrShutdownComplete").also {
            it.isAccessible = true
            it.setBoolean(activity, true)
        }
        activity.finish()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.isFinishing)
        assertEquals(1, finishShadow(activity).finishes)
    }

    @Test
    fun forcedDestroyDoesNotWaitOrFinishAgain() {
        val controller = Robolectric.buildActivity(QuestXrActivity::class.java)
        val activity = controller.get()
        controller.destroy()
        activity.onXrShutdownComplete()
        activity.finish()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, finishShadow(activity).finishes)
        assertEquals(0, finishShadow(activity).taskRemovals)
    }

    @Test
    fun nativeCompletionFromWorkerPostsActualFinishToMain() {
        val activity = Robolectric.buildActivity(QuestXrActivity::class.java).get()
        activity.finish()
        Thread { activity.onXrShutdownComplete() }.also { it.start(); it.join() }
        assertFalse(activity.isFinishing)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, finishShadow(activity).finishes)
    }
}
