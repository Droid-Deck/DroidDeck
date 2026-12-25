package com.droiddeck.launcher.session

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

object SecondaryLibrary {
    private val bootstrapTools = linkedMapOf(
        "4185400" to "SteamLinuxRuntime_4-arm64",
        "4427310" to "Proton Experimental (ARM64)",
        "4628740" to "Proton 11.0 (ARM64)",
        "4183110" to "SteamLinuxRuntime_4",
        "1628350" to "SteamLinuxRuntime_sniper",
        "1391110" to "SteamLinuxRuntime_soldier",
        "1070560" to "SteamLinuxRuntime",
        "1826330" to "Proton EasyAntiCheat Runtime",
        "1161040" to "Proton BattlEye Runtime",
        "3127680" to "FEX-Emu",
    )

    fun contentPath(library: File, refused: (String) -> Unit = {}): File {
        val path = library.absolutePath
        if (!path.startsWith("/storage/")) return library
        val candidate = File("/mnt/media_rw/" + path.removePrefix("/storage/"))
        return verifiedAlias(library, candidate, refused)
    }

    internal fun verifiedAlias(
        library: File,
        candidate: File,
        refused: (String) -> Unit = {},
        readableAndWritable: (File) -> Boolean = { it.canRead() && it.canWrite() },
    ): File {
        if (!candidate.isDirectory) return library.also { refused("$candidate is not a folder the app can open") }
        if (!readableAndWritable(candidate)) return library.also { refused("$candidate is not readable and writable") }
        var probe: File? = null
        return try {
            val created = File.createTempFile(".droiddeck-path-", ".probe", candidate)
            probe = created
            val token = UUID.randomUUID().toString()
            created.writeText(token)
            val visible = File(library, created.name)
            when {
                !visible.isFile || visible.readText() != token ->
                    library.also { refused("a file written to $candidate is not the same file in $library") }
                !visible.delete() || created.exists() ->
                    library.also { refused("a file removed from $library is still in $candidate") }
                else -> candidate
            }
        } catch (e: Exception) {
            refused("checking $candidate failed: ${e.javaClass.simpleName}: ${e.message}")
            library
        } finally {
            probe?.delete()
        }
    }

    fun privateRoot(files: File, library: File): File {
        val own = privateDir(files, library.canonicalPath)
        if (own.exists()) return own
        val raw = UsbLink.rawPath(library.absolutePath)
        val alias = if (raw != library.absolutePath) raw else UsbLink.storagePath(library.absolutePath)
        if (alias == library.absolutePath) return own
        return privateDir(files, runCatching { File(alias).canonicalPath }.getOrDefault(alias)).takeIf { it.exists() } ?: own
    }

    private fun privateDir(files: File, path: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return File(files, "steam-libraries/$digest")
    }

    val CARD_GUESTS = listOf("/mnt/droiddeck-sd", "/mnt/bannerlator-sd")

    fun binds(files: File, library: File, guests: List<String> = CARD_GUESTS, content: File = library): List<String> {
        val private = privateRoot(files, library)
        val apps = File(library, "steamapps")
        val tools = LinkedHashMap(bootstrapTools)
        apps.listFiles()?.filter { it.name.matches(Regex("appmanifest_\\d+\\.acf")) }?.forEach { manifest ->
            val text = manifest.readText()
            val id = Regex("\"appid\"\\s+\"(\\d+)\"").find(text)?.groupValues?.get(1)
            val dir = Regex("\"installdir\"\\s+\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            if (id != null && dir != null && File(dir).name == dir &&
                (dir.startsWith("Proton ") || dir.startsWith("SteamLinuxRuntime") || id in bootstrapTools)) tools[id] = dir
        }
        val overrides = ArrayList<Pair<File, String>>()
        for (name in listOf("compatdata", "shadercache")) {
            val target = File(private, "steamapps/$name")
            migrate(File(apps, name), target)
            overrides.add(target to "steamapps/$name")
        }
        for ((id, dir) in tools) {
            for (relative in listOf("steamapps/common/$dir", "steamapps/downloading/$id")) {
                val target = File(private, relative)
                migrate(File(library, relative), target)
                target.walkTopDown().filter { it.isFile }.forEach { it.setExecutable(true, true) }
                overrides.add(target to relative)
                val lower = relative.lowercase(Locale.ROOT)
                if (lower != relative) overrides.add(target to lower)
            }
        }
        return guests.flatMap { guest ->
            listOf("${content.path}:$guest") + overrides.map { (host, relative) -> "${host.path}:$guest/$relative" }
        }
    }

    private fun migrate(source: File, target: File) {
        val migrated = File(target.parentFile, ".${target.name}.migrated")
        if (target.isDirectory) {
            if (!migrated.isFile) migrated.writeText(source.canonicalPath)
            return
        }
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "cannot create ${target.parent}" }
        if (!source.isDirectory || migrated.isFile) {
            check(target.mkdirs()) { "cannot create $target" }
            if (!migrated.isFile) migrated.writeText(source.canonicalPath)
            return
        }
        val stage = File(target.parentFile, "${target.name}.migrating")
        check(!stage.exists() || stage.deleteRecursively()) { "cannot clear $stage" }
        check(stage.mkdirs()) { "cannot create $stage" }
        try {
            Files.walk(source.toPath()).use { paths ->
                paths.forEach { path ->
                    val destination = stage.toPath().resolve(source.toPath().relativize(path))
                    if (Files.isDirectory(path, NOFOLLOW_LINKS)) Files.createDirectories(destination)
                    else Files.copy(path, destination, NOFOLLOW_LINKS, COPY_ATTRIBUTES)
                }
            }
            check(stage.renameTo(target)) { "cannot finish migration to $target" }
            migrated.writeText(source.canonicalPath)
        } catch (e: Exception) {
            stage.deleteRecursively()
            throw e
        }
    }
}
