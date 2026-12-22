package com.droiddeck.launcher.session

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.function.BooleanSupplier

/** Install and prefetch share a lock; stopping Steam must not wait for an unrelated prefetch. */
internal fun acquireProtonInstallLock(lock: ReentrantLock, cancelled: BooleanSupplier?): Boolean {
    if (cancelled == null) {
        lock.lock()
        return true
    }
    try {
        while (!cancelled.asBoolean) {
            if (!lock.tryLock(100, TimeUnit.MILLISECONDS)) continue
            if (!cancelled.asBoolean) return true
            lock.unlock()
            return false
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
    return false
}
