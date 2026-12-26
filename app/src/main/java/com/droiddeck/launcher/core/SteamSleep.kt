package com.droiddeck.launcher.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// The app's side of dd_steam_sleep() in droiddeck-session, which holds Steam's web helpers while a game is in front.
object SteamSleep {
    // The session's zRAM control file; the other files are named after it.
    @Volatile var control: File? = null

    private val awakeFor = HashSet<String>()

    // Steam's own pages are on screen beside the game, or a save needs every process: they stay awake for as long as
    // anyone asks.
    fun keepAwake(on: Boolean, by: String = "panel") {
        val control = control ?: return
        val awake = sibling(control, "awake")
        try {
            synchronized(awakeFor) {
                if (on) awakeFor.add(by) else awakeFor.remove(by)
                if (awakeFor.isNotEmpty()) awake.createNewFile() else awake.delete()
            }
        } catch (_: IOException) {
            return
        }
        if (on) wake()
    }

    // Lets held helpers go. With a wait, true once these and those of an earlier wake, here or in the session, have their
    // memory back; without one, true when there were any.
    fun wake(waitMs: Long = 0): Boolean {
        val control = control ?: return false
        val pids = synchronized(this) {
            val marker = sibling(control, "asleep")
            if (!marker.isFile) return@synchronized stillHeld(control).also { if (it.isEmpty() || waitMs <= 0) return false }
            try {
                val asked = marker.readText().split(' ', '\n').mapNotNull { it.trim().toIntOrNull() }
                val resume = sibling(control, "resume")
                val count = if (resume.isFile) resume.readText().trim().toLong() else 0L
                // Not the session's own name for it, which may be writing one at the same time.
                val fresh = sibling(control, "resume.app.new")
                fresh.writeText((count + 1).toString())
                // The marker goes first: the session either sees it gone and asks nobody, or asked with the old count.
                marker.delete()
                try {
                    Files.move(fresh.toPath(), resume.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    marker.writeText(asked.joinToString(" "))
                    throw e
                }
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
        return true
    }

    // Whether the session holds helpers and each of them has written its memory.
    fun holds(): Boolean {
        val control = control ?: return false
        return synchronized(this) {
            if (!sibling(control, "asleep").isFile) return@synchronized false
            val pids = stillHeld(control)
            pids.isNotEmpty() && pids.all { !answer(control, it).isNullOrEmpty() }
        }
    }

    // Wakes them and tells whether none is held any more, also when none was.
    fun awake(waitMs: Long): Boolean {
        wake(waitMs)
        val control = control ?: return true
        return synchronized(this) { stillHeld(control).isEmpty() && !sibling(control, "asleep").isFile }
    }

    // Of the helpers the session asked, whose files it also removes; a suspend asks under names without the "s".
    private fun stillHeld(control: File): List<Int> = control.parentFile?.listFiles().orEmpty()
        .mapNotNull { it.name.substringAfter("${control.name}.hold.s", "").toIntOrNull() }
        .filter { held(control, it) }

    // Writing (an empty answer) or written (the size), and not read back yet. Any other answer, or none, holds nothing.
    private fun held(control: File, pid: Int): Boolean {
        if (!sibling(control, "hold.s$pid").isFile || sibling(control, "restored.s$pid").isFile) return false
        return answer(control, pid)?.let { it.isEmpty() || (it.toLongOrNull() ?: 0) > 0 } ?: false
    }

    private fun answer(control: File, pid: Int): String? = try {
        sibling(control, "ack.s$pid").readText().trim()
    } catch (_: IOException) {
        null
    }

    private fun sibling(control: File, suffix: String) = File(control.parentFile, "${control.name}.$suffix")
}
