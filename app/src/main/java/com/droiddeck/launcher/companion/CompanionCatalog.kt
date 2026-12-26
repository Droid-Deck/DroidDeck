package com.droiddeck.launcher.companion

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import org.json.JSONObject
import java.io.File
import java.net.URI

/**
 * The curated list of companion packages (Droid-Deck/DroidDeck-Companions). An entry's zip is pinned by sha256, which the
 * catalog's CI checks against the package's own companion.json, so a package installed from here is marked verified.
 */
object CompanionCatalog {
    private const val TAG = "CompanionCatalog"
    const val URL = "https://raw.githubusercontent.com/Droid-Deck/DroidDeck-Companions/main/companions.json"
    const val SCREENSHOT_BASE = "https://raw.githubusercontent.com/Droid-Deck/DroidDeck-Companions/main/"
    private const val CACHE = "catalog.json"
    private const val CATALOG_REPO = "Droid-Deck/DroidDeck-Companions"
    private val githubReleaseAsset = Regex("/([a-zA-Z0-9-]+)/([a-zA-Z0-9_.-]+)/releases/download/([^/]+)/[^/]+")

    data class Entry(
        val id: String, val name: String, val version: String, val author: String, val description: String,
        val games: List<Long>, val permissions: Set<String>, val url: String, val sha256: String, val size: Long,
        val screenshot: String?,
        val gameNames: Map<Long, String> = emptyMap(),
    )

    fun parse(text: String): List<Entry> {
        val json = JSONObject(text)
        require(json.optInt("version") == 1) { "Unsupported catalog version" }
        val packages = json.getJSONArray("packages")
        return (0 until packages.length()).mapNotNull { i ->
            runCatching {
                val o = packages.getJSONObject(i)
                val gameIds = o.getJSONArray("games").let { array -> (0 until array.length()).map { array.getLong(it) } }
                val names = o.optJSONObject("gameNames")
                val permissions = o.optJSONArray("permissions")
                Entry(
                    id = o.getString("id").also { CompanionManifest.relative(it, "id") },
                    name = o.getString("name"), version = o.getString("version"),
                    author = o.optString("author"), description = o.optString("description"),
                    games = gameIds,
                    gameNames = gameIds.mapNotNull { id ->
                        (names?.opt(id.toString()) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { id to it }
                    }.toMap(),
                    permissions = permissions?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty(),
                    url = o.getString("url").also { require(it.startsWith("https://")) },
                    sha256 = o.getString("sha256").lowercase().also { require(Regex("[0-9a-f]{64}").matches(it)) },
                    size = o.getLong("size"),
                    screenshot = o.optString("screenshot").takeIf { it.isNotEmpty() }?.let { CompanionManifest.relative(it, "screenshot") },
                )
            }.onFailure { Log.w(TAG, "skipping catalog entry $i: ${it.message}") }.getOrNull()
        }
    }

    /** The catalog from the network, or the last copy fetched when offline; null if neither is there. */
    fun load(context: Context): List<Entry>? {
        val cache = AtomicFile(File(CompanionStore.root(context), CACHE))
        val fresh = Downloader.downloadString(URL)?.takeIf { runCatching { parse(it) }.isSuccess }
        if (fresh != null) {
            runCatching {
                cache.baseFile.parentFile?.mkdirs()
                val out = cache.startWrite()
                try {
                    out.write(fresh.toByteArray(Charsets.UTF_8))
                    cache.finishWrite(out)
                } catch (error: Exception) {
                    cache.failWrite(out)
                }
            }.onFailure { Log.w(TAG, "could not cache the catalog: ${it.message}") }
            return parse(fresh)
        }
        return runCatching { parse(cache.readFully().toString(Charsets.UTF_8)) }.getOrNull()
    }

    /** Downloads [entry], checks it against the catalog's hash, installs it and marks it verified. */
    fun install(context: Context, entry: Entry, progress: (Float) -> Unit = {}): CompanionStore.Installed {
        val dir = File(context.cacheDir, "companion-packages").apply { mkdirs(); Downloader.sweepAbandoned(this) }
        val file = File(dir, "${entry.sha256}.ddcompanion")
        var downloaded = false
        try {
            check(Downloader.downloadFile(entry.url, file, true, entry.sha256, null) { progress(it) }) {
                Downloader.lastFailure() ?: "Could not download ${entry.name}"
            }
            downloaded = true
            check(file.length() == entry.size) { "${entry.name} is not the size the catalog lists" }
            return file.inputStream().use { input ->
                CompanionStore.import(context, input, expect = { manifest ->
                    check(manifest.id == entry.id && manifest.version == entry.version) { "${entry.name} does not match its catalog entry" }
                }, catalogSha = entry.sha256)
            }
        } finally {
            if (downloaded) file.delete()
        }
    }

    /** Whether [pkg] was installed from the catalog; the record lives in the app's preferences, out of the package's reach. */
    fun verified(context: Context, pkg: CompanionStore.Installed): Boolean = CompanionStore.catalogSha(context, pkg.manifest.id) != null

    /** An external publisher owns its project page. Shared-catalog assets link to their specific release. */
    fun projectUrl(entry: Entry): String? {
        val asset = runCatching { URI(entry.url) }.getOrNull() ?: return null
        if (!asset.scheme.equals("https", ignoreCase = true) || !asset.host.equals("github.com", ignoreCase = true) ||
            asset.userInfo != null || asset.port != -1
        ) return null
        val (owner, repo, tag) = githubReleaseAsset.matchEntire(asset.rawPath ?: return null)?.destructured ?: return null
        if (repo == "." || repo == ".." || tag == "." || tag == "..") return null
        val path = "$owner/$repo"
        return if (path.equals(CATALOG_REPO, ignoreCase = true)) "https://github.com/$path/releases/tag/$tag"
        else "https://github.com/$path"
    }

    fun screenshotUrl(entry: Entry): String? = entry.screenshot?.let { SCREENSHOT_BASE + it }
}
