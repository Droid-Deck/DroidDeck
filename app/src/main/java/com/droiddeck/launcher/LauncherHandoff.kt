package com.droiddeck.launcher

import android.os.Bundle
import android.os.SystemClock
import java.util.UUID

/**
 * State a restarting launcher passes to its replacement inside this process. The intent only carries the id
 * that claims it, because FrontEndActivity is exported and any app could fill the extras.
 */
internal object LauncherHandoff {
    private const val LIFETIME_MS = 10_000L
    private var state: Bundle? = null
    private var at = 0L
    private var id: String? = null

    @Synchronized
    fun put(carried: Bundle): String {
        state = carried
        at = SystemClock.elapsedRealtime()
        return UUID.randomUUID().toString().also { id = it }
    }

    @Synchronized
    fun take(claim: String?): Bundle? {
        if (claim == null || claim != id) return null
        val carried = state
        state = null
        id = null
        return carried?.takeIf { SystemClock.elapsedRealtime() - at <= LIFETIME_MS }
    }
}
