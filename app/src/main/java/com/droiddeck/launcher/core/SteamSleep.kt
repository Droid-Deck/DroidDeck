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
            if (!marker.isFile) return@synchronized asked(control).also { if (it.isEmpty() || waitMs <= 0) return false }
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
        // A helper's own request would outrank the suspend that may follow.
        pids.forEach { sibling(control, "hold.$it").delete() }
        return true
    }

    // Wakes them and tells whether none is held any more, also when none was.
    fun awake(waitMs: Long): Boolean {
        wake(waitMs)
        val control = control ?: return true
        return synchronized(this) { asked(control).isEmpty() && !sibling(control, "asleep").isFile }
    }

    // Helpers with a request to be held. A suspend's requests for single processes have another mode.
    private fun asked(control: File): List<Int> = control.parentFile?.listFiles().orEmpty().mapNotNull { file ->
        val pid = file.name.substringAfter("${control.name}.hold.", "").toIntOrNull() ?: return@mapNotNull null
        val request = try {
            file.readText()
        } catch (_: IOException) {
            return@mapNotNull null
        }
        pid.takeIf { request.startsWith("4 ") }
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
