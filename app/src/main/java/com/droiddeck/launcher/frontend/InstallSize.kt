package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.stores.download.DownloadQueue
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal object InstallSize {
    private val pool = ThreadPoolExecutor(
        2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(128), DownloadQueue.workerFactory("disk-size"),
    ).apply { allowCoreThreadTimeOut(true) }

    fun submit(work: (cancelled: () -> Boolean) -> Long?): CompletableFuture<Long?> {
        val result = CompletableFuture<Long?>()
        try {
            pool.execute {
                if (!result.isCancelled) {
                    result.complete(runCatching { work { result.isCancelled } }.getOrNull())
                }
            }
        } catch (_: RejectedExecutionException) {
            result.complete(null)
        }
        return result
    }

    fun measure(
        folder: File, maxEntries: Int = 500_000, maxMillis: Long = 30_000, cancelled: () -> Boolean = { false },
    ): Long? = runCatching {
        val start = System.nanoTime()
        val root = folder.toPath().toRealPath()
        if (!Files.isDirectory(root)) return null
        var total = 0L
        var entries = 0
        fun checkBudget() {
            check(++entries <= maxEntries && !cancelled() && !Thread.currentThread().isInterrupted &&
                System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(maxMillis))
        }
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkBudget()
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkBudget()
                if (attrs.isRegularFile && !file.fileName.toString().startsWith(".droiddeck")) {
                    total = Math.addExact(total, attrs.size())
                }
                return FileVisitResult.CONTINUE
            }
        })
        total
    }.getOrNull()
}
