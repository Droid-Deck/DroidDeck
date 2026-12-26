package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.ProotFastPath
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

internal object SteamDeckIdentity {
    fun addToSession(
        context: Context,
        sessionRoot: File,
        runtimeDir: File,
        sharedStorage: File?,
        extraBinds: MutableList<String>,
        fastPath: Boolean,
    ) {
        val enabled = SessionPrefs.steamDeckIdentity(context)
        if (enabled && SessionState.mode != SessionService.MODE_STEAM) return
        // Steam unregisters managed libraries omitted from the session inventory.
        val room = if (enabled && fastPath) {
            ProotFastPath.MAX_BINDS - LinuxRuntime.binds(context, sessionRoot, runtimeDir, sharedStorage, extraBinds).size
        } else Int.MAX_VALUE
        try {
            val dir = File(context.noBackupFilesDir, "steam-deck-identity")
            val identity = binds(dir, SessionState.steamClientArch, enabled, room)
            if (identity.isEmpty()) retire(dir)
            if (enabled && identity.isEmpty()) Log.w("SessionService", "Steam Deck identity unavailable this session")
            extraBinds.addAll(identity)
        } catch (e: IOException) {
            Log.w("SessionService", "Could not prepare Steam Deck identity", e)
        }
    }

    fun binds(dir: File, arch: String?, enabled: Boolean, room: Int = Int.MAX_VALUE): List<String> {
        if (!enabled) return emptyList()
        // Steam reads NUL-terminated device tree properties on ARM and DMI text on x86.
        val properties = when (arch) {
            "arm64" -> mapOf(
                "/proc/device-tree/compatible" to "Valve\u0000",
                "/proc/device-tree/model" to "Jupiter\u0000",
            )
            "x86_64" -> mapOf(
                "/sys/devices/virtual/dmi/id/sys_vendor" to "Valve\n",
                "/sys/devices/virtual/dmi/id/product_name" to "Jupiter\n",
            )
            else -> return emptyList()
        }
        if (properties.size > room) return emptyList()
        Files.createDirectories(dir.toPath())
        if (Files.isSymbolicLink(dir.toPath())) throw IOException("Linked Steam Deck identity directory")
        return properties.map { (path, value) ->
            val file = File(dir, path.substringAfterLast('/'))
            stage(file, value)
            "${file.path}:$path"
        }
    }

    private fun retire(dir: File) {
        // Restored native processes still have their saved bind paths.
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        for (name in listOf("compatible", "model", "sys_vendor", "product_name")) {
            Files.deleteIfExists(File(dir, name).toPath())
        }
    }

    private fun stage(file: File, value: String) {
        if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !file.canWrite() &&
            file.length() == value.length.toLong() && file.readText() == value) return
        val tmp = File.createTempFile("deck", null, file.parentFile)
        try {
            tmp.writeText(value)
            if (!tmp.setReadOnly()) throw IOException("Cannot protect Steam Deck identity")
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }
}
