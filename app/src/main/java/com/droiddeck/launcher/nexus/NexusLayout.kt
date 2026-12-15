package com.droiddeck.launcher.nexus

/** Where the files of a mod archive go in the game folder, by the conventions each family of games' mod managers follow. */
object NexusLayout {
    /** Bethesda games load loose files and plugins from Data, and keep the active plugin list in Plugins.txt. */
    class Bethesda(val pluginsDir: String?, val starred: Boolean)

    private val BETHESDA = mapOf(
        "skyrimspecialedition" to Bethesda("Skyrim Special Edition", true),
        "skyrim" to Bethesda("Skyrim", false),
        "fallout4" to Bethesda("Fallout4", true),
        "starfield" to Bethesda("Starfield", true),
        "newvegas" to Bethesda("FalloutNV", false),
        "fallout3" to Bethesda("Fallout3", false),
        "oblivion" to Bethesda("Oblivion", false),
        "morrowind" to Bethesda(null, false),
        "enderal" to Bethesda("Enderal", false),
        "enderalspecialedition" to Bethesda("Enderal Special Edition", true),
    )

    fun bethesda(domain: String): Bethesda? = BETHESDA[domain]

    // Folders and files that belong directly under Data, so an archive holding them is a Data folder's contents.
    private val DATA_ENTRIES = setOf(
        "meshes", "textures", "scripts", "sound", "music", "interface", "skse", "f4se", "sfse", "nvse", "fose", "obse", "mwse",
        "seq", "strings", "materials", "lodsettings", "grass", "shadersfx", "video", "calientetools", "netscriptframework",
        "dialogueviews", "facegen", "tools", "distantlod", "lsdata", "vis", "terrain", "trees", "source", "shaders", "programs",
    )
    private val PLUGIN = Regex(".*\\.(esp|esm|esl)", RegexOption.IGNORE_CASE)
    private val ROOT_FILE = Regex(".*\\.(exe|dll|asi)", RegexOption.IGNORE_CASE)
    private val ROOT_DIRS = setOf("data", "bepinex", "mods", "bin", "archive", "r6", "red4ext", "engine", "plugins", "reshade-shaders", "scripts")

    sealed class Plan {
        /** [files] maps each archive path to its path in the game folder. */
        data class Files(val files: Map<String, String>) : Plan() {
            fun plugins(): List<String> = files.values.filter { it.count { c -> c == '/' } == 1 && it.startsWith("Data/", true) && PLUGIN.matches(it) }
                .map { it.substringAfter('/') }
        }

        /** The archive asks its user to pick options (a FOMOD installer), which needs a choice DroidDeck cannot make for them. */
        object Choices : Plan()
    }

    fun plan(domain: String, paths: List<String>, archiveName: String): Plan {
        val all = paths.map { it.replace('\\', '/').trim('/') }.filter { it.isNotEmpty() && !it.endsWith("/") }
        val files = all.filterNot { p -> p.split('/').any { it.equals("__MACOSX", true) } || p.substringAfterLast('/').equals(".DS_Store", true) }
        if (files.any { it.split('/').any { part -> part.equals("fomod", true) } && it.endsWith("ModuleConfig.xml", true) }) return Plan.Choices
        if (domain == "stardewvalley") smapi(files, archiveName)?.let { return Plan.Files(it) }
        val (prefix, inner) = unwrap(files, bethesda(domain) != null)
        val bethesda = bethesda(domain)
        val placed = if (bethesda == null) inner else {
            val tops = inner.map { it.substringBefore('/') }.toSet()
            val atRoot = tops.any { it.equals("data", true) } || inner.any { '/' !in it && ROOT_FILE.matches(it) }
            if (atRoot) inner.map { p -> if (p.substringBefore('/').equals("data", true)) "Data/" + p.substringAfter('/') else p }
            else inner.map { "Data/$it" }
        }
        return Plan.Files(inner.indices.associate { prefix + inner[it] to placed[it] })
    }

    /** Takes off folders that only wrap the mod, like `ModName-1.2/`. Returns the removed prefix and the paths without it. */
    private fun unwrap(files: List<String>, bethesda: Boolean): Pair<String, List<String>> {
        var prefix = ""
        var inner = files
        while (inner.isNotEmpty() && inner.all { '/' in it }) {
            val top = inner.first().substringBefore('/')
            if (inner.any { it.substringBefore('/') != top }) break
            val lower = top.lowercase()
            if (lower in ROOT_DIRS || (bethesda && lower in DATA_ENTRIES)) break
            prefix += "$top/"
            inner = inner.map { it.substringAfter('/') }
        }
        return prefix to inner
    }

    /** SMAPI mods are folders with a manifest.json, each going in Mods under its own name. */
    private fun smapi(files: List<String>, archiveName: String): Map<String, String>? {
        val manifests = files.filter { it.substringAfterLast('/').equals("manifest.json", true) }
        if (manifests.isEmpty()) return null
        // A folder with a manifest inside another mod's folder is part of that mod (content packs bundled with it).
        val roots = manifests.map { it.substringBeforeLast('/', "") }.sortedBy { it.length }
            .fold(emptyList<String>()) { kept, dir -> if (kept.any { it.isEmpty() || dir.startsWith("$it/") }) kept else kept + dir }
        return files.mapNotNull { path ->
            val root = roots.firstOrNull { it.isEmpty() || path.startsWith("$it/") } ?: return@mapNotNull null
            val name = if (root.isEmpty()) archiveName.substringBeforeLast('.').substringBefore('-').trim().ifEmpty { "Mod" } else root.substringAfterLast('/')
            path to "Mods/$name/" + if (root.isEmpty()) path else path.removePrefix("$root/")
        }.toMap()
    }

    /** Plugins.txt with [plugins] active: an asterisk marks them on games that list inactive plugins too. */
    fun withPlugins(text: String, plugins: List<String>, starred: Boolean): String {
        val names = plugins.map { it.lowercase() }.toSet()
        val kept = text.lines().map { it.trimEnd('\r') }.filter { line -> line.isNotBlank() && line.trimStart('*').lowercase() !in names }
        val added = plugins.map { if (starred) "*$it" else it }
        return (kept + added).joinToString("\r\n", postfix = "\r\n")
    }

    fun withoutPlugins(text: String, plugins: List<String>): String {
        val names = plugins.map { it.lowercase() }.toSet()
        val kept = text.lines().map { it.trimEnd('\r') }.filter { line -> line.isNotBlank() && line.trimStart('*').lowercase() !in names }
        return if (kept.isEmpty()) "" else kept.joinToString("\r\n", postfix = "\r\n")
    }
}
