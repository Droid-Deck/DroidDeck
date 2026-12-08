package com.droiddeck.launcher.stores.xbox

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal object XboxInstallReceipt {
    // The start boundary follows the queue entry, including across restarts.
    // A queued-but-unstarted operation must not adopt an earlier receipt.
    class Attempt(started: Boolean) {
        @Volatile var started = started
            private set

        @Synchronized
        fun begin(installed: Boolean, retirePrevious: () -> Unit) {
            if (!started && installed) retirePrevious()
            started = true
        }
    }

    // The backend may resolve a different content build than the catalog's
    // selection. New receipts use the stable Store ID; old test builds only had
    // a content ID, so acknowledge those only when it matches the selection.
    fun acknowledge(folder: File, storeId: String, contentId: String) {
        val store = folder.toPath().resolve(".xodus-container")
        val staging = store.resolve(".droiddeck-legacy-unpack")
        for (directory in listOf(store, staging)) {
            if (Files.notExists(directory, NOFOLLOW_LINKS)) return
            check(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "Xbox install receipt folder is not a directory." }
        }
        val receipt = staging.resolve(".publish-complete")
        if (Files.notExists(receipt, NOFOLLOW_LINKS)) return
        check(Files.isRegularFile(receipt, NOFOLLOW_LINKS)) { "Xbox install receipt is not a file." }
        val bytes = Files.newInputStream(receipt, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(257)
            var used = 0
            while (used < buffer.size) {
                val read = input.read(buffer, used, buffer.size - used)
                if (read == -1) break
                used += read
            }
            check(used < buffer.size) { "Xbox install receipt is too large." }
            String(buffer, 0, used, Charsets.UTF_8)
        }
        val lines = bytes.split('\n')
        check(lines.firstOrNull() in setOf("new", "update") && when (lines.size) {
            2 -> lines[1].equals(contentId, ignoreCase = true)
            3 -> lines[1].equals(storeId, ignoreCase = true) && lines[2].isNotBlank() && '\r' !in lines[2]
            else -> false
        }) { "Xbox install receipt does not match this title." }
        Files.delete(receipt)
    }
}
