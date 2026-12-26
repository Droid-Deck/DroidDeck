package com.droiddeck.launcher.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// The app's side of dd_steam_sleep() in droiddeck-session, which holds Steam's web helpers while a game is in front.
object SteamSleep {
    // The session's zRAM control file; the other files are named after it.
    @Volatile var control: File? = null

    // The helpers of the last wake, until a waiting caller has seen them all back.
    private var waking = emptyList<Int>()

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

    // Lets held helpers go. With a wait, true once these and those of an earlier wake have their memory back; without
    // one, true when there were any.
    fun wake(waitMs: Long = 0): Boolean {
        val control = control ?: return false
        val pids = synchronized(this) {
            val marker = sibling(control, "asleep")
            if (!marker.isFile) return@synchronized waking.also { if (it.isEmpty() || waitMs <= 0) return false }
            try {
                val asked = marker.readText().split(' ', '\n').mapNotNull { it.trim().toIntOrNull() }
                val resume = sibling(control, "resume")
                val count = if (resume.isFile) resume.readText().trim().toLong() else 0L
                val fresh = sibling(control, "resume.new")
                fresh.writeText((count + 1).toString())
                // The marker goes first: the session either sees it gone and asks nobody, or asked with the old count.
                marker.delete()
                try {
                    Files.move(fresh.toPath(), resume.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    marker.writeText(asked.joinToString(" "))
                    throw e
                }
                waking = asked
                asked
            } catch (_: IOException) {
                return false
            } catch (_: NumberFormatException) {
                return false
            }
        }
        if (waitMs <= 0) return true
        val deadline = System.nanoTime() + waitMs * 1_000_000
        while (pids.any { held(control, it) }) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(20)
        }
        synchronized(this) {
            if (waking == pids) {
                // A helper's own request would outrank the suspend that may follow.
                pids.forEach { sibling(control, "hold.$it").delete() }
                waking = emptyList()
            }
        }
        return true
    }

    // Wakes them and tells whether none is held any more, also when none was.
    fun awake(waitMs: Long): Boolean {
        wake(waitMs)
        val control = control ?: return true
        return synchronized(this) { waking.isEmpty() && !sibling(control, "asleep").isFile }
    }

    // Writing (an empty answer) or written (the size), and not read back yet. Any other answer, or none, holds nothing.
    private fun held(control: File, pid: Int): Boolean {
        if (!sibling(control, "hold.$pid").isFile || sibling(control, "restored.$pid").isFile) return false
        val answer = try {
            sibling(control, "ack.$pid").readText().trim()
        } catch (_: IOException) {
            return false
        }
        return answer.isEmpty() || (answer.toLongOrNull() ?: 0) > 0
    }

    private fun sibling(control: File, suffix: String) = File(control.parentFile, "${control.name}.$suffix")
}
