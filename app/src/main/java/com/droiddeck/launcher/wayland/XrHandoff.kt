package com.droiddeck.launcher.wayland

/** The surface owner can change on the UI thread while the XR thread waits. */
internal class XrHandoff(private val lock: Any) {
    private class Transfer(val restore: () -> Unit)
    private var pending: Transfer? = null

    fun cancelAndRestore() {
        synchronized(lock) {
            val transfer = pending ?: return
            pending = null
            transfer.restore()
        }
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
                    token.restore()
                }
            }
        }
    }
}
