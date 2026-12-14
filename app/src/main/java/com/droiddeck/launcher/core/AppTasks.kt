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

    fun find(tasks: List<ActivityManager.AppTask>, taskId: Int): ActivityManager.AppTask? =
        tasks.firstOrNull { runCatching { id(it) == taskId }.getOrDefault(false) }

    fun find(context: Context, taskId: Int): ActivityManager.AppTask? = find(all(context), taskId)
}
