package com.droiddeck.launcher.frontend

import android.content.Intent

object LauncherReopen {
    fun revealsTask(
        action: String?,
        categories: Set<String>?,
        taskRoot: Boolean,
        restored: Boolean,
        pipActive: Boolean,
        ownTask: () -> Boolean,
    ): Boolean = action == Intent.ACTION_MAIN && categories?.contains(Intent.CATEGORY_LAUNCHER) == true &&
        !taskRoot && !restored && !pipActive && ownTask()
}
