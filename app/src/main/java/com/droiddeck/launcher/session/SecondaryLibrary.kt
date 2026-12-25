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
        "1628350" to "SteamLinuxRuntime_sniper",
        "3127680" to "FEX-Emu",
    )

    private val laterRuntimes = linkedMapOf(
        "4183110" to "SteamLinuxRuntime_4",
        "1391110" to "SteamLinuxRuntime_soldier",
        "1070560" to "SteamLinuxRuntime",
        "1826330" to "Proton EasyAntiCheat Runtime",
        "1161040" to "Proton BattlEye Runtime",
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

    fun binds(
        files: File, library: File, guests: List<String> = CARD_GUESTS, content: File = library, problem: (String) -> Unit = {},
    ): List<String> {
        val private = privateRoot(files, library)
        val apps = File(library, "steamapps")
        val tools = bootstrapTools + installedTools(apps)
        val overrides = ArrayList<Pair<File, String>>()
        for (name in listOf("compatdata", "shadercache")) {
            val target = File(private, "steamapps/$name")
            migrate(File(apps, name), target)
            overrides.add(target to "steamapps/$name")
        }
        overrides.addAll(staged(library, private, tools, problem))
        return guests.flatMap { guest -> listOf("${content.path}:$guest") + at(guest, overrides) }
    }

    fun runtimeBinds(
        files: File, library: File, guests: List<String>, room: Int = Int.MAX_VALUE, bound: Collection<String> = emptyList(),
        problem: (String) -> Unit = {},
    ): List<String> {
        val apps = File(library, "steamapps")
        val private = privateRoot(files, library)
        fun owned(runtime: List<List<String>>) = runtime.any { ownsData(File(private, it.first())) }
        fun missing(paths: List<String>) =
            guests.flatMap { at(it, paths.map { path -> File(private, paths.first()) to path }) }.filterNot { it in bound }
        val runtimes = laterRuntimes.map { (id, dir) -> id to stagedPaths(id, dir) }
            .filter { (id, runtime) -> !File(apps, "appmanifest_$id.acf").exists() || owned(runtime) }
            .map { (_, runtime) -> runtime.filter { missing(it).isNotEmpty() } }
        val (kept, unused) = runtimes.partition(::owned)
        val needed = runtimes.flatten().sumOf { missing(it).size }
        if (needed > room && unused.isNotEmpty()) problem("$needed binds needed, $room left; ${unused.size} runtimes stay on the card")
        val overrides = (if (needed > room) kept else runtimes).flatten().flatMap { paths ->
            try {
                stage(library, private, paths, problem)
            } catch (e: Exception) {
                problem("${File(private, paths.first())} could not be prepared: $e")
                emptyList()
            }
        }
        return guests.flatMap { at(it, overrides) }.filterNot { it in bound }
    }

    private fun at(guest: String, overrides: List<Pair<File, String>>) =
        overrides.map { (host, relative) -> "${host.path}:$guest/$relative" }

    private fun installedTools(apps: File): Map<String, String> {
        val tools = LinkedHashMap<String, String>()
        apps.listFiles()?.filter { it.name.matches(Regex("appmanifest_\\d+\\.acf")) }?.forEach { manifest ->
            val text = manifest.readText()
            val id = Regex("\"appid\"\\s+\"(\\d+)\"").find(text)?.groupValues?.get(1)
            val dir = Regex("\"installdir\"\\s+\"([^\"]+)\"").find(text)?.groupValues?.get(1)
            if (id != null && dir != null && File(dir).name == dir &&
                (dir.startsWith("Proton ") || dir.startsWith("SteamLinuxRuntime") || id in bootstrapTools)) tools[id] = dir
        }
        return tools
    }

    private fun stagedPaths(id: String, dir: String) =
        listOf("steamapps/common/$dir", "steamapps/downloading/$id").map { listOf(it, it.lowercase(Locale.ROOT)).distinct() }

    private fun staged(library: File, private: File, tools: Map<String, String>, problem: (String) -> Unit): List<Pair<File, String>> =
        tools.flatMap { (id, dir) -> stagedPaths(id, dir) }.flatMap { stage(library, private, it, problem) }

    private fun stage(library: File, private: File, paths: List<String>, problem: (String) -> Unit): List<Pair<File, String>> {
        val target = File(private, paths.first())
        try {
            migrate(File(library, paths.first()), target)
        } catch (e: Exception) {
            if (!target.isDirectory || !ownsData(target)) throw e
            problem("$target could not be prepared: $e")
        }
        target.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }
            .onFail { folder, error -> problem("$folder could not be read: $error") }
            .filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
            .forEach { it.setExecutable(true, true) }
        return paths.map { target to it }
    }

    private fun marker(target: File) = File(target.parentFile, ".${target.name}.migrated")

    private fun ownsData(target: File) =
        marker(target).isFile || (target.isDirectory && target.list()?.isEmpty() != true)

    @Synchronized private fun migrate(source: File, target: File) {
        val migrated = marker(target)
        val offered = source.isDirectory && source.list()?.isEmpty() != true
        if (target.isDirectory) {
            if (migrated.isFile) return
            if (target.list()?.isEmpty() != true) return migrated.writeText(source.canonicalPath)
            if (!offered) return
            check(target.delete()) { "cannot replace $target" }
        }
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs()) { "cannot create ${target.parent}" }
        if (!offered || migrated.isFile) {
            check(target.mkdirs()) { "cannot create $target" }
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
