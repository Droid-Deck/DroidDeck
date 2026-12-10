package com.droiddeck.launcher.runtime

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.droiddeck.launcher.R
import java.io.File

object DesktopIso {
    private const val TAG = "DesktopIso"
    private const val SCRIPT = "/usr/local/bin/droiddeck-desktop-iso"
    private const val INCOMING = "opt/droiddeck-iso-incoming.iso"

    fun installed(context: Context): Boolean =
        File(LinuxRuntime.rootDir(context), "opt/droiddeck-iso/session").isFile

    fun name(context: Context): String {
        val file = File(LinuxRuntime.rootDir(context), "opt/droiddeck-iso/name")
        return if (file.isFile) file.readText().trim() else ""
    }

    fun install(context: Context, uri: Uri, onStage: (String) -> Unit): String? {
        val root = LinuxRuntime.rootDir(context)
        if (!root.isDirectory) return context.getString(R.string.deskpkg_runtime_missing)
        val size = isoSize(context, uri)
        val needed = maxOf(size * 4, 6_000_000_000L)
        if (root.usableSpace < needed) {
            return context.getString(R.string.desktop_iso_no_space, (needed / 1_000_000_000 + 1).toInt())
        }
        val iso = File(root, INCOMING)
        val release = RuntimeInstallService.holdForPackage(context, context.getString(R.string.desktop_iso_installing))
        try {
            val copying = context.getString(R.string.desktop_iso_copying)
            onStage(copying)
            val input = context.contentResolver.openInputStream(uri) ?: return context.getString(R.string.desktop_iso_unreadable)
            input.use { from ->
                iso.outputStream().use { to ->
                    val buffer = ByteArray(1024 * 1024)
                    var copied = 0L
                    var shown = -1
                    while (true) {
                        val count = from.read(buffer)
                        if (count < 0) break
                        to.write(buffer, 0, count)
                        copied += count
                        val percent = if (size > 0) (copied * 100 / size).toInt() else -1
                        if (percent != shown) {
                            shown = percent
                            if (percent >= 0) onStage("$copying $percent %")
                        }
                    }
                }
            }
            var problem: String? = null
            val status = GuestCommand.run(context, listOf("/bin/bash", SCRIPT, "install", "/$INCOMING"), logName = "desktop-iso") { line ->
                if (line.startsWith("== STEP ")) {
                    val text = stepText(context, line.removePrefix("== STEP ").trim())
                    if (text != null) onStage(text)
                }
                if (line.startsWith("== FAIL ")) problem = problemText(context, line.removePrefix("== FAIL ").trim())
            }
            if (problem != null) return problem
            if (status != 0 || !installed(context)) return context.getString(R.string.deskpkg_install_failed)
            return null
        } catch (e: Exception) {
            Log.e(TAG, "install from .iso failed", e)
            return e.message ?: context.getString(R.string.deskpkg_install_failed)
        } finally {
            iso.delete()
            release()
        }
    }

    fun remove(context: Context): String? {
        val status = GuestCommand.run(context, listOf("/bin/bash", SCRIPT, "remove"), logName = "desktop-iso") { }
        return if (status == 0 && !installed(context)) null else context.getString(R.string.deskpkg_install_failed)
    }

    private fun isoSize(context: Context, uri: Uri): Long {
        val cursor = context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null) ?: return -1L
        cursor.use {
            if (it.moveToFirst() && !it.isNull(0)) return it.getLong(0)
        }
        return -1L
    }

    private fun stepText(context: Context, code: String): String? = when (code) {
        "read" -> context.getString(R.string.desktop_iso_reading)
        "extract" -> context.getString(R.string.desktop_iso_extracting)
        "check" -> context.getString(R.string.desktop_iso_checking)
        "bootstrap" -> context.getString(R.string.desktop_iso_bootstrapping)
        "desktop" -> context.getString(R.string.desktop_iso_desktop_installing)
        "fex" -> context.getString(R.string.desktop_iso_fex_installing)
        else -> null
    }

    private fun problemText(context: Context, code: String): String = when (code) {
        "not-iso" -> context.getString(R.string.desktop_iso_not_iso)
        "no-system" -> context.getString(R.string.desktop_iso_no_system)
        "unsupported" -> context.getString(R.string.desktop_iso_unsupported)
        "not-arm64" -> context.getString(R.string.desktop_iso_not_arm64)
        "no-wayland" -> context.getString(R.string.desktop_iso_no_wayland)
        "bootstrap" -> context.getString(R.string.desktop_iso_bootstrap_failed)
        "desktop" -> context.getString(R.string.desktop_iso_desktop_failed)
        "fex" -> context.getString(R.string.desktop_iso_fex_failed)
        "x86-installer" -> context.getString(R.string.desktop_iso_x86_installer)
        else -> context.getString(R.string.deskpkg_install_failed)
    }
}
