package com.droiddeck.launcher.session

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.frontend.AddedGames
import java.io.File

object GameStorage {
    class Option(val label: String, val path: String, val name: String = label)

    fun options(context: Context): List<Option> {
        val sm = context.getSystemService(StorageManager::class.java)
        val primary = context.getExternalFilesDir(null)?.absolutePath
        val primaryStorage = Environment.getExternalStorageDirectory()?.absolutePath
        return context.getExternalFilesDirs(null).orEmpty().filterNotNull().mapNotNull { dir ->
            if (primary != null && dir.absolutePath == primary) return@mapNotNull null
            if (!primaryStorage.isNullOrBlank() && dir.absolutePath.startsWith("$primaryStorage/")) return@mapNotNull null
            val volume = try { sm?.getStorageVolume(dir) } catch (e: Exception) { null }
            val name = volume?.getDescription(context)?.takeIf { it.isNotBlank() && !it.equals("android", true) } ?: context.getString(R.string.gstore_sd_card)
            Option(context.getString(R.string.gstore_volume_free, name, free(dir)), File(dir, "steam").absolutePath, name)
        }
    }

    fun free(dir: File): String = try {
        FileUtils.sizeToString(StatFs(dir.path).availableBytes)
    } catch (e: Exception) {
        "?"
    }

    fun prepare(context: Context, path: String): String? {
        val root = File(path)
        val steamapps = File(root, "steamapps")
        if (!steamapps.isDirectory && !steamapps.mkdirs()) return context.getString(R.string.gstore_cannot_create, path)
        val probe = File(steamapps, ".writable")
        return try {
            if (!probe.createNewFile() && !probe.isFile) context.getString(R.string.gstore_cannot_write, path) else { probe.delete(); null }
        } catch (e: Exception) {
            context.getString(R.string.gstore_cannot_write_detail, path, e.message)
        }
    }

    fun isFat32(path: String): Boolean = runCatching { isFat32(path, File("/proc/mounts").readText()) }.getOrDefault(false)

    /** Android mounts FAT32 as vfat and exFAT as exfat; /storage is a FUSE view, so the lookup uses the raw mount. */
    internal fun isFat32(path: String, mounts: String): Boolean {
        val raw = UsbLink.rawPath(path)
        return mounts.lineSequence().map { it.split(' ') }
            .filter { it.size >= 3 }
            .filter { val point = it[1].replace("\\040", " "); raw == point || raw.startsWith("${point.trimEnd('/')}/") }
            .maxByOrNull { it[1].length }?.get(2) == "vfat"
    }

    fun effective(context: Context): Option? {
        val pref = SessionPrefs.gameStorage(context)
        return when {
            pref == SessionPrefs.GAME_STORAGE_OFF -> null
            pref.isEmpty() -> automatic(options(context), SteamLibraries.list(context).map { it.host })?.let { Option(it.name, it.path) }
            else -> reachable(pref).let { path -> Option(SessionPrefs.gameStorageLabel(context), path).takeIf { attached(File(path)) } }
        }
    }

    internal fun automatic(options: List<Option>, added: List<File>): Option? {
        if (added.isEmpty()) return options.firstOrNull()
        val libraries = added.map(SteamLibraries::canonical)
        return options.firstOrNull { option ->
            val path = File(option.path)
            val host = SteamLibraries.canonical(path)
            libraries.none { SteamLibraries.overlaps(it, host) } ||
                listOf(path, File(path, X64_CARD_DIR)).any { SteamLibraries.gameCount(it) > 0 }
        }
    }

    fun disconnected(context: Context): Boolean {
        val pref = SessionPrefs.gameStorage(context)
        return pref.isNotEmpty() && pref != SessionPrefs.GAME_STORAGE_OFF && !attached(File(reachable(pref)))
    }

    internal fun reachable(path: String, usable: (File) -> Boolean = { it.isDirectory && it.canWrite() }): String {
        val alias = UsbLink.storagePath(path)
        return if (alias != path && !usable(File(path)) && usable(File(alias))) alias else path
    }

    internal fun attached(
        path: File,
        stateOf: (File) -> String? = { runCatching { Environment.getExternalStorageState(it) }.getOrNull() },
    ): Boolean = attached(path, stateOf(File(UsbLink.storagePath(path.path))))

    internal fun attached(
        path: File,
        state: String?,
        externalStoragePath: Boolean = isExternalStoragePath(path),
    ): Boolean = when {
        state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY -> true
        path.isDirectory -> true
        externalStoragePath -> false
        state == Environment.MEDIA_UNKNOWN || state == null -> path.parentFile?.isDirectory == true
        else -> false
    }

    private fun isExternalStoragePath(path: File): Boolean {
        val absolute = path.absoluteFile.toPath().normalize()
        return listOf(File("/storage"), File("/mnt/media_rw")).any {
            absolute.startsWith(it.absoluteFile.toPath().normalize())
        }
    }

    const val X64_CARD_DIR = "x86-64"
    const val X64_CARD_GUEST = "/mnt/droiddeck-sd/$X64_CARD_DIR"

    fun x64CardLibrary(context: Context): File? = effective(context)?.let { File(it.path, X64_CARD_DIR) }

    class Library(val host: File, val guest: String, val label: String)

    fun gamesFolderLibraries(context: Context): List<Library> {
        if (SessionPrefs.gameStorage(context).isNotEmpty()) return emptyList()
        val card = effective(context)?.let { SteamLibraries.canonical(File(it.path)) }
        val added = SteamLibraries.list(context).map { SteamLibraries.canonical(it.host) }
        val sm = context.getSystemService(StorageManager::class.java)
        return AddedGames.roots(context).mapNotNull { root ->
            val host = SteamLibraries.canonical(root.host)
            if (!hasInstalledGames(root.host)) return@mapNotNull null
            if ('"' in root.guest || '\\' in root.guest || !root.host.isDirectory || !root.host.canWrite()) return@mapNotNull null
            if (card != null && (host == card || host.startsWith("$card/") || card.startsWith("$host/"))) return@mapNotNull null
            if (added.any { SteamLibraries.overlaps(it, host) }) return@mapNotNull null
            val volume = try { sm?.getStorageVolume(root.host)?.getDescription(context) } catch (e: Exception) { null }
            val name = root.host.name.ifEmpty { context.getString(R.string.gstore_folder) }
            val label = if (volume.isNullOrBlank()) name else context.getString(R.string.gstore_folder_on_volume, name, volume)
            Library(root.host, root.guest, label.replace('"', ' ').replace('\\', ' '))
        }
    }

    internal fun hasInstalledGames(root: File): Boolean =
        File(root, "steamapps").listFiles { f -> f.isFile && f.name.startsWith("appmanifest_") && f.name.endsWith(".acf") }?.isNotEmpty() == true

    fun labelFor(context: Context, path: String): String =
        options(context).firstOrNull { it.path == path }?.name
            ?: File(path).name.ifEmpty { context.getString(R.string.gstore_folder) }
}
