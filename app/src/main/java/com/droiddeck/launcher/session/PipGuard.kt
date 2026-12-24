package com.droiddeck.launcher.session

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.HomeApp
import java.util.UUID
import java.util.WeakHashMap

/**
 * The floating session's task has the app's own affinity and is always on top, so Android puts new DroidDeck
 * screens inside it. Whatever lands there moves to the front end's task.
 */
object PipGuard {
    private const val TAG = "PipGuard"
    private const val EXTRA_MOVE = "com.droiddeck.launcher.MOVED_OUT_OF_PIP"
    private const val GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    private const val NEW_WINDOW = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK

    private var move: String? = null
    private val replacements = WeakHashMap<Activity, () -> Unit>()

    fun watch(activity: Activity, savedInstanceState: Bundle?) {
        if (PipPolicy.mayFloat(activity.javaClass.name)) return
        val moved = move != null && activity.intent.getStringExtra(EXTRA_MOVE) == move
        if (moved) move = null
        if (activity.isInPictureInPictureMode) {
            if (moved) return
            leave(activity, handled = savedInstanceState != null || activity.intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)
        } else (activity as? ComponentActivity)?.addOnPictureInPictureModeChangedListener {
            if (it.isInPictureInPictureMode && !activity.isFinishing) leave(activity, handled = true)
        }
    }

    fun destroyed(activity: Activity) {
        val start = replacements.remove(activity) ?: return
        runCatching(start).onFailure { Log.w(TAG, "could not reopen ${activity.localClassName}", it) }
    }

    /** [handled]: the front end already acted on its intent, so the link or game in it must not run again. */
    private fun leave(activity: Activity, handled: Boolean) {
        val id = UUID.randomUUID().toString().also { move = it }
        val frontEnd = activity is FrontEndActivity
        val next = (if (frontEnd && handled) Intent(activity, FrontEndActivity::class.java) else Intent(activity.intent)).putExtra(EXTRA_MOVE, id)
        next.flags = next.flags and (GRANTS or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (frontEnd) {
            if (runCatching { HomeApp.showFrontEnd(activity, next) }
                    .onFailure { Log.w(TAG, "could not move the front end out of picture in picture", it) }.isFailure) return
        } else {
            // A closing sign-in screen clears cookies and lets go of the session, so its replacement starts after that.
            val app = activity.applicationContext
            val task = HomeApp.frontEndTask(activity, onTop = false)
            replacements[activity] = {
                if (task == null || runCatching { task.startActivity(app, next, null) }.isFailure) app.startActivity(next.addFlags(NEW_WINDOW))
            }
        }
        activity.finish()
        @Suppress("DEPRECATION") activity.overridePendingTransition(0, 0)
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
