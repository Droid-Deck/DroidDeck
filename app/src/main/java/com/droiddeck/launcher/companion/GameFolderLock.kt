package com.droiddeck.launcher.companion

import java.util.concurrent.ConcurrentHashMap

/**
 * One lock per game, held by companion packages and Nexus mods while they check who owns a path and write it, so two of
 * them can never both claim the same file.
 */
internal object GameFolderLock {
    private val locks = ConcurrentHashMap<Long, Any>()

    fun of(key: Long): Any = locks.getOrPut(key) { Any() }
}
