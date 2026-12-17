package com.droiddeck.launcher.wayland

/** The surface owner can change on the UI thread while the XR thread waits. */
internal class XrHandoff(private val lock: Any) {
    private class Transfer(var restore: (() -> Unit)?)
    private var pending: Transfer? = null

    fun cancelAndRestore() {
        synchronized(lock) {
            val transfer = pending ?: return
            pending = null
            transfer.restore?.invoke()
        }
    }

    // XR already queued the detach. Losing its old screen only removes rollback.
    fun releaseOutgoingScreen(): Boolean = synchronized(lock) {
        val transfer = pending ?: return@synchronized false
        transfer.restore = null
        true
    }

    fun supersede() = synchronized(lock) { pending = null }

    fun transfer(
        suspendScreen: () -> () -> Unit,
        awaitRelease: () -> Boolean,
        activate: () -> Unit,
    ) {
        val token = synchronized(lock) {
            check(pending == null) { "XR handoff already in progress" }
            Transfer(suspendScreen()).also { pending = it }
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
                    token.restore?.invoke()
                }
            }
        }
    }
}
