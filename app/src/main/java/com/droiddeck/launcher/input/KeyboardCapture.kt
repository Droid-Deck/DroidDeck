package com.droiddeck.launcher.input

import android.util.Log
import android.view.Window
import android.view.WindowManager

/**
 * Android 16 QPR2 lets the focused window take system shortcuts (Meta, Alt+Tab, ...) before the system handles them,
 * with CAPTURE_KEYBOARD. Home, Overview and Power stay with the system, and holding Esc always ends the capture.
 */
object KeyboardCapture {
    private const val TAG = "KeyboardCapture"

    /** Returns whether the window's request changed. */
    fun apply(window: Window, on: Boolean): Boolean = apply(window.attributes, on) { window.attributes = it }

    internal fun apply(params: WindowManager.LayoutParams, on: Boolean, commit: (WindowManager.LayoutParams) -> Unit): Boolean {
        val type = params.javaClass
        val has = runCatching { type.getMethod("hasKeyboardCapture") }.getOrNull() ?: return false
        val set = runCatching { type.getMethod("setKeyboardCaptureEnabled", Boolean::class.javaPrimitiveType) }.getOrNull() ?: return false
        return runCatching {
            if (has.invoke(params) as Boolean == on) return false
            set.invoke(params, on)
            commit(params)
            Log.i(TAG, "system shortcuts go to " + if (on) "the session" else "Android")
            true
        }.getOrElse {
            Log.w(TAG, "keyboard capture unavailable", it)
            false
        }
    }
}
