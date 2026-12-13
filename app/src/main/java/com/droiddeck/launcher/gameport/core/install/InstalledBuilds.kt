package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/InstalledBuilds.kt

import android.content.Context
import com.droiddeck.launcher.gameport.di.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** The build of a game that was installed: Steam's build id of each depot, and the DLC that was chosen. */
@Serializable
data class InstalledBuild(
    val manifests: Map<Int, Long>,
    val dlc: Set<Int> = emptySet(),
    /**
     * What the game's expansion files weighed when they were put in place, in bytes: zero for a game that has none, null for a game installed before this was
     * written down. Android hides other apps' `Android/obb` folders, so this is the one reliable figure.
     */
    val expansionBytes: Long? = null,
    /**
     * For the extra content added later from the game's page, the files it placed (paths under the game's expansion folder), so that it can be taken off alone. The extra
     * content chosen when the game was installed is in [dlc] but not here: its files are mixed with the game's.
     */
    val dlcFiles: Map<Int, List<String>> = emptyMap(),
    /**
     * The expansion files of this build as the shared naming rule reads them (`com.droiddeck.launcher.gameport.hook.ObbRule.PlanFile`, written form): the path each is placed at, its size, and
     * pieces of its content when the manifest gave them. Empty for a build that has none, null when not known yet (installed before this was written down: it is then
     * read from Steam's manifest once signed in).
     */
    val expansionPlan: List<String>? = null,
    /**
     * Where [expansionPlan] comes from: [PLAN_FROM_INSTALL] (the files the install placed, trusted to fetch any of them again) or [PLAN_FROM_STEAM] (read from Steam's
     * lists after the fact, with the install's own choice of files, and trusted less). Any other value is a plan read by an earlier GamePort that took every file of the
     * depots: it is read again.
     */
    val expansionPlanSource: String? = null,
) {
    companion object {
        const val PLAN_FROM_INSTALL = "install"
        const val PLAN_FROM_STEAM = "steam-list-2"
    }
}

/** Remembers what each installed game was installed from, to tell when Steam publishes a newer build. */
@Singleton
class InstalledBuilds @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val file = File(context.filesDir, "installed-builds.json")
    private val serializer = MapSerializer(Int.serializer(), InstalledBuild.serializer())
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun all(): Map<Int, InstalledBuild> = runCatching { json.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyMap())

    @Synchronized
    fun get(appId: Int): InstalledBuild? = all()[appId]

    @Synchronized
    fun put(appId: Int, build: InstalledBuild) = write(all() + (appId to build))

    @Synchronized
    fun remove(appId: Int) = write(all() - appId)

    private fun write(map: Map<Int, InstalledBuild>) {
        file.writeText(json.encodeToString(serializer, map))
    }
}
