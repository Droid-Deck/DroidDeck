package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/ExpansionFiles.kt

import com.droiddeck.launcher.gameport.core.model.ObbNames
import com.droiddeck.launcher.gameport.hook.ObbRule
import java.io.File

/**
 * Puts what a game came with besides its APK where the game looks for it: `Android/obb/<package>`. A game that has expansion files
 * (`.obb`), or data too large for its APK, expects them there; once the install is done the download folder is deleted, so whatever is
 * not moved is lost.
 */
internal object ExpansionFiles {
    /**
     * Moves every file of [downloaded] that belongs next to the game into [target] (see [ObbNames.placement]), and returns the paths it
     * placed, relative to [target]. A game whose download holds only its APK has nothing to move and [target] is not even created.
     * [skipped] names a folder of [downloaded] that holds the patched APKs and is left alone. A file is moved when it can be, so one of
     * several gigabytes is not copied while its download is still on the disk; it is copied (to a `.part` file, renamed once complete) and removed when it cannot.
     * A file already under the same path is set aside and deleted only once the new one is in place with its full size. Nothing else is deleted here: the files an
     * update replaces go once the shared rule has verified every new file in place (see [placeAndName]).
     * One file that fails does not stop the others. Each file is made readable by all. What went wrong is added to [problems], one line each (the file and the
     * error), so a report can say why nothing was placed instead of saying there was nothing to place.
     */
    fun place(
        downloaded: File,
        target: File,
        packageName: String,
        skipped: String,
        problems: MutableList<String> = mutableListOf(),
        /** False for extra content added to a game: what it brings does not replace the game's own files (see [placeAndName]). */
        @Suppress("UNUSED_PARAMETER") replaceOlder: Boolean = true,
        /** The package the game's APK declares, when it is installed under another name: what the depot names its files after (see [ObbNames]). */
        original: String? = null,
    ): List<String> {
        val files = select(downloaded, packageName, skipped, original)
        if (files.isEmpty()) return emptyList()
        if (!target.mkdirs() && !target.isDirectory) problems += "the folder ${target.path} cannot be created (exists=${target.exists()}, parent writable=${target.parentFile?.canWrite()})"
        val placed = mutableListOf<String>()
        for ((file, relative) in files) {
            runCatching {
                val destination = File(target, relative).also { it.parentFile?.mkdirs() }
                val size = file.length()
                val aside = if (destination.exists()) File(destination.path + ObbRule.ASIDE).also { if (it.exists()) it.delete(); check(destination.renameTo(it)) { "the file in the way cannot be set aside" } } else null
                if (!file.renameTo(destination)) {
                    val part = File(destination.path + ".part")
                    file.copyTo(part, overwrite = true)
                    check(part.length() == size && part.renameTo(destination)) { "the copy did not complete" }
                    file.delete()
                }
                check(destination.length() == size) { "placed with ${destination.length()} bytes instead of $size" }
                // The new file is in place, whole: the one it replaces can go.
                aside?.delete()
                // A file that GamePort puts there is GamePort's, with a mode that keeps everyone else out; the game is not its owner, and
                // can only read it when it is open to all (Android treats the `.obb` apart, which is why those were never a problem).
                destination.setReadable(true, false)
            }.onSuccess { placed += relative }.onFailure { problems += "$relative (${file.length()} bytes): ${it.javaClass.simpleName}: ${it.message}" }
        }
        // The folders made on the way are open to the game too, not only the files in them.
        openToAll(target)
        return placed
    }

    /** The plan of the shared rule for a download: each file that goes to the device, under the path it is placed at, with its size. Read before the files move. */
    fun planOf(downloaded: File, packageName: String, skipped: String, original: String? = null): List<ObbRule.PlanFile> =
        select(downloaded, packageName, skipped, original).map { (file, placed) -> ObbRule.PlanFile(placed, file.length(), null) }

    /** What [placeAndName] did: the paths placed, the plan they make, and what the rule did after. */
    class Placement(val placed: List<String>, val plan: List<ObbRule.PlanFile>, val outcome: ObbRule.Outcome?)

    /**
     * Places the files of [downloaded] (see [place]), then names them with the shared rule ([rule], whose plan is the files just placed). The files just placed are known
     * by their size and their time (see [PlacedCheck]), so an older file of the same size is never taken for a new one. With [replaceOlder] the stale files of the same
     * parts go, once a second look finds every new file in place.
     */
    fun placeAndName(
        downloaded: File,
        target: File,
        packageName: String,
        skipped: String,
        rule: ObbRule.Input?,
        problems: MutableList<String> = mutableListOf(),
        replaceOlder: Boolean = true,
        original: String? = null,
    ): Placement {
        val plan = planOf(downloaded, packageName, skipped, original)
        val placed = place(downloaded, target, packageName, skipped, problems, replaceOlder, original)
        val placedPlan = plan.filter { it.name in placed }
        if (rule == null || placedPlan.isEmpty()) return Placement(placed, placedPlan, null)
        val times = placedPlan.associate { it.name to File(target, it.name).lastModified() }
        val outcome = applyRule(target, rule.copy().plan(placedPlan, "placement").cleanup(replaceOlder), PlacedCheck(target, times))
        return Placement(placed, placedPlan, outcome)
    }

