package com.droiddeck.launcher.session

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.HomeApp

/**
 * The floating session's task has the app's own affinity and is always on top, so Android puts new DroidDeck
 * screens inside it. Whatever lands there moves to the front end's task.
 */
object PipGuard {
    private const val EXTRA_MOVED = "com.droiddeck.launcher.MOVED_OUT_OF_PIP"
    private const val GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    private const val NEW_WINDOW = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK

    fun watch(activity: Activity) {
        if (PipPolicy.mayFloat(activity.javaClass.name)) return
        if (activity.isInPictureInPictureMode) leave(activity)
        else (activity as? ComponentActivity)?.addOnPictureInPictureModeChangedListener {
            if (it.isInPictureInPictureMode && !activity.isFinishing) leave(activity)
        }
    }

    private fun leave(activity: Activity) {
        if (activity.intent.getBooleanExtra(EXTRA_MOVED, false)) return
        val next = Intent(activity.intent).putExtra(EXTRA_MOVED, true)
        next.flags = next.flags and (GRANTS or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            if (activity is FrontEndActivity) HomeApp.showFrontEnd(activity, next) else startBeside(activity, next)
        }.onFailure { android.util.Log.w("PipGuard", "could not move ${activity.localClassName} out of picture in picture", it) }
            .onSuccess {
                activity.finish()
                @Suppress("DEPRECATION") activity.overridePendingTransition(0, 0)
            }
    }

    private fun startBeside(activity: Activity, intent: Intent) {
        val frontEnd = HomeApp.frontEndTask(activity, onTop = false)
        if (frontEnd != null && runCatching { frontEnd.startActivity(activity, intent, null) }.isSuccess) return
        activity.startActivity(intent.addFlags(NEW_WINDOW))
    }

    /** A screen the front end opens stays in the front end's task; as a new task it would open in the floating one and move. */
    fun stayInTask(activity: Activity, intent: Intent) {
        if (!SessionState.pipActive || intent.flags and NEW_WINDOW != Intent.FLAG_ACTIVITY_NEW_TASK ||
            intent.component?.packageName != activity.packageName) return
        val target = intent.resolveActivityInfo(activity.packageManager, 0) ?: return
        if (target.taskAffinity == activity.applicationInfo.taskAffinity && target.launchMode != ActivityInfo.LAUNCH_SINGLE_TASK)
            intent.flags = intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK.inv()
    }
}
