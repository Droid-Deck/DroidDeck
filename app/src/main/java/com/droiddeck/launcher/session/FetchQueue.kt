package com.droiddeck.launcher.session

import android.util.Log

/**
 * Runs one fetch after another on a thread of its own. Each request gets the result of its own fetch, so one that
 * fails does not fail those waiting behind it. Requests for the same key wait for one fetch.
 */
internal class FetchQueue<K>(private val name: String) {
    private class Request(val fetch: () -> Boolean) {
        val callbacks = mutableListOf<(Boolean) -> Unit>()
    }

    private val lock = Any()
    private var running = false
    private val waiting = LinkedHashMap<K, Request>()

    /** [onWait] runs before [fetch] can start, and only when another one is under way. */
    fun add(key: K, onWait: () -> Unit = {}, onDone: (Boolean) -> Unit = {}, fetch: () -> Boolean) {
        synchronized(lock) {
            waiting.getOrPut(key) { Request(fetch) }.callbacks += onDone
            if (running) {
                onWait()
                return
            }
            running = true
        }
        Thread(::work, name).start()
    }

    private fun work() {
        while (true) {
            val request = synchronized(lock) {
                val key = waiting.keys.firstOrNull()
                if (key == null) running = false
                key?.let(waiting::remove)
            } ?: return
            val ok = runCatching(request.fetch).onFailure { Log.w(name, "fetch failed", it) }.getOrDefault(false)
            request.callbacks.forEach { done -> runCatching { done(ok) }.onFailure { Log.w(name, "callback failed", it) } }
        }
    }
}
