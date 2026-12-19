package com.droiddeck.launcher.wayland

/** The surface owner can change on the UI thread while the XR thread waits. */
internal class XrHandoff(private val lock: Any) {
    private class Transfer(var restore: (() -> Unit)?) {
        var superseded = false
    }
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

    fun supersede() = synchronized(lock) {
        pending?.superseded = true
        pending = null
    }

    /** False means a newer flat binding won. A failed release still aborts XR. */
    fun transfer(
        suspendScreen: () -> () -> Unit,
        awaitRelease: () -> Boolean,
        activate: () -> Unit,
    ): Boolean {
        val token = synchronized(lock) {
            check(pending == null) { "XR handoff already in progress" }
            Transfer(suspendScreen()).also { pending = it }
        }
        try {
            check(awaitRelease()) { "XR screen release refused or timed out" }
            return synchronized(lock) {
                if (token.superseded) return@synchronized false
                check(pending === token) { "XR session changed" }
                activate()
                pending = null
                true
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
