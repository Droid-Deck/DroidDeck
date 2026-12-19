package com.droiddeck.launcher.core

import android.app.ActivityManager
import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AppTasksTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Suppress("DEPRECATION")
    private fun task(persistentId: Int, taskId: Int? = null): ActivityManager.AppTask = ShadowAppTask.newInstance().also {
        shadowOf(it).setTaskInfo(ActivityManager.RecentTaskInfo().apply {
            this.persistentId = persistentId
            if (taskId != null) this.taskId = taskId
        })
    }

    private fun install(vararg tasks: ActivityManager.AppTask) =
        shadowOf(context.getSystemService(ActivityManager::class.java)).setAppTasks(tasks.toList())

    @Test
    @Config(sdk = [33])
    fun matchesTaskIdFromAndroid10() {
        val first = task(persistentId = 90, taskId = 5)
        val second = task(persistentId = 91, taskId = 7)
        install(first, second)
        assertSame(second, AppTasks.find(context, 7))
        assertSame(first, AppTasks.find(listOf(first, second), 5))
        assertNull(AppTasks.find(context, 90))
    }

    @Test
    @Config(sdk = [28])
    fun matchesPersistentIdBeforeAndroid10() {
        val first = task(persistentId = 5)
        val second = task(persistentId = 7)
        install(first, second)
        assertSame(second, AppTasks.find(context, 7))
        assertNull(AppTasks.find(context, 6))
    }

    @Test
    @Config(sdk = [33])
    fun noTasksFindsNothing() {
        install()
        assertNull(AppTasks.find(context, 5))
    }

    @Test
    @Config(sdk = [33])
    fun staleTaskIsSkipped() {
        val stale = ShadowAppTask.newInstance()
        val live = task(persistentId = 90, taskId = 7)
        install(stale, live)
        assertSame(live, AppTasks.find(context, 7))
        assertEquals(setOf(7), AppTasks.ids(listOf(stale, live)))
    }

    @Test
    @Config(sdk = [28])
    fun idsUsePersistentIdBeforeAndroid10() {
        assertEquals(setOf(5, 7), AppTasks.ids(listOf(task(persistentId = 5), task(persistentId = 7))))
    }
}
