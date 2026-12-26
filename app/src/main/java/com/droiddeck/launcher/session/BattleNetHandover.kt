package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.ReadBuffer
import com.droiddeck.launcher.runtime.BattleNet
import com.droiddeck.launcher.stores.battlenet.BattleNetDownload
import java.io.File
import kotlinx.coroutines.delay

internal object BattleNetHandover {
    // Battle.net removes the request file even when it gives up. Only the game's -uid confirms launch.
    suspend fun whenRunning(uid: String, proc: File = File("/proc"), attempts: Int = 60, onLaunch: () -> Unit) {
        val title = BattleNet.title(uid) ?: return
        val expected = BattleNetDownload.launchUid(title)
        val buffer = ReadBuffer()
        repeat(attempts) { attempt ->
            if (attempt > 0) delay(2_000)
            val launched = proc.listFiles()?.any { entry ->
                if (!entry.name.all(Char::isDigit)) return@any false
                val size = buffer.read(File(entry, "cmdline"))
                if (size <= 0) return@any false
                val args = String(buffer.bytes, 0, size, Charsets.UTF_8).split('\u0000')
                args.first().endsWith(".exe", ignoreCase = true) && args.indices.any { i ->
                    args[i].equals("-uid", ignoreCase = true) && args.getOrNull(i + 1).equals(expected, ignoreCase = true)
                }
            }
            if (launched == true) return onLaunch()
        }
    }
}
