package com.droiddeck.launcher.nexus

/** Where the files of a mod archive go in the game folder, by the conventions each family of games' mod managers follow. */
object NexusLayout {
    /** Bethesda games load loose files and plugins from [data] (Morrowind calls it Data Files), and keep the active plugin list in Plugins.txt. */
    /**
     * [masters] are the plugins the game loads without a Plugins.txt entry; [ccc] names the file in the game folder that
     * lists the Creation Club plugins it loads the same way.
     */
    class Bethesda(
        val pluginsDir: String?, val starred: Boolean, val data: String = "Data", val masters: List<String> = emptyList(), val ccc: String? = null,
    )

    private val SKYRIM = listOf("Skyrim.esm", "Update.esm")
    private val SKYRIM_SE = SKYRIM + listOf("Dawnguard.esm", "HearthFires.esm", "Dragonborn.esm")

    private val BETHESDA = mapOf(
        "skyrimspecialedition" to Bethesda("Skyrim Special Edition", true, masters = SKYRIM_SE, ccc = "Skyrim.ccc"),
        "skyrim" to Bethesda("Skyrim", false, masters = SKYRIM),
        "fallout4" to Bethesda("Fallout4", true, ccc = "Fallout4.ccc", masters = listOf(
            "Fallout4.esm", "DLCRobot.esm", "DLCworkshop01.esm", "DLCCoast.esm", "DLCworkshop02.esm", "DLCworkshop03.esm", "DLCNukaWorld.esm",
            "DLCUltraHighResolution.esm",
        )),
        "starfield" to Bethesda("Starfield", true, ccc = "Starfield.ccc", masters = listOf(
            "Starfield.esm", "Constellation.esm", "OldMars.esm", "BlueprintShips-Starfield.esm", "SFBGS003.esm", "SFBGS004.esm", "SFBGS006.esm",
            "SFBGS007.esm", "SFBGS008.esm", "ShatteredSpace.esm",
        )),
        "newvegas" to Bethesda("FalloutNV", false, masters = listOf("FalloutNV.esm")),
        "fallout3" to Bethesda("Fallout3", false, masters = listOf("Fallout3.esm")),
        "oblivion" to Bethesda("Oblivion", false, masters = listOf("Oblivion.esm")),
        "morrowind" to Bethesda(null, false, "Data Files"),
        "enderal" to Bethesda("Enderal", false, masters = SKYRIM),
        "enderalspecialedition" to Bethesda("Enderal Special Edition", true, masters = SKYRIM_SE),
    )

    private class ModFolder(val dir: String, val manifests: Set<String>)

    private val MOD_FOLDERS = mapOf(
        "stardewvalley" to ModFolder("Mods", setOf("manifest.json")),
        "fieldsofmistria" to ModFolder("mods", setOf("manifest.toml", "manifest.json")),
    )

    fun bethesda(domain: String): Bethesda? = BETHESDA[domain]

    fun isPlugin(name: String) = PLUGIN.matches(name)

