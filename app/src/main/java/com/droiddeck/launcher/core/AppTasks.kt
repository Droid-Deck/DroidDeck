package com.droiddeck.launcher.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build

object AppTasks {
    @Suppress("DEPRECATION")
    fun id(task: ActivityManager.AppTask): Int =
        task.taskInfo.let { if (Build.VERSION.SDK_INT >= 29) it.taskId else it.persistentId }

    fun all(context: Context): List<ActivityManager.AppTask> =
        runCatching { context.getSystemService(ActivityManager::class.java)?.appTasks }.getOrNull().orEmpty()

    private fun readableId(task: ActivityManager.AppTask): Int? = runCatching { id(task) }.getOrNull()

    fun ids(tasks: List<ActivityManager.AppTask>): Set<Int> = tasks.mapNotNullTo(mutableSetOf(), ::readableId)

    fun find(tasks: List<ActivityManager.AppTask>, taskId: Int): ActivityManager.AppTask? =
        tasks.firstOrNull { readableId(it) == taskId }

    fun find(context: Context, taskId: Int): ActivityManager.AppTask? = find(all(context), taskId)
}
