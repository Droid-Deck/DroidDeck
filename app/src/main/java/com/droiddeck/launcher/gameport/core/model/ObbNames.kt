package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/ObbNames.kt

/**
 * Where the files a depot publishes go on the device (`Android/obb/<package>`), and how a depot's paths are read. What each expansion file is then called is decided by
 * one rule shared with the hook, `com.droiddeck.launcher.gameport.hook.ObbRule`, from the engine of the installed APK, the plan of the depot, the folder and the version codes (see
 * [com.droiddeck.launcher.gameport.core.install.ExpansionFiles]).
 *
 * A game installed under a name of GamePort's own ([RenamedPackages]) has files a depot names after the package the game's APK declares: the functions here take that
 * other name ([original]) so both are recognised.
 */
object ObbNames {
    /** The parts an expansion file can play. */
    private const val ROLES = "main|patch|overflow\\d+"

    /** The names a game's own folder and expansion files may carry: the one it is installed under, and the one its APK declares when they differ. */
    private fun namesOf(packageName: String, original: String?): List<String> =
        if (original == null || original == packageName) listOf(packageName) else listOf(packageName, original)

    private fun expansion(names: List<String>) = Regex("^($ROLES)\\.(\\d+)\\.(${names.joinToString("|") { Regex.escape(it) }})\\.obb$")

    /** True when one of [names] is an expansion file named after a version code (`main.<code>.<package>.obb` and its kind): the ones that the raised version of a patched game can leave unfound. */
    fun hasVersioned(names: Collection<String>, packageName: String): Boolean {
        val pattern = expansion(listOf(packageName))
        return names.any { pattern.matches(it) }
    }

    /**
     * True when the depot itself puts [relativePath] in an obb folder (`obb/…`, `Android/obb/…`, or under the package's own folder). A depot
     * that has such a folder says what belongs there: the rest of it (the unpacked APK, the debug files of the build) is not for the device.
     */
    fun inObbFolder(relativePath: String, packageName: String, original: String? = null): Boolean {
        val segments = relativePath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.size < 2) return false
        return namesOf(packageName, original).any { it in segments.dropLast(1) } ||
            (segments.size > 2 && segments[0].equals("Android", ignoreCase = true) && segments[1].equals("obb", ignoreCase = true)) ||
            segments[0].equals("obb", ignoreCase = true)
    }

    /**
     * Of the [paths] of a depot or of a download, the ones that go to the device and what each is called there. A depot with an obb folder says what goes to the device:
     * that folder, and the expansion files wherever they are; without one, everything [placement] keeps.
     */
    fun selectPlaced(paths: List<String>, packageName: String, original: String? = null): List<Pair<String, String>> {
        val all = paths.mapNotNull { path -> placement(path, packageName, original)?.let { path to it } }
        val inFolder = all.filter { (path, _) -> inObbFolder(path, packageName, original) }.map { it.first }.toSet()
        return if (inFolder.isEmpty()) all else all.filter { (path, _) -> path in inFolder || path.endsWith(".obb", ignoreCase = true) }
    }

    /**
     * Where a file of a downloaded game goes under `Android/obb/<package>`, as a path relative to that folder, or null when it does
     * not belong there (an APK, or what the downloader keeps for itself). A game that has data too large for its APK expects it
     * there, under the name it was published with (`main_assets_all.bundle`, for one); an expansion file (`.obb`) goes at the top.
     * The depot may spell the way to the folder out (`Android/obb/<package>/…`, `obb/…`), which is not repeated.
     */
    fun placement(relativePath: String, packageName: String, original: String? = null): String? {
        val segments = relativePath.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.any { it.startsWith(".") }) return null
        val name = segments.last()
        if (name.endsWith(".apk", ignoreCase = true)) return null
        if (name.endsWith(".obb", ignoreCase = true)) return name
        val names = namesOf(packageName, original)
        val own = segments.indexOfFirst { it in names }
        val inside = when {
            own >= 0 -> segments.drop(own + 1)
            segments.size > 1 && segments[0].equals("Android", ignoreCase = true) && segments[1].equals("obb", ignoreCase = true) -> segments.drop(2)
            segments[0].equals("obb", ignoreCase = true) -> segments.drop(1)
            else -> segments
        }
        return inside.takeIf { it.isNotEmpty() }?.joinToString("/")
    }
}