    /**
     * Tells the files just placed from older ones: a plan file is the file whose size and last-modified time are those it had once placed (a rename keeps both). An older
     * file of the same size, under the name the new one must take, is then set aside instead of being taken for it.
     */
    class PlacedCheck(private val root: File, private val times: Map<String, Long>) : ObbRule.ContentCheck {
        override fun same(name: String, file: ObbRule.PlanFile): Boolean? {
            val time = times[file.name] ?: return null
            val found = File(root, name).takeIf { it.isFile } ?: return null
            return found.length() == file.size && found.lastModified() == time
        }
    }

    /** The files of [downloaded] that go to the device, each with the path it takes under the game's folder. */
    fun select(downloaded: File, packageName: String, skipped: String, original: String? = null): List<Pair<File, String>> {
        val files = downloaded.walkTopDown().onEnter { it.name != skipped }.filter { it.isFile }.associateBy { it.relativeTo(downloaded).invariantSeparatorsPath }
        return selectPaths(files.keys.toList(), packageName, original).map { (path, placed) -> files.getValue(path) to placed }
    }

    /**
     * Of a depot's or a download's paths (`/` or `\\` between folders), the ones that go to the device and where: the one choice a download's placement ([select]) and a
     * plan read from Steam's list ([planFromDepot]) both make, so a plan never names a file an install would not place.
     */
    fun selectPaths(paths: List<String>, packageName: String, original: String? = null): List<Pair<String, String>> {
        val normal = paths.associateBy { it.replace('\\', '/') }.filterKeys { !DepotJunk.isJunk(it) }
        return ObbNames.selectPlaced(normal.keys.toList(), packageName, original).map { (path, placed) -> normal.getValue(path) to placed }
    }

    /** The plan of a build from its depots' lists ([files] named by their path in the depot): the files a download of them would place, under the path placed at, with their pieces. */
    fun planFromDepot(files: List<ObbRule.PlanFile>, packageName: String, original: String? = null): List<ObbRule.PlanFile> {
        val byPath = files.associateBy { it.name }
        return selectPaths(files.map { it.name }, packageName, original)
            .map { (path, placed) -> byPath.getValue(path).let { ObbRule.PlanFile(placed, it.size, it.chunks) } }
            .distinctBy { it.name }
    }

    /** What [place] is about to put on the device, in bytes: measured before the files move, since afterwards the download no longer holds them. */
    fun bytesToPlace(downloaded: File, packageName: String, skipped: String, original: String? = null): Long = select(downloaded, packageName, skipped, original).sumOf { it.first.length() }

    /**
     * Runs the shared rule (`com.droiddeck.launcher.gameport.hook.ObbRule`, the same code the hook runs in the game) on [directory], under its lock, then opens what is there to all, so a
     * game placed before that was done can read it. The outcome carries the decision and the journal a report shows.
     */
    fun applyRule(directory: File, input: ObbRule.Input, check: ObbRule.ContentCheck? = null): ObbRule.Outcome {
        val outcome = ObbRule.run(input, check, ObbRule.FolderFs(directory))
        if (directory.isDirectory) openToAll(directory)
        return outcome
    }

    /**
     * Opens what is under [directory] to every app: a file to be read, a folder to be read and entered. What GamePort makes there is GamePort's, with a mode that keeps everyone
     * else out, so a game cannot open a file of its own expansion that lies in a folder GamePort made (`assets/` of Escape Simulator): it finds the folder shut, its asset bundles
     * "cannot be opened", and starts without its VR rig and its texts. [directory] itself is the game's own folder, made by the system, and is left as it is. Safe to run again.
     */
    fun openToAll(directory: File) {
        directory.walkTopDown().forEach { entry ->
            when {
                entry == directory -> Unit
                entry.isDirectory -> if (!entry.canEnterByAll()) {
                    entry.setReadable(true, false)
                    entry.setExecutable(true, false)
                }
                entry.isFile -> if (!entry.canReadByAll()) entry.setReadable(true, false)
            }
        }
    }

    private fun File.canReadByAll(): Boolean = runCatching {
        java.nio.file.attribute.PosixFilePermission.OTHERS_READ in java.nio.file.Files.getPosixFilePermissions(toPath())
    }.getOrDefault(true)

    private fun File.canEnterByAll(): Boolean = runCatching {
        val modes = java.nio.file.Files.getPosixFilePermissions(toPath())
        java.nio.file.attribute.PosixFilePermission.OTHERS_READ in modes && java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE in modes
    }.getOrDefault(true)
}
