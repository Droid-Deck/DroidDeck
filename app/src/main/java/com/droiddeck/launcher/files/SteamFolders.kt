package com.droiddeck.launcher.files

import java.io.File

/** Steam names a game's prefix and shader cache after its number, so the folder's game is looked up in Steam's own records. */
internal object SteamFolders {
    private val NAMED = setOf("compatdata", "shadercache", "content")

    fun names(dir: File): Map<String, String> {
        if (dir.name !in NAMED) return emptyMap()
        val library = generateSequence(dir.parentFile) { it.parentFile }.take(2).firstOrNull { it.name == "steamapps" } ?: return emptyMap()
        return library.listFiles { file -> file.name.startsWith("appmanifest_") && file.name.endsWith(".acf") }.orEmpty().mapNotNull { file ->
            runCatching { file.useLines { lines -> lines.firstNotNullOfOrNull(::name) } }.getOrNull()
                ?.let { file.name.removePrefix("appmanifest_").removeSuffix(".acf") to it }
        }.toMap()
    }

    /** The value of a manifest line that reads `"name" "Some game"`. */
    private fun name(line: String): String? = line.split('"').takeIf { it.size >= 5 && it[1] == "name" }?.let { it.subList(3, it.size - 1).joinToString("\"").replace("\\", "") }
}
