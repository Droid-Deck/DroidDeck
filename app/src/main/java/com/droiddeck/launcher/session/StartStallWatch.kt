package com.droiddeck.launcher.session

import android.util.Log

/**
 * Before the session folder opens, no session.log or app.log exists, so a start that hangs there leaves no trace of
 * where. This writes the waiting thread's stack, and the other DroidDeck threads that may hold what it waits for, to
 * the events a problem report carries.
 */
internal object StartStallWatch {
    private const val TAG = "StartStallWatch"
    private const val OWN_CODE = "com.droiddeck."
    private const val FRAMES = 24

    fun watch(
        starting: Thread,
        opened: () -> Boolean,
        checksAtMs: List<Long> = listOf(15_000L, 60_000L),
        threads: () -> Map<Thread, Array<StackTraceElement>> = Thread::getAllStackTraces,
        record: (Map<String, Any?>) -> Unit = { SessionEvents.record("start.stalled", it) },
    ): Thread = Thread({
        var waited = 0L
        for (at in checksAtMs) {
            try {
                starting.join(at - waited)
            } catch (_: InterruptedException) {
                return@Thread
            }
            waited = at
            if (!starting.isAlive || opened()) return@Thread
            runCatching { record(describe(starting, at, threads())) }.onFailure { Log.w(TAG, "start stall", it) }
        }
    }, "start-stall-watch").apply {
        isDaemon = true
        start()
    }

    fun describe(starting: Thread, waitedMs: Long, threads: Map<Thread, Array<StackTraceElement>>): Map<String, Any?> {
        fun text(thread: Thread, stack: Array<StackTraceElement>) =
            "${thread.name} ${thread.state}: " + stack.take(FRAMES).joinToString(" < ")
        val others = threads.entries
            .filter { (thread, stack) -> thread != starting && thread != Thread.currentThread() &&
                stack.any { it.className.startsWith(OWN_CODE) } }
            .joinToString("\n") { text(it.key, it.value) }
        return mapOf(
            "ms" to waitedMs,
            "starting" to text(starting, threads[starting] ?: starting.stackTrace),
            "others" to others,
        )
    }
}
