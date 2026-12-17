package com.droiddeck.launcher.wayland

/** The surface owner can change on the UI thread while the XR thread waits. */
internal class XrHandoff(private val lock: Any) {
    private var pending: Any? = null

    fun supersede() = synchronized(lock) { pending = null }

    fun transfer(
        suspendScreen: () -> () -> Unit,
        awaitRelease: () -> Boolean,
        activate: () -> Unit,
    ) {
        val token = Any()
        val restore = synchronized(lock) {
            check(pending == null) { "XR handoff already in progress" }
            suspendScreen().also { pending = token }
        }
        try {
            check(awaitRelease()) { "XR screen release refused or timed out" }
            synchronized(lock) {
                check(pending === token) { "XR handoff superseded" }
                activate()
                pending = null
            }
        } finally {
            synchronized(lock) {
                if (pending === token) {
                    pending = null
                    restore()
                }
            }
        }
    }
}
