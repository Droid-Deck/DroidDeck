package com.droiddeck.launcher.session

import org.json.JSONObject
import java.io.File

object SteamGameProcess {
    fun matches(cmdline: ByteArray): Boolean {
        val args = String(cmdline).split('\u0000')
        return args.indices.any { i ->
            args[i] == "waitforexitandrun" ||
                (args[i] == "SteamLaunch" &&
                    args.getOrNull(i + 1)?.startsWith("AppId=") == true)
        }
    }

    fun running(): Boolean =
        File("/proc").listFiles()?.any { p ->
            p.name.all(Char::isDigit) &&
                runCatching { File(p, "cmdline").readBytes() }
                    .getOrNull()?.let(::matches) == true
        } == true
    fun playing(cmdline: ByteArray): Boolean {
        val args = String(cmdline).split('\u0000')
        return args.indices.any { i ->
            args[i] == "SteamLaunch" && args.getOrNull(i + 1)?.startsWith("AppId=") == true &&
                "Install=1" !in args.drop(i + 2).takeWhile { it != "--" }
        }
    }

    fun playing(): Boolean =
        File("/proc").listFiles()?.any { p ->
            p.name.all(Char::isDigit) &&
                runCatching { File(p, "cmdline").readBytes() }
                    .getOrNull()?.let(::playing) == true
        } == true

    private fun steamAppIdForGameId(gameId: String): String? {
        if (gameId.isEmpty() || !gameId.all(Char::isDigit)) return null

        val numericId = gameId.toULongOrNull() ?: return null
        val appId = if (numericId > UInt.MAX_VALUE.toULong()) {
            numericId shr 32
        } else {
            numericId
        }

        return appId.takeIf { it != 0uL }?.toString()
    }

    fun matches(cmdline: ByteArray, gameId: String): Boolean {
        val expectedAppId = steamAppIdForGameId(gameId) ?: return false
        val args = String(cmdline).split('\u0000')

        for (i in args.indices) {
            if (args[i] == "SteamLaunch") {
                val appId = args.getOrNull(i + 1)
                    ?.takeIf { it.startsWith("AppId=") }
                    ?.removePrefix("AppId=")
                val launchOptions = args.drop(i + 2).takeWhile { it != "--" }

                if (appId == expectedAppId && "Install=1" !in launchOptions) return true
            }

            if (args[i] == "-applaunch" &&
                args.getOrNull(i + 1) == expectedAppId
            ) {
                return true
            }
        }

        return false
    }

    fun running(gameId: String, proc: File = File("/proc")): Boolean = runningPid(gameId, null, proc) != null

    fun runningPid(gameId: String, known: String?, proc: File = File("/proc")): String? {
        if (known != null && runs(File(proc, known), gameId)) return known
        return proc.listFiles()?.firstOrNull { p -> p.name.all(Char::isDigit) && runs(p, gameId) }?.name
    }

    // A window of the game in the agent's focus snapshot whose process still runs. Steam's launch chain can end
    // before the game does: on a game's first start, after Proton made the prefix, the reaper exited with code 0
    // and the game (Megabonk) kept running outside it, so its command line no longer showed the game.
    fun windowOpen(gameId: String, focus: JSONObject?, proc: File = File("/proc")): Boolean {
        val appId = steamAppIdForGameId(gameId)?.toLongOrNull() ?: return false
        val windows = focus?.optJSONArray("focusableWindows") ?: return false
        return (0 until windows.length()).any { i ->
            val w = windows.optJSONObject(i) ?: return@any false
            val pid = w.optLong("pid")
            w.optLong("appId") == appId && pid > 0 && File(proc, pid.toString()).isDirectory
        }
    }

    private fun runs(process: File, gameId: String): Boolean =
        runCatching { File(process, "cmdline").readBytes() }.getOrNull()?.let { matches(it, gameId) } == true

    // A front end that resumes a player by launching the same game again would otherwise have Steam
    // start it a second time, which Steam answers with "Game already running".
    fun alreadyRunning(requested: String, current: String?, proc: File = File("/proc")): Boolean {
        val appId = steamAppIdForGameId(requested) ?: return false
        return appId == steamAppIdForGameId(current.orEmpty()) && running(requested, proc)
    }
}
