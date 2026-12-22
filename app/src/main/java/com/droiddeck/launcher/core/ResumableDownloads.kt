package com.droiddeck.launcher.core

import java.io.File
import java.nio.file.Files
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal object ResumableDownloads {
    private const val VALIDATOR_SUFFIX = ".resume.properties"
    internal const val LIFETIME_MS = 7 * 24 * 60 * 60 * 1000L
    private val locks = Array(64) { ReentrantLock() }
    private val partName = Regex("[0-9a-f]{64}\\.part")

    private fun stripe(name: String) = locks[(name.hashCode() and Int.MAX_VALUE) % locks.size]

    fun <T> withPartial(directory: File, key: String, action: (File) -> T): T {
        val name = "$key.part"
        require(partName.matches(name))
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        expire(directory, System.currentTimeMillis() - LIFETIME_MS)
        val part = File(directory, name)
        return stripe(name).withLock {
            check(!Files.isSymbolicLink(part.toPath()) && !Files.isSymbolicLink(validator(part).toPath()))
            action(part)
        }
    }

    fun retain(part: File, expectedSize: Long, sha256: String): Boolean {
        if ((expectedSize > 0 && part.length() >= expectedSize) || !Downloader.hasResumablePartial(part, sha256)) return false
        part.setLastModified(System.currentTimeMillis())
        return true
    }

    internal fun expire(directory: File, cutoff: Long) {
        directory.listFiles().orEmpty().asSequence().map { it.name.removeSuffix(VALIDATOR_SUFFIX) }.distinct()
            .filter(partName::matches).forEach { name ->
                val lock = stripe(name)
                if (lock.isHeldByCurrentThread || !lock.tryLock()) return@forEach
                try {
                    val part = File(directory, name)
                    val lastActivity = if (part.exists()) part.lastModified() else validator(part).lastModified()
                    if (lastActivity < cutoff) Downloader.clearPartial(part)
                } finally {
                    lock.unlock()
                }
            }
    }

    private fun validator(part: File) = File(part.path + VALIDATOR_SUFFIX)
}
