package com.droiddeck.launcher.gpu

import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.R
import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.FileUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object TurnipReleases {
    private const val TAG = "TurnipReleases"
    private const val PREFS = "turnip_releases"
    private const val KEY_RELEASE = "latest"
    private const val KEY_DOWNLOADS = "downloads"
    private const val KEY_PICKS = "autoPicks"

    class Asset(val source: String, val tag: String, val name: String, val url: String, val size: Long, val linux: Boolean, val label: String,
                val sha256: String = "", val pair: String = "", val bundle: Boolean = false,
                val assetId: Long = 0, val updatedAt: String = "") {
        /** "2026-10-15" from GitHub's updated_at; empty when the check did not record it. */
        val builtOn: String get() = updatedAt.take(10)
    }
    class Check(val assets: List<Asset>, val latest: List<Pair<String, String>>, val failed: List<String>, val checkedAt: Long)

    private class Kind(val linux: Boolean, val label: String, val pair: String, val bundle: Boolean = false)

    /** [prerelease]: a source whose bundles are all test builds offers them from pre-releases too. */
    private class Source(
        val label: String, val repo: String, val prerelease: Boolean = false,
        val webAsset: ((tag: String) -> String)? = null,
        val classify: (name: String, tag: String) -> Kind?,
    )

    internal class RateLimited(message: String) : IOException(message)

    private val SOURCES = listOf(
        Source("Banners-Turnip", "The412Banner/Banners-Turnip") { name, tag ->
            val prefix = "Turnip-$tag"
            if (!name.startsWith(prefix) || !name.endsWith(".zip")) return@Source null
            var variant = name.removePrefix(prefix).removeSuffix(".zip")
            if (variant.endsWith("-Wayland")) return@Source null
            val linux = variant.endsWith("-Linux")
            variant = variant.removeSuffix("-Linux")
            val label = when {
                variant.isEmpty() -> "Adreno 6xx/7xx"
                variant == "-A8xx" -> "Adreno 8xx"
                variant.startsWith("-710-720") -> "Adreno 710/720" + if (variant.contains("Test")) " (test)" else ""
                variant.contains("OneUI", ignoreCase = true) -> "8 Gen 2 on One UI"
                else -> variant.trimStart('-')
            }
            Kind(linux, label, "banner" + variant.lowercase())
        },
        Source("WinNative", "WinNative-Emu/Drivers") { name, _ ->
            val m = Regex("""^WN-(Linux-)?Turnip-[^-]+-([a-z]+)_(\w+)\.zip$""").find(name) ?: return@Source null
            val flavour = when (m.groupValues[2]) { "b" -> "Balanced"; "p" -> "Performance"; else -> m.groupValues[2] }
            val gpus = if (m.groupValues[3] == "Axxx") "all Adreno" else m.groupValues[3]
            Kind(m.groupValues[1].isNotEmpty(), "$gpus · $flavour", "wn-" + m.groupValues[2])
        },
        Source("DroidDeck", "Droid-Deck/Drivers-CI", webAsset = { tag -> "$tag.zip" }) { name, tag ->
            if (!Regex("""^DD-Turnip-v\d+\.\d+\.\d+\.zip$""").matches(name)) return@Source null
            Kind(false, "Android + Linux · all Adreno", DriverPairs.ddTurnip(tag), bundle = true)
        },
        // <Id>-Pair.zip: open drivers for GPUs that are not Adreno (PanVK for Mali, RADV for
        // Xclipse), both halves in one zip. One release per driver, replaced in place on each
        // rebuild; every one is a test build, published as a pre-release.
        Source(NON_ADRENO_LABEL, NON_ADRENO_REPO, prerelease = true) { name, _ ->
            val m = Regex("""^(RADV-Xclipse(?:-[A-Za-z0-9]+)*?|PanVK-[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*?)-Pair\.zip$""").find(name) ?: return@Source null
            val key = DriverPairs.nonAdreno(m.groupValues[1])
            Kind(false, "Android + Linux · " + DriverPairs.nonAdrenoName(key), key, bundle = true)
        },
    )

    private const val NON_ADRENO_REPO = "The412Banner/droiddeck-nonadreno-drivers"
    const val NON_ADRENO_LABEL = "Non-Adreno"

    private fun sources(): List<Source> =
        if (com.droiddeck.launcher.core.DeviceSupport.adreno()) SOURCES.filter { it.repo != NON_ADRENO_REPO } else SOURCES

    fun autoPicks(context: Context): List<AutoPicks.Rule> =
        AutoPicks.parse(prefs(context).getString(KEY_PICKS, null)) ?: AutoPicks.BUILT_IN

    fun cached(context: Context): Check? {
        val raw = prefs(context).getString(KEY_RELEASE, null) ?: return null
        return runCatching { parse(JSONObject(raw)) }.getOrNull()
    }

    fun refresh(context: Context): Check {
        val assets = JSONArray()
        val latest = JSONArray()
        val failed = ArrayList<String>()
        var lastError: Exception? = null
        val sources = sources()
        for (src in sources) {
            try {
                // The non-Adreno repo keeps one release per driver plus many component builds (gamescope,
                // Venus): its driver pairs fall past the first 15, so it is read in one full page.
                val perPage = if (src.repo == NON_ADRENO_REPO) 100 else 15
                val releases = JSONArray(get(context, "https://api.github.com/repos/${src.repo}/releases?per_page=$perPage"))
                val found = JSONArray()
                val seen = HashSet<String>()
                var newest: String? = null
                for (i in 0 until releases.length()) {
                    val r = releases.getJSONObject(i)
                    if (r.optBoolean("draft")) continue
                    val tag = r.getString("tag_name")
                    if (newest == null) newest = tag
                    val list = r.optJSONArray("assets") ?: continue
                    for (j in 0 until list.length()) {
                        val a = list.getJSONObject(j)
                        val name = a.getString("name")
                        val kind = src.classify(name, tag) ?: continue
                        if (kind.bundle && r.optBoolean("prerelease") && !src.prerelease) continue
                        val linux = kind.linux
                        val label = kind.label
                        val sha = Hashes.githubSha256(a.optString("digest")) ?: continue
                        if (!seen.add(if (kind.bundle) kind.pair else "$linux|$label")) continue
                        found.put(JSONObject().put("source", src.label).put("tag", tag).put("name", name)
                            .put("url", a.getString("browser_download_url")).put("size", a.optLong("size"))
                            .put("linux", linux).put("label", label).put("sha256", sha).put("pair", kind.pair)
                            .put("bundle", kind.bundle).put("id", a.optLong("id")).put("updated_at", a.optString("updated_at")))
                    }
                }
                for (i in 0 until found.length()) assets.put(found.get(i))
                if (newest != null) latest.put(JSONObject().put("source", src.label).put("tag", newest))
            } catch (e: Exception) {
                val web = if (e is RateLimited) runCatching { latestFromWeb(context, src) }
                    .onFailure { Log.i(TAG, "${src.label} release page: ${it.message}") }.getOrNull() else null
                if (web != null) {
                    Log.i(TAG, "${src.label} listing rate-limited; ${web.getString("name")} read from its release page")
                    assets.put(web)
                    latest.put(JSONObject().put("source", src.label).put("tag", web.getString("tag")))
                } else {
                    failed.add(src.label)
                    lastError = e
                }
            }
        }
        if (failed.size == sources.size) throw lastError ?: IOException("no source answered")
        carryOver(failed, prefs(context).getString(KEY_RELEASE, null)?.let { runCatching { JSONObject(it) }.getOrNull() }, assets, latest)
        runCatching { fetch(context, AutoPicks.URL, AutoPicks.URL) }
            .onFailure { Log.i(TAG, "auto picks: ${it.message}") }
            .getOrNull()?.takeIf { AutoPicks.parse(it) != null }
            ?.let { prefs(context).edit().putString(KEY_PICKS, it).apply() }
        val stored = JSONObject().put("assets", assets).put("latest", latest)
            .put("failed", JSONArray(failed)).put("checkedAt", System.currentTimeMillis())
        prefs(context).edit().putString(KEY_RELEASE, stored.toString()).apply()
        return parse(stored)
    }

    internal var fetch: (Context, String, String) -> String = { context, source, url -> get(context, source, url) }

    internal var latestTag: (String) -> String? = { repo -> releaseTagBehind("https://github.com/$repo/releases/latest", repo) }

    internal var assetSize: (String) -> Long = { url -> contentLength(url) }

    private val SHA256 = Regex("^[0-9a-f]{64}$")

    private fun latestFromWeb(context: Context, src: Source): JSONObject? {
        val assetName = src.webAsset ?: return null
        val tag = latestTag(src.repo) ?: return null
        val name = assetName(tag)
        val kind = src.classify(name, tag) ?: return null
        val url = "https://github.com/${src.repo}/releases/download/$tag/$name"
        val fields = fetch(context, "$url.sha256", "$url.sha256").trim().split(Regex("\\s+"))
        val sha = fields.firstOrNull()?.lowercase()?.takeIf { SHA256.matches(it) } ?: return null
        if (fields.getOrNull(1)?.removePrefix("*") != name) return null
        val size = runCatching { assetSize(url) }.getOrDefault(0L)
        return JSONObject().put("source", src.label).put("tag", tag).put("name", name).put("url", url).put("size", size)
            .put("linux", kind.linux).put("label", kind.label).put("sha256", sha).put("pair", kind.pair).put("bundle", kind.bundle)
    }

    private fun connection(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 20_000
        setRequestProperty("User-Agent", "DroidDeck-app")
    }

    private fun contentLength(url: String): Long {
        val c = connection(url)
        c.requestMethod = "HEAD"
        try {
            return if (c.responseCode == 200) c.contentLengthLong.coerceAtLeast(0L) else 0L
        } finally {
            c.disconnect()
        }
    }

    private fun releaseTagBehind(page: String, repo: String): String? {
        val c = connection(page)
        c.instanceFollowRedirects = false
        try {
            if (c.responseCode / 100 != 3) return null
            val prefix = "https://github.com/$repo/releases/tag/"
            return c.getHeaderField("Location")?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }?.takeIf { it.isNotEmpty() && '/' !in it }
        } finally {
            c.disconnect()
        }
    }

    internal fun carryOver(failed: List<String>, previous: JSONObject?, assets: JSONArray, latest: JSONArray) {
        if (previous == null || failed.isEmpty()) return
        for ((key, into) in listOf("assets" to assets, "latest" to latest)) {
            val old = previous.optJSONArray(key) ?: continue
            for (i in 0 until old.length()) old.optJSONObject(i)?.takeIf { it.optString("source") in failed }?.let(into::put)
        }
    }

    private fun get(context: Context, url: String): String {
        val sources = DownloadSource.candidates(url)
        var last: IOException? = null
        for ((index, source) in sources.withIndex()) {
            try {
                val body = fetch(context, source, url)
                DownloadSource.succeeded(source)
                return body
            } catch (e: IOException) {
                last = e
                if (index < sources.lastIndex) Log.i(TAG, "retrying $url via $source")
            }
        }
        DownloadSource.failed()
        throw last ?: IOException(context.getString(R.string.turnip_github_http, 0))
    }

    private fun get(context: Context, source: String, url: String): String {
        val c = connection(source)
        c.setRequestProperty("Accept", "application/vnd.github+json")
        try {
            val code = c.responseCode
            if (code == 403 || code == 429) throw RateLimited(context.getString(R.string.turnip_rate_limited))
            if (code != 200) throw IOException(context.getString(R.string.turnip_github_http, code))
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun parse(json: JSONObject): Check {
        val out = ArrayList<Asset>()
        val list = json.getJSONArray("assets")
        for (i in 0 until list.length()) {
            val a = list.getJSONObject(i)
            out.add(Asset(a.getString("source"), a.getString("tag"), a.getString("name"), a.getString("url"),
                a.optLong("size"), a.getBoolean("linux"), a.getString("label"), a.optString("sha256", ""), a.optString("pair", ""),
                a.optBoolean("bundle", false), a.optLong("id"), a.optString("updated_at", "")))
        }
        val latest = ArrayList<Pair<String, String>>()
        val l = json.optJSONArray("latest") ?: JSONArray()
        for (i in 0 until l.length()) l.getJSONObject(i).let { latest.add(it.getString("source") to it.getString("tag")) }
        val failed = ArrayList<String>()
        val f = json.optJSONArray("failed") ?: JSONArray()
        for (i in 0 until f.length()) failed.add(f.getString(i))
        return Check(out, latest, failed, json.optLong("checkedAt"))
    }

    fun installedId(context: Context, asset: Asset, isInstalled: (String) -> Boolean): String? {
        val d = downloads(context)
        if (DriverPairs.isNonAdreno(asset.pair) && asset.sha256.isNotEmpty() &&
            !asset.sha256.equals(d.optString(SHA_PREFIX + asset.name, asset.sha256), ignoreCase = true)) return null
        return d.optString(asset.name, "").takeIf { it.isNotEmpty() && isInstalled(it) }
    }

    private const val SHA_PREFIX = "sha256:"
    private const val ASSET_ID_PREFIX = "asset:"
    private const val UPDATED_PREFIX = "updated:"

    /** The id an open non-Adreno pair's asset was installed as, whichever build of it that was. */
    fun installedIdAnyBuild(context: Context, asset: Asset, isInstalled: (String) -> Boolean): String? =
        downloads(context).optString(asset.name, "").takeIf { it.isNotEmpty() && isInstalled(it) }

    /**
     * An open non-Adreno pair is rebuilt in place under the same tag: a different digest, asset id
     * or upload time than the one installed means a newer build.
     */
    fun updateAvailable(context: Context, asset: Asset): Boolean {
        if (!DriverPairs.isNonAdreno(asset.pair)) return false
        val d = downloads(context)
        if (d.optString(asset.name, "").isEmpty()) return false
        val sha = d.optString(SHA_PREFIX + asset.name, "")
        val id = d.optLong(ASSET_ID_PREFIX + asset.name, 0)
        val updated = d.optString(UPDATED_PREFIX + asset.name, "")
        return (sha.isNotEmpty() && asset.sha256.isNotEmpty() && !sha.equals(asset.sha256, ignoreCase = true)) ||
            (id != 0L && asset.assetId != 0L && id != asset.assetId) ||
            (updated.isNotEmpty() && asset.updatedAt.isNotEmpty() && updated != asset.updatedAt)
    }

    /** When the installed build of [asset] was uploaded, as recorded at download ("" if unknown). */
    fun installedBuiltOn(context: Context, asset: Asset): String = downloads(context).optString(UPDATED_PREFIX + asset.name, "").take(10)

    fun isDownloaded(context: Context, id: String): Boolean {
        val d = downloads(context)
        return d.keys().asSequence().any { d.optString(it) == id }
    }

    fun recordDownload(context: Context, asset: Asset, id: String) {
        val d = downloads(context).put(asset.name, id)
        if (DriverPairs.isNonAdreno(asset.pair)) {
            if (asset.sha256.isNotEmpty()) d.put(SHA_PREFIX + asset.name, asset.sha256)
            if (asset.assetId != 0L) d.put(ASSET_ID_PREFIX + asset.name, asset.assetId)
            if (asset.updatedAt.isNotEmpty()) d.put(UPDATED_PREFIX + asset.name, asset.updatedAt)
        }
        prefs(context).edit().putString(KEY_DOWNLOADS, d.toString()).apply()
    }

    fun forget(context: Context, id: String) {
        val d = downloads(context)
        val keys = d.keys().asSequence().filter { d.optString(it) == id }.toList()
        if (keys.isEmpty()) return
        keys.forEach { d.remove(it) }
        prefs(context).edit().putString(KEY_DOWNLOADS, d.toString()).apply()
    }

    fun download(context: Context, asset: Asset, progress: (Int) -> Unit): File {
        if (asset.sha256.isEmpty()) throw IOException(context.getString(R.string.turnip_list_predates_checksums))
        val target = File(context.cacheDir, asset.name)
        val ok = Downloader.downloadFile(asset.url, target, true, asset.sha256) { f -> progress(if (f < 0) -1 else (f * 100).toInt()) }
        if (!ok) throw IOException(context.getString(R.string.turnip_download_failed))
        if (!asset.sha256.equals(Hashes.sha256(target), ignoreCase = true)) {
            FileUtils.delete(target)
            throw IOException(context.getString(R.string.turnip_checksum_mismatch))
        }
        return target
    }

    private fun downloads(context: Context): JSONObject =
        runCatching { JSONObject(prefs(context).getString(KEY_DOWNLOADS, "{}")!!) }.getOrDefault(JSONObject())

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
