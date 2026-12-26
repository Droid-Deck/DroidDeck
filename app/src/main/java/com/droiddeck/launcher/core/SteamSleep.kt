package com.droiddeck.launcher.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// The app's side of dd_steam_sleep() in droiddeck-session, which holds Steam's web helpers while a game is in front.
object SteamSleep {
    // The session's zRAM control file; the other files are named after it.
    @Volatile var control: File? = null

    // Something on screen is showing Steam's own pages beside the game, so they stay awake until it is gone.
    fun keepAwake(on: Boolean) {
        val control = control ?: return
        val awake = sibling(control, "awake")
        try {
            if (on) awake.createNewFile() else awake.delete()
        } catch (_: IOException) {
            return
        }
        if (on) wake()
    }

    // Lets held helpers go. True when there were any; with a wait, only once they all have their memory back.
    fun wake(waitMs: Long = 0): Boolean {
        val control = control ?: return false
        val marker = sibling(control, "asleep")
        if (!marker.isFile) return false
        val pids = synchronized(this) {
            try {
                val asked = marker.readText().split(' ', '\n').mapNotNull { it.trim().toIntOrNull() }
                val resume = sibling(control, "resume")
                val count = if (resume.isFile) resume.readText().trim().toLong() else 0L
                val fresh = sibling(control, "resume.new")
                fresh.writeText((count + 1).toString())
                Files.move(fresh.toPath(), resume.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                marker.delete()
                asked
            } catch (_: IOException) {
                return false
            } catch (_: NumberFormatException) {
                return false
            }
        }
        val deadline = System.nanoTime() + waitMs * 1_000_000
        while (waitMs > 0 && System.nanoTime() < deadline &&
            pids.any { sibling(control, "hold.$it").isFile && !sibling(control, "restored.$it").isFile }) {
            Thread.sleep(20)
        }
        return true
    }

    private fun sibling(control: File, suffix: String) = File(control.parentFile, "${control.name}.$suffix")
}