    /** The plugins [game] loads whether or not Plugins.txt lists them. */
    internal fun implicitPlugins(dir: java.io.File, game: Bethesda): List<String> {
        val ccc = game.ccc?.let { name -> dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(name, true) } }
        return game.masters + ccc?.let { runCatching { it.readLines(Charsets.ISO_8859_1) }.getOrNull() }.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }
    }

    // Folders and files that belong directly under Data, so an archive holding them is a Data folder's contents.
    private val DATA_ENTRIES = setOf(
        "meshes", "textures", "scripts", "sound", "music", "interface", "skse", "f4se", "sfse", "nvse", "fose", "obse", "mwse",
        "seq", "strings", "materials", "lodsettings", "grass", "shadersfx", "video", "calientetools", "netscriptframework",
        "dialogueviews", "facegen", "tools", "distantlod", "lsdata", "vis", "terrain", "trees", "source", "shaders", "programs",
    )
    private val PLUGIN = Regex(".*\\.(esp|esm|esl)", RegexOption.IGNORE_CASE)
    private val DATA_FILE = Regex(".*\\.(esp|esm|esl|bsa|ba2)", RegexOption.IGNORE_CASE)
    private val ROOT_FILE = Regex(".*\\.(exe|dll|asi)", RegexOption.IGNORE_CASE)
    private val ROOT_DIRS = setOf("data", "bepinex", "mods", "bin", "archive", "r6", "red4ext", "engine", "plugins", "reshade-shaders", "scripts")

    sealed class Plan {
        /** [files] maps each archive path to its path in the game folder. */
        data class Files(val files: Map<String, String>) : Plan() {
            fun plugins(data: String = "Data"): List<String> = files.values.filter { it.count { c -> c == '/' } == 1 && it.startsWith("$data/", true) && PLUGIN.matches(it) }
                .map { it.substringAfter('/') }
        }

        /** The archive asks its user to pick options (a FOMOD installer), which needs a choice DroidDeck cannot make for them. */
        object Choices : Plan()
    }

    fun plan(domain: String, paths: List<String>, archiveName: String): Plan {
        val all = paths.map { it.replace('\\', '/').trim('/') }.filter { it.isNotEmpty() && !it.endsWith("/") }
        val files = all.filterNot { p -> p.split('/').any { it.equals("__MACOSX", true) } || p.substringAfterLast('/').equals(".DS_Store", true) }
        if (files.any { it.split('/').any { part -> part.equals("fomod", true) } && it.endsWith("ModuleConfig.xml", true) }) return Plan.Choices
        MOD_FOLDERS[domain]?.let { foldered(files, archiveName, it) }?.let { return Plan.Files(it) }
        val (prefix, inner) = unwrap(files, bethesda(domain) != null)
        val bethesda = bethesda(domain)
        val placed = if (bethesda == null) inner else {
            val tops = inner.map { it.substringBefore('/') }.toSet()
            val data = bethesda.data
            val atRoot = tops.any { it.equals("data", true) || it.equals(data, true) } || inner.any { '/' !in it && ROOT_FILE.matches(it) }
            // An archive laid out from the game folder (a script extender's loader beside its Data files) can still carry
            // loose plugins or data folders, which the game reads only from Data.
            if (atRoot) inner.map { p ->
                val top = p.substringBefore('/')
                when {
                    top.equals("data", true) || top.equals(data, true) -> "$data/" + p.substringAfter('/')
                    '/' in p && top.lowercase() in DATA_ENTRIES -> "$data/$p"
                    '/' !in p && DATA_FILE.matches(p) -> "$data/$p"
                    else -> p
                }
            }
            else inner.map { "$data/$it" }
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
    private fun foldered(files: List<String>, archiveName: String, layout: ModFolder): Map<String, String>? {
        val manifests = files.filter { it.substringAfterLast('/').lowercase() in layout.manifests }
        if (manifests.isEmpty()) return null
        // A folder with a manifest inside another mod's folder is part of that mod (content packs bundled with it).
        val roots = manifests.map { it.substringBeforeLast('/', "") }.distinct().sortedBy { it.length }
            .fold(emptyList<String>()) { kept, dir -> if (kept.any { it.isEmpty() || dir.startsWith("$it/") }) kept else kept + dir }
        val shared = roots.groupingBy { it.substringAfterLast('/').lowercase() }.eachCount().filterValues { it > 1 }.keys
        return files.mapNotNull { path ->
            val root = roots.firstOrNull { it.isEmpty() || path.startsWith("$it/") } ?: return@mapNotNull null
            val last = root.substringAfterLast('/')
            val name = when {
                root.isEmpty() -> archiveName.substringBeforeLast('.').substringBefore('-').trim().ifEmpty { "Mod" }
                last.lowercase() in shared -> root.replace('/', '-')
                else -> last
            }
            path to "${layout.dir}/$name/" + if (root.isEmpty()) path else path.removePrefix("$root/")
        }.toMap()
    }

    private fun lines(text: String) = text.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }

    /**
     * Whether Plugins.txt lists [plugin] as active. Games with [starred] lists mark active plugins with an asterisk and
     * keep inactive ones listed; the others list only active plugins.
     */
    internal fun pluginState(text: String, plugin: String, starred: Boolean): NexusLedger.Before {
        val line = lines(text).firstOrNull { it.trimStart('*').equals(plugin, true) } ?: return NexusLedger.Before.ABSENT
        return if (!starred || line.startsWith("*")) NexusLedger.Before.ACTIVE else NexusLedger.Before.INACTIVE
    }

    /** Plugins.txt with [plugin] in [state]. A plugin already listed keeps its place in the load order. */
    internal fun withPluginState(text: String, plugin: String, state: NexusLedger.Before, starred: Boolean): String {
        val line = when (state) {
            NexusLedger.Before.ACTIVE -> if (starred) "*$plugin" else plugin
            NexusLedger.Before.INACTIVE -> if (starred) plugin else null
            else -> null
        }
        val all = lines(text)
        val at = all.indexOfFirst { it.trimStart('*').equals(plugin, true) }
        val out = all.filterIndexed { i, l -> i == at || !l.trimStart('*').equals(plugin, true) }.toMutableList()
        when {
            at >= 0 && line != null -> out[out.indexOfFirst { it.trimStart('*').equals(plugin, true) }] = line
            at >= 0 -> out.removeAt(out.indexOfFirst { it.trimStart('*').equals(plugin, true) })
            line != null -> out += line
        }
        return if (out.isEmpty()) "" else out.joinToString("\r\n", postfix = "\r\n")
    }
}
