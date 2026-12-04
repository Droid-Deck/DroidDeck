package com.droiddeck.launcher.runtime

import android.util.Log
import com.droiddeck.launcher.core.FileUtils
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

object LegacyNames {
    private const val TAG = "LegacyNames"
    const val SESSION_SCRIPT = "/usr/local/bin/bannerlator-session"
    val SCRIPTS = listOf(
        "appimage-run", "bwrap", "desktop-games", "flatpak", "flatpak-run", "flatpak-setup",
        "game-env", "login1", "netmanager", "pad-defaults", "proton-extra", "script-run",
        "seed-redists", "session", "steam-games", "steam-install", "steam-launch",
        "steam-library", "steam-shim", "steam-shortcuts",
    )
    private val LINKED_DIRS = listOf("etc/bannerlator" to "etc/droiddeck", "usr/local/share/bannerlator" to "usr/local/share/droiddeck")
    private val MOVED_FILES = listOf(
        "etc/bannerlator-net" to "etc/droiddeck-net",
        "etc/bannerlator-network.json" to "etc/droiddeck-network.json",
        "etc/bannerlator-wifi-scan-request" to "etc/droiddeck-wifi-scan-request",
    )
    private val RETIRED_FILES = listOf("libblsession.so", "libblfastpath.so", "libblaudit.so").map { "usr/local/lib/$it" } +
        listOf("x86_64", "i386").map { "usr/local/lib/droiddeck-fex/$it/libblsession.so" }
    private const val LEGACY_MARKER = ".bl-"
    private val QUEUED_MARKERS = setOf(".bl-proton-extra", ".bl-steam-urls")
    private val MENU_REWRITES = listOf(
        Triple("usr/local/share/applications", "/usr/local/bin/bannerlator-", "/usr/local/bin/droiddeck-"),
        Triple("usr/share/applications", "Exec=env APPIMAGE_EXTRACT_AND_RUN=1 /opt/appimages/",
            "Exec=${DesktopCatalog.APPIMAGE_EXEC} /opt/appimages/"),
    )

    @JvmStatic
    @Synchronized
    fun migrateEtc(root: File) {
        for ((old, new) in LINKED_DIRS) moveAndLink(File(root, old), File(root, new))
        clearEmptyStandIn(root)
        File(root, NO_THERMAL).mkdirs()
    }

    /**
     * It stands in for /sys/bus/pci/devices, and libpci exits the whole process on an entry it cannot
     * parse; older builds let thermal bind mount points leak into it. The guest can write here, so a
     * link is never followed: one in place of the folder is removed, and one above it stops the cleanup.
     */
    private fun clearEmptyStandIn(root: File) {
        val linkedAbove = listOf("etc", "etc/droiddeck").firstOrNull { Files.isSymbolicLink(File(root, it).toPath()) }
        if (linkedAbove != null) {
            Log.w(TAG, "not clearing the empty stand-in: $linkedAbove is a link")
            return
        }
        val empty = File(root, "etc/droiddeck/empty")
        if (Files.isSymbolicLink(empty.toPath())) runCatching { Files.delete(empty.toPath()) }
            .onFailure { Log.w(TAG, "could not remove the link at $empty", it); return }
        empty.mkdirs()
        empty.listFiles()?.forEach { entry ->
            runCatching { deleteWithoutFollowing(entry.toPath()) }.onFailure { Log.w(TAG, "could not clear $entry", it) }
        }
    }

    private fun deleteWithoutFollowing(path: java.nio.file.Path) {
        if (Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { entries -> entries.forEach(::deleteWithoutFollowing) }
        }
        Files.deleteIfExists(path)
    }

    /** Stands in for a /sys/class/thermal the kernel won't list; proot adds the bound zones' mount points to it. */
    const val NO_THERMAL = "etc/droiddeck/no-thermal"

    @Synchronized
    fun migrateRootfs(root: File) {
        migrateEtc(root)
        for ((old, new) in MOVED_FILES) move(File(root, old), File(root, new))
        for (path in RETIRED_FILES) File(root, path).delete()
        File(root, "root").listFiles { f -> f.name.startsWith(LEGACY_MARKER) }?.forEach {
            val target = File(it.parentFile, ".dd-" + it.name.removePrefix(LEGACY_MARKER))
            if (it.name in QUEUED_MARKERS && it.isFile && !isLink(it) && target.isFile && !isLink(target)) {
                val queued = it.readText()
                if (queued.isNotBlank()) {
                    val separator = if (target.length() > 0 && !target.readText().endsWith("\n")) "\n" else ""
                    target.appendText(separator + if (queued.endsWith("\n")) queued else queued + "\n")
                }
                FileUtils.delete(it)
            } else {
                move(it, target)
            }
        }
        linkScripts(root)
        rewriteMenuEntries(root)
    }

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    private fun move(legacy: File, target: File) {
        if (isLink(legacy) || !legacy.exists()) return
        if (legacy.isDirectory && !isLink(target) && (target.isDirectory || !target.exists())) {
            target.mkdirs()
            legacy.listFiles()?.forEach { move(it, File(target, it.name)) }
            if (!legacy.delete()) Log.w(TAG, "could not empty $legacy")
            return
        }
        if (target.exists() || isLink(target)) {
            FileUtils.delete(legacy)
        } else if (!legacy.renameTo(target)) {
            Log.w(TAG, "could not move $legacy to $target")
        }
    }

    private fun moveAndLink(legacy: File, target: File) {
        if (isLink(legacy) || !legacy.exists()) return
        move(legacy, target)
        if (!legacy.exists()) replaceWithLink(legacy, target)
    }

    private fun replaceWithLink(legacy: File, target: File) {
        val link = File(legacy.parentFile, legacy.name + ".link")
        FileUtils.delete(link)
        try {
            Files.createSymbolicLink(link.toPath(), Paths.get(target.name))
            if (!link.renameTo(legacy)) {
                FileUtils.delete(link)
                Log.w(TAG, "could not link $legacy to ${target.name}")
            }
        } catch (e: Exception) {
            FileUtils.delete(link)
            Log.w(TAG, "could not link $legacy to ${target.name}", e)
        }
    }

    private fun linkScripts(root: File) {
        val bin = File(root, "usr/local/bin")
        for (name in SCRIPTS) {
            val target = File(bin, "droiddeck-$name")
            val legacy = File(bin, "bannerlator-$name")
            if (!target.isFile || isLink(target)) continue
            if (isLink(legacy)) {
                val points = runCatching { Files.readSymbolicLink(legacy.toPath()).toString() }.getOrNull()
                if (points == target.name) continue
            } else if (!legacy.exists()) {
                continue
            }
            replaceWithLink(legacy, target)
        }
    }

    private fun rewriteMenuEntries(root: File) {
        for ((dir, old, new) in MENU_REWRITES) {
            val entries = File(root, dir).listFiles { f -> f.isFile && f.name.startsWith("droiddeck-") && f.name.endsWith(".desktop") } ?: continue
            for (entry in entries) {
                val text = FileUtils.readString(entry) ?: continue
                if (!text.contains(old)) continue
                val staged = File(entry.parentFile, entry.name + ".staged")
                if (!FileUtils.writeString(staged, text.replace(old, new)) || !staged.renameTo(entry)) {
                    staged.delete()
                    Log.w(TAG, "could not rewrite $entry")
                }
            }
        }
    }
}
