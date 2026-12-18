package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object FexCatalog {
    private const val TAG = "FexCatalog"
    const val CATALOG_URL = "https://raw.githubusercontent.com/Droid-Deck/DroidDeck-Components/main/fex.json"
    private const val RELEASES = "https://github.com/Droid-Deck/DroidDeck-Components/releases/download/"
    private const val REFRESH_MS = 10 * 60 * 1000L
    private val TAG_FORMAT = Regex("""fex-\d+-r\d+""")
    private val VERSION_FORMAT = Regex("""\d+-r\d+""")
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val WINDOWS_FORMAT = Regex("""DD-FEXCore-\d[A-Za-z0-9.+_-]*\.wcp""")
    const val AUTO = "auto"
    const val PAIR = "pair"
    const val MIX = "mix"
    val MODES = setOf(AUTO, PAIR, MIX)

    data class Windows(val file: String, val url: String, val sha256: String, val size: Long)

    data class Build(
        val tag: String,
        val url: String,
        val sha256: String,
        val series: String = "",
        val source: String = "",
        val fex: String = "",
        val windows: Windows? = null,
    )

    data class Choice(val mode: String = AUTO, val pair: String = "", val linux: String = "", val windows: String = "")

    data class Pick(val build: Build, val previous: Build?)

    @Volatile internal var refreshedAt = 0L

    private fun file(context: Context) = File(context.filesDir, "fex-catalog.json")

    internal fun parse(text: String): Build? = runCatching {
        val o = JSONObject(text)
        val release = o.getString("release")
        val url = o.getString("url")
        val sha = o.getString("sha256").lowercase()
        val version = o.optString("version")
        val tag = when {
            TAG_FORMAT.matches(release) -> release
            release == "fex" && VERSION_FORMAT.matches(version) -> "fex-$version"
            else -> return@runCatching null
        }
        Build(tag, url, sha, o.optString("series"), o.optString("source"), o.optString("fex"))
            .takeIf { url == "$RELEASES$release/fex.tzst" && SHA256.matches(sha) }
    }.getOrNull()

    private fun entry(o: JSONObject): Build? = runCatching {
        val release = o.getString("release")
        if (!TAG_FORMAT.matches(release) || o.optString("version", release.removePrefix("fex-")) != release.removePrefix("fex-")) return@runCatching null
        val linux = o.getJSONObject("linux")
        val url = linux.getString("url")
        val sha = linux.getString("sha256").lowercase()
        if (url != "$RELEASES$release/fex.tzst" || !SHA256.matches(sha)) return@runCatching null
        val series = o.optString("series")
        val windows = o.optJSONObject("windows")?.let { w ->
            val file = w.optString("file")
            val wsha = w.optString("sha256").lowercase()
            Windows(file, w.optString("url"), wsha, w.optLong("size")).takeIf {
                WINDOWS_FORMAT.matches(file) && (series.isEmpty() || file == "DD-FEXCore-$series.wcp") &&
                    it.url == "$RELEASES$release/$file" && SHA256.matches(wsha)
            }
        }
        Build(release, url, sha, series, o.optString("source"), o.optString("fex"), windows)
    }.getOrNull()

    internal fun parseBuilds(text: String): List<Build> {
        val top = parse(text)
        val listed = runCatching { JSONObject(text).optJSONArray("builds") }.getOrNull() ?: JSONArray()
        val builds = (0 until listed.length()).mapNotNull { listed.optJSONObject(it)?.let(::entry) }.distinctBy { it.tag }
        return if (top == null || builds.any { it.tag == top.tag }) builds else listOf(top) + builds
    }

    internal fun installedLinuxTag(context: Context): String? {
        val root = LinuxRuntime.rootDir(context)
        val binary = File(root, "usr/local/bin/FEX")
        if (!binary.isFile || !binary.canExecute()) return null
        val marker = File(root, "usr/local/share/fex-emu/.droiddeck-tag")
        return runCatching { marker.readText().trim() }.getOrNull()?.takeIf(TAG_FORMAT::matches)
    }

    internal fun sessionEnvironment(context: Context): List<String> {
        if (!ComponentsManager.officialSourceVisible(context, "fex")) return listOf("DD_FEX_OFFLINE=1")
        val pick = ComponentUpdater.fexLinux(context)
        if (pick != null) return environment(pick)
        val choice = SessionPrefs.fexChoice(context)
        if (choice.mode == MIX && choice.linux == installedLinuxTag(context)) return listOf("DD_FEX_OFFLINE=1")
        return emptyList()
    }

    fun cached(context: Context): Build? = runCatching { parse(file(context).readText()) }.getOrNull()

    fun cachedBuilds(context: Context): List<Build> = runCatching { parseBuilds(file(context).readText()) }.getOrDefault(emptyList())

    fun autoLinux(builds: List<Build>, bad: Set<String>): Build? = builds.takeWhile { it.tag !in bad }.firstOrNull()

    fun linux(builds: List<Build>, choice: Choice, current: String, previous: String, bad: Set<String>): Pick? {
        val chosen = when (choice.mode) {
            PAIR -> builds.firstOrNull { it.tag == choice.pair }
            MIX -> builds.firstOrNull { it.tag == choice.linux }
            else -> null
        }
        if (chosen != null) return Pick(chosen, null)
        val build = builds.firstOrNull { it.tag == current } ?: autoLinux(builds, bad) ?: builds.firstOrNull { it.tag !in bad } ?: builds.firstOrNull()
            ?: return null
        val back = builds.firstOrNull { it.tag == previous && it.tag != build.tag && it.tag !in bad }
            ?: builds.dropWhile { it.tag != build.tag }.drop(1).firstOrNull { it.tag !in bad }
        return Pick(build, back)
    }

    fun windows(builds: List<Build>, choice: Choice, bad: Set<String>): String? {
        val chosen = when (choice.mode) {
            PAIR -> builds.firstOrNull { it.tag == choice.pair }?.windows?.file
            MIX -> choice.windows.ifEmpty { null }
            else -> null
        }
        return chosen ?: builds.takeWhile { it.windows?.file !in bad }.firstNotNullOfOrNull { it.windows?.file }
    }

    fun windowsItems(builds: List<Build>): List<ComponentsManager.CatalogItem> = builds.mapNotNull { b ->
        b.windows?.let { ComponentsManager.CatalogItem(it.file, "fex", b.tag, it.url, it.size, "sha256:${it.sha256}") }
    }

    fun seriesOf(builds: List<Build>, file: String): Build? = builds.firstOrNull { it.windows?.file == file }

    @Synchronized
    fun refresh(context: Context, now: Long = System.currentTimeMillis(), force: Boolean = false): Build? {
        if (!ComponentsManager.officialSourceVisible(context, "fex")) return cached(context)
        if (!force && now - refreshedAt < REFRESH_MS) return cached(context)
        refreshedAt = now
        val text = Downloader.downloadDirect(CATALOG_URL) ?: return cached(context)
        val build = parse(text) ?: run {
            Log.w(TAG, "fex.json not usable; keeping the last one")
            return cached(context)
        }
        runCatching {
            val f = file(context)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) tmp.delete()
        }
        return build
    }

    fun environment(build: Build, sources: List<String> = DownloadSource.candidates(build.url)): List<String> = listOf(
        "DD_FEX_TAG=${build.tag}",
        "DD_FEX_SHA256=${build.sha256}",
        "DD_FEX_URLS=" + sources.joinToString(" "),
    )

    fun environment(pick: Pick, sources: (Build) -> List<String> = { DownloadSource.candidates(it.url) }): List<String> =
        environment(pick.build, sources(pick.build)) + (pick.previous?.let { back ->
            listOf("DD_FEX_PREVIOUS_TAG=${back.tag}", "DD_FEX_PREVIOUS_SHA256=${back.sha256}", "DD_FEX_PREVIOUS_URLS=" + sources(back).joinToString(" "))
        } ?: emptyList())
}
