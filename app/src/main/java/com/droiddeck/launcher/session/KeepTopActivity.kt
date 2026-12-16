package com.droiddeck.launcher.session

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.WindowManager

/**
 * Sits under DroidDeck's page on the other display while a session runs there, so that display's home is not
 * its top activity. lmkd's critical event kills that home first; restarted on top it takes the focus, which
 * drops the session to adj 50, and the same event kills the session next.
 */
class KeepTopActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        if (intent.getIntExtra(EXTRA_GENERATION, -1) != generation) {
            finishAndRemoveTask()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        guard?.takeIf { it !== this && !it.isFinishing }?.finishAndRemoveTask()
        guard = this
        startedAt = 0L
    }

    // Android gives a translucent activity alone in its task an input sink that takes every touch on its display,
    // whatever the window's flags. The page lies over this window, so a touch here means it no longer covers the
    // display, and the guard leaves until the page is shown again.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !isFinishing) {
            Log.i(TAG, "touched; leaving display ${window.decorView.display?.displayId}")
            stoodDown = true
            release()
        }
        return true
    }

    override fun onDestroy() {
        if (guard === this) guard = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "KeepTop"
        private const val EXTRA_GENERATION = "generation"
        private const val GAME_ASSISTANT = "com.odin.gameassistant"
        private const val START_TIMEOUT_MS = 2_000L
        private var generation = 0
        private var guard: KeepTopActivity? = null
        private var startedAt = 0L
        private var guardDisplay = -1
        private var stoodDown = false
        private var audioFocus: AudioFocusRequest? = null
        private var audio: AudioManager? = null

        val up get() = guard?.isFinishing == false || SystemClock.uptimeMillis() - startedAt < START_TIMEOUT_MS

        /** Android has created the guard, not just been asked to. */
        val created get() = guard?.isFinishing == false

        /** The page moved to another display: a guard left on the old one would take the first touch there. */
        fun releaseUnless(displayId: Int) {
            if (guardDisplay != -1 && guardDisplay != displayId) release()
        }

        /** Returns whether the guard was started; only once [holdAudioFocus] has succeeded. */
        fun show(context: Context, displayId: Int): Boolean {
            if (stoodDown || (audioFocus == null && gameAssistant(context)) || !canStart(context)) return false
            if (up) {
                if (guardDisplay == displayId) return false
                release()
            }
            return runCatching {
                val intent = Intent(context, KeepTopActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(EXTRA_GENERATION, ++generation)
                context.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
                startedAt = SystemClock.uptimeMillis()
                guardDisplay = displayId
                Log.i(TAG, "guarding display $displayId from a home launcher restart")
                true
            }.onFailure { Log.w(TAG, "could not guard display $displayId", it) }.getOrDefault(false)
        }

        // Without this feature Android ignores the launch display and would put the guard over the game. Before
        // Android 10 only one activity is resumed at a time, so the guard would pause the session it is there to keep.
        private fun canStart(context: Context) = android.os.Build.VERSION.SDK_INT >= 29 &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)

        /** The page was shown again: a guard that stood down for a touch or a lost audio focus may return. */
        fun rearm() {
            stoodDown = false
        }

        fun release() {
            generation++
            startedAt = 0L
            guardDisplay = -1
            guard?.takeIf { !it.isFinishing }?.finishAndRemoveTask()
        }

        /** The session left the front: the guard goes, and so does the audio focus. Coming back starts afresh. */
        fun end() {
            release()
            dropAudioFocus()
            stoodDown = false
        }

        // The Thor's Game Assistant plays every app with a task on the second display at that display's volume,
        // except the holder of the audio focus when the holder asked for it from the first display. Android records
        // the display whose focused activity changed last, which is the second display once the guard or its home
        // has come and gone there, so the focus is asked for once, as the session comes to the front, and kept until
        // it leaves. Without this the game's sound follows the bottom screen's volume slider while the guard is up.
        fun holdAudioFocus(context: Context): Boolean {
            if (audioFocus != null) return true
            if (!gameAssistant(context)) return true
            // A guard that stood down for another app's audio stays down until the page is shown again.
            if (stoodDown || !canStart(context)) return false
            val manager = context.getSystemService(AudioManager::class.java) ?: return false
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build())
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS) {
                        Log.i(TAG, "another app took the audio focus; leaving the other display")
                        audioFocus = null
                        stoodDown = true
                        release()
                    }
                }
                .build()
            if (manager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
            audioFocus = request
            audio = manager
            return true
        }

        private var hasGameAssistant: Boolean? = null

        private fun gameAssistant(context: Context) = hasGameAssistant
            ?: runCatching { context.packageManager.getPackageInfo(GAME_ASSISTANT, 0) }.isSuccess.also { hasGameAssistant = it }

        private fun dropAudioFocus() {
            val request = audioFocus ?: return
            audioFocus = null
            audio?.abandonAudioFocusRequest(request)
        }
    }
}
