package com.droiddeck.launcher.runtime

import android.content.Context
import android.system.Os
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.SteamLiveShortcuts
import org.json.JSONObject
import java.io.File
import java.util.zip.CRC32

// Each Linux recomp (a script app or an AppImage) is also a non-Steam game: a native shortcut, without a
// compatibility tool, to a small `play` script beside the install. Windows recomps are added games, so Steam
// already has them; Android apps cannot be Steam shortcuts.
object RecompShortcuts {
    private const val TAG = "RecompShortcuts"
    const val SOURCE = "recomp"
    private const val PLAY = "play"
    private const val COVER = "cover"
    private const val ICON = "icon.png"

    class Shortcut(
        val id: String, val name: String, val appKey: String, val exe: String, val dir: String, val appId: Long,
        val cover: File?, val icon: File?, val host: File,
    ) {
        val gameId: Long get() = (appId shl 32) or 0x02000000L
    }

    // Steam's own ID for a non-Steam shortcut: a CRC32 of the quoted program and the name, with the top bit set.
    fun appId(exe: String, name: String): Long = CRC32().apply { update("\"$exe\"$name".toByteArray()) }.value or 0x80000000L

    private fun guestDir(inst: RecompInstaller.Installed): String? = when {
        inst.appKey.startsWith("script:") -> "${UserApps.GUEST_DIR}/${inst.dir.name}"
        inst.appKey.startsWith("appimage:") -> "${AppImageManager.GUEST_DIR}/${inst.dir.name}"
        else -> null
    }

    internal fun playScript(inst: RecompInstaller.Installed, guest: String): String {
        val launcher = if (inst.appKey.startsWith("appimage:")) AppImageManager.LAUNCHER else UserApps.SCRIPT_LAUNCHER
        return "#!/bin/sh\nexec $launcher '$guest' \"\$@\"\n"
    }

    private fun writePlay(inst: RecompInstaller.Installed, guest: String): File? = runCatching {
        File(inst.dir, PLAY).also { f ->
            val text = playScript(inst, guest)
            if (FileUtils.readString(f) != text) FileUtils.writeString(f, text)
            runCatching { Os.chmod(f.path, 0b111_101_101) }
            f.setExecutable(true, false)
        }
    }.onFailure { Log.w(TAG, "play ${inst.dir}: $it") }.getOrNull()

    // Writes the play script and saves the catalog's art beside the install, for Steam's library and the Library tab.
    fun prepare(entry: RecompCatalog.Entry, inst: RecompInstaller.Installed) {
        val guest = guestDir(inst) ?: return
        writePlay(inst, guest)
        fun save(url: String?, name: String) {
            if (url.isNullOrEmpty() || File(inst.dir, name).isFile) return
            val tmp = File(inst.dir, "$name.part")
            if (runCatching { Downloader.downloadFile(url, tmp, false) { } }.getOrDefault(false)) tmp.renameTo(File(inst.dir, name)) else tmp.delete()
        }
        save(entry.cover, COVER + "." + (entry.cover?.substringAfterLast('.')?.substringBefore('?')?.lowercase()?.takeIf { it in setOf("png", "jpg", "jpeg", "webp") } ?: "jpg"))
        if (!File(inst.dir, ICON).isFile) save(entry.art, ICON)
    }

    fun all(context: Context): List<Shortcut> = RecompInstaller.installed(context).values.mapNotNull { inst ->
        val guest = guestDir(inst) ?: return@mapNotNull null
        val play = File(inst.dir, PLAY).takeIf { it.isFile } ?: writePlay(inst, guest) ?: return@mapNotNull null
        val name = FileUtils.readString(File(inst.dir, "name"))?.trim()?.takeIf { it.isNotEmpty() } ?: inst.id
        val exe = "$guest/${play.name}"
        Shortcut(inst.id, name, inst.appKey, exe, guest, appId(exe, name),
            inst.dir.listFiles()?.firstOrNull { it.name.startsWith("$COVER.") && it.isFile }, File(inst.dir, ICON).takeIf { it.isFile }, inst.dir)
    }

    // Entries for the session's shortcut listing (droiddeck-steam-shortcuts): native, so no compatibility tool.
    fun listing(context: Context): List<JSONObject> = runCatching { all(context) }.getOrDefault(emptyList()).map { s ->
        JSONObject().put("name", s.name).put("exe", s.exe).put("folder", s.dir).put("dir", s.dir).put("appid", s.appId)
            .put("seen", 0).put("native", true).also { o ->
                val art = JSONObject()
                s.cover?.let { art.put("p", it.absolutePath) }
                s.icon?.let { art.put("icon", it.absolutePath) }
                if (art.length() > 0) o.put("art", art)
            }
    }

    fun library(context: Context, lastPlayed: (appId: Long, gameId: Long) -> Long = { _, _ -> 0L }): List<Library.SteamGame> =
        runCatching { all(context) }.getOrDefault(emptyList()).map { s ->
            Library.SteamGame(
                s.appId.toInt(), s.name, s.cover ?: s.icon, SOURCE, s.gameId, lastPlayed = lastPlayed(s.appId, s.gameId), icon = s.icon,
                source = SOURCE, storeId = s.appKey, installedAt = s.host.lastModified(),
            )
        }

    // Adds the shortcut to a running Steam client now; the listing covers the next session either way.
    fun addLive(context: Context, id: String) {
        all(context).firstOrNull { it.id == id }?.let { s -> SteamLiveShortcuts.ensure(context, s.name, s.exe, s.dir, compat = false, appId = s.appId) }
    }

    fun removeLive(context: Context, appId: Long) = runCatching { SteamLiveShortcuts.remove(context, appId) }
}
