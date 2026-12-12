package com.droiddeck.launcher.gpu

import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.core.ResumableDownloads
import com.droiddeck.launcher.R
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.artifact.RepositorySources
import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object TurnipReleases {
    private const val TAG = "TurnipReleases"
    private const val PREFS = "turnip_releases"
    private const val KEY_RELEASE = "latest"
    private const val KEY_DOWNLOADS = "downloads"
    private const val KEY_PICKS = "autoPicks"
    private val downloadReceiptsLock = Any()
    private const val MAX_AUTO_PICKS_BYTES = 256 * 1024

    const val SOURCE_SCOPE = "gpu/turnip"

    class Asset(val source: String, val tag: String, val name: String, val url: String, val size: Long, val linux: Boolean, val label: String,
                val sha256: String = "", val pair: String = "", val bundle: Boolean = false,
                val sourceId: String = "", val repository: String = "", val repositoryId: Long = 0,
                val releaseId: Long = 0, val assetId: Long = 0, val pairKind: String = pair,
                val updatedAt: String = "") {
        val id: String get() = if (sourceId.isEmpty()) name else "$sourceId:$assetId:$sha256"
        val builtOn: String get() = updatedAt.take(10)
    }
    class Check(val assets: List<Asset>, val latest: List<Pair<String, String>>, val failed: List<String>, val checkedAt: Long,
                val rateLimited: Boolean = false)

    private class Kind(val linux: Boolean, val label: String, val pair: String, val bundle: Boolean = false)

    private class Adapter(
        val label: String,
        val repo: String,
        val prerelease: Boolean = false,
        val classify: (name: String, tag: String) -> Kind?,
    )

    private val SOURCES = listOf(
        Adapter("Banners-Turnip", "the412banner/banners-turnip") { name, tag ->
            val prefix = "Turnip-$tag"
            if (!name.startsWith(prefix) || !name.endsWith(".zip")) return@Adapter null
            var variant = name.removePrefix(prefix).removeSuffix(".zip")
            if (variant.endsWith("-Wayland")) return@Adapter null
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
        Adapter("WinNative", "winnative-emu/drivers") { name, _ ->
            val m = Regex("""^WN-(Linux-)?Turnip-[^-]+-([a-z]+)_(\w+)\.zip$""").find(name) ?: return@Adapter null
            val flavour = when (m.groupValues[2]) { "b" -> "Balanced"; "p" -> "Performance"; else -> m.groupValues[2] }
            val gpus = if (m.groupValues[3] == "Axxx") "all Adreno" else m.groupValues[3]
            Kind(m.groupValues[1].isNotEmpty(), "$gpus · $flavour", "wn-" + m.groupValues[2])
        },
        Adapter("DroidDeck", "droid-deck/drivers-ci") { name, tag ->
            if (!Regex("""^DD-Turnip-v\d+\.\d+\.\d+\.zip$""").matches(name)) return@Adapter null
            val pair = DriverPairs.ddTurnip(tag)
            if (DriverPairs.ddTurnipVersion(pair) == null) return@Adapter null
            Kind(false, "Android + Linux · all Adreno", pair, bundle = true)
        },
        Adapter(NON_ADRENO_LABEL, NON_ADRENO_REPO, prerelease = true) { name, _ ->
            val match = Regex("""^(RADV-Xclipse(?:-[A-Za-z0-9]+)*?|PanVK-[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*?)-Pair\.zip$""")
                .find(name) ?: return@Adapter null
            val pair = DriverPairs.nonAdreno(match.groupValues[1])
            Kind(false, "Android + Linux · " + DriverPairs.nonAdrenoName(pair), pair, bundle = true)
        },
    )

    const val NON_ADRENO_REPO = "the412banner/droiddeck-nonadreno-drivers"
    const val NON_ADRENO_LABEL = "Non-Adreno"

    @JvmStatic fun sourceBuiltIns(): List<String> = SOURCES.map { it.repo }

    @JvmStatic fun sources(context: Context): List<RepositorySources.Source> =
        RepositorySources.list(context, SOURCE_SCOPE, sourceBuiltIns())

    @JvmStatic fun saveSources(context: Context, rows: List<RepositorySources.Source>): List<RepositorySources.Source> =
        RepositorySources.save(context, SOURCE_SCOPE, sourceBuiltIns(), rows)

    private fun visibleSources(context: Context): List<RepositorySources.Source> =
        RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns()).filter {
            !com.droiddeck.launcher.core.DeviceSupport.adreno() || it.repository != NON_ADRENO_REPO
        }

    fun autoPicks(context: Context): List<AutoPicks.Rule> =
        AutoPicks.parse(prefs(context).getString(KEY_PICKS, null)) ?: AutoPicks.BUILT_IN

    fun cached(context: Context): Check? {
        val raw = prefs(context).getString(KEY_RELEASE, null) ?: return null
        val visible = visibleSources(context).map { it.id }.toSet()
        return runCatching { parse(JSONObject(raw), visible) }.getOrNull()
    }

    fun refresh(context: Context): Check {
        val previous = prefs(context).getString(KEY_RELEASE, null)?.let {
            runCatching { parse(JSONObject(it), null) }.getOrNull()
        }
        val assets = JSONArray()
        val latest = JSONArray()
        val failed = ArrayList<String>()
        var lastError: Exception? = null
        var rateLimited = false
        val visibleSources = visibleSources(context)
        for (configured in visibleSources) {
            try {
                val releases = GitHubArtifacts.refreshReleases(
                    context, SOURCE_SCOPE, sourceBuiltIns(), configured,
                    maxPages = if (configured.repository == NON_ADRENO_REPO) 5 else 3,
                )
                val source = RepositorySources.visible(context, SOURCE_SCOPE, sourceBuiltIns()).single { it.id == configured.id }
                val preferred = SOURCES.firstOrNull { it.repo == source.repository }
                val seen = HashSet<String>()
                var newest: String? = null
                for (r in releases) {
                    val tag = r.tag
                    if (newest == null) newest = tag
                    for (a in r.assets) {
                        val name = a.name
                        val adapters = preferred?.let(::listOf) ?: SOURCES
                        val (adapter, kind) = adapters.firstNotNullOfOrNull { adapter ->
                            adapter.classify(name, tag)?.let { adapter to it }
                        } ?: continue
                        if (kind.bundle && r.prerelease && !adapter.prerelease) continue
                        val linux = kind.linux
                        val label = kind.label
                        val pair = qualifiedPair(source.repository, source.id, kind.pair)
                        if (!seen.add(if (kind.bundle) pair else "$linux|$label")) continue
                        assets.put(JSONObject().put("source", if (preferred != null) preferred.label else source.repository).put("tag", tag).put("name", name)
                            .put("url", a.url).put("size", a.size)
                            .put("linux", linux).put("label", label).put("sha256", a.sha256).put("pair", pair).put("pairKind", kind.pair)
                            .put("bundle", kind.bundle).put("sourceId", source.id).put("repository", source.repository)
                            .put("repositoryId", source.repositoryId).put("releaseId", r.id).put("assetId", a.id)
                            .put("updatedAt", a.updatedAt))
                    }
                }
                if (newest != null) latest.put(JSONObject().put("source", preferred?.label ?: source.repository)
                    .put("tag", newest).put("sourceId", source.id).put("repository", source.repository))
            } catch (e: Exception) {
                failed.add(configured.repository)
                if (lastError == null || GitHubArtifacts.isRateLimited(e)) lastError = e
                rateLimited = rateLimited || GitHubArtifacts.isRateLimited(e)
                previous?.assets?.filter { it.sourceId == configured.id }?.forEach { assets.put(encode(it)) }
                val knownLabel = SOURCES.firstOrNull { it.repo == configured.repository }?.label
                previous?.latest?.filter { it.first == knownLabel || it.first == configured.repository }?.forEach {
                    latest.put(JSONObject().put("source", it.first).put("tag", it.second)
                        .put("sourceId", configured.id).put("repository", configured.repository))
                }
            }
        }
        if (failed.isNotEmpty() && failed.size == visibleSources.size && assets.length() == 0) {
            throw lastError ?: IOException("no source answered")
        }
        val allFailed = failed.isNotEmpty() && failed.size == visibleSources.size
        if (visibleSources.isNotEmpty()) runCatching {
            val expected = URI(AutoPicks.URL)
            GitHubArtifacts.fetch(AutoPicks.URL, MAX_AUTO_PICKS_BYTES) { it == expected }.toString(Charsets.UTF_8)
        }
            .onFailure { Log.i(TAG, "auto picks: ${it.message}") }
            .getOrNull()?.takeIf { AutoPicks.parse(it) != null }
            ?.let { prefs(context).edit().putString(KEY_PICKS, it).apply() }
        val stored = JSONObject().put("assets", assets).put("latest", latest)
            .put("failed", JSONArray(failed)).put("checkedAt", if (allFailed) previous?.checkedAt ?: 0L else System.currentTimeMillis())
        prefs(context).edit().putString(KEY_RELEASE, stored.toString()).apply()
        val current = visibleSources(context).map { it.id }.toSet()
        return parse(stored, current, rateLimited)
    }

    internal fun qualifiedPair(repository: String, sourceId: String, pair: String): String =
        if (repository in sourceBuiltIns()) pair else "$pair:$sourceId"

    private fun encode(a: Asset): JSONObject = JSONObject().put("source", a.source).put("tag", a.tag)
        .put("name", a.name).put("url", a.url).put("size", a.size).put("linux", a.linux)
        .put("label", a.label).put("sha256", a.sha256).put("pair", a.pair).put("pairKind", a.pairKind).put("bundle", a.bundle)
        .put("sourceId", a.sourceId).put("repository", a.repository).put("repositoryId", a.repositoryId)
        .put("releaseId", a.releaseId).put("assetId", a.assetId).put("updatedAt", a.updatedAt)

    private fun parse(json: JSONObject, visible: Set<String>?, rateLimited: Boolean = false): Check {
        val out = ArrayList<Asset>()
        val list = json.getJSONArray("assets")
        for (i in 0 until list.length()) {
            val a = list.getJSONObject(i)
            val legacyAdapter = SOURCES.firstOrNull { it.label == a.optString("source") }
            val repository = a.optString("repository").ifEmpty { legacyAdapter?.repo.orEmpty() }
            val sourceId = a.optString("sourceId").ifEmpty {
                repository.takeIf { it.isNotEmpty() }?.let { RepositorySources.source(it).id }.orEmpty()
            }
            if (visible != null && (sourceId.isEmpty() || sourceId !in visible)) continue
            val tag = a.getString("tag")
            val name = a.getString("name")
            val pair = a.optString("pair", "")
            val owner = SOURCES.firstOrNull { it.repo == repository }
            if (owner != null && owner.classify(name, tag) == null && SOURCES.any { it.classify(name, tag) != null }) continue
            val pairKind = a.optString("pairKind").ifEmpty {
                SOURCES.firstNotNullOfOrNull { adapter ->
                    adapter.classify(name, tag)?.pair?.takeIf { qualifiedPair(repository, sourceId, it) == pair }
                } ?: pair.takeIf { repository in sourceBuiltIns() }.orEmpty()
            }
            out.add(Asset(a.getString("source"), tag, name, a.getString("url"),
                a.optLong("size"), a.getBoolean("linux"), a.getString("label"), a.optString("sha256", ""), pair,
                a.optBoolean("bundle", false), sourceId, repository, a.optLong("repositoryId"),
                a.optLong("releaseId"), a.optLong("assetId", a.optLong("id")), pairKind,
                a.optString("updatedAt").ifEmpty { a.optString("updated_at") }))
        }
        val latest = ArrayList<Pair<String, String>>()
        val l = json.optJSONArray("latest") ?: JSONArray()
        for (i in 0 until l.length()) l.getJSONObject(i).let { row ->
            val sourceId = row.optString("sourceId").ifEmpty {
                SOURCES.firstOrNull { it.label == row.optString("source") }?.repo?.let { RepositorySources.source(it).id }.orEmpty()
            }
            if (visible == null || sourceId in visible) latest.add(row.getString("source") to row.getString("tag"))
        }
        val failed = ArrayList<String>()
        val f = json.optJSONArray("failed") ?: JSONArray()
        for (i in 0 until f.length()) {
            val key = f.getString(i)
            val repository = SOURCES.firstOrNull { it.label == key }?.repo ?: key
            if (visible == null || RepositorySources.source(repository).id in visible) failed.add(repository)
        }
        return Check(out, latest, failed, json.optLong("checkedAt"), rateLimited)
    }

    fun installedId(context: Context, asset: Asset, isInstalled: (String) -> Boolean): String? {
        val saved = downloads(context)
        saved.optString(asset.id, "").takeIf { it.isNotEmpty() && isInstalled(it) }?.let { return it }
        if (saved.optString(asset.name).isEmpty() || !canMigrateLegacyDownload(context, asset)) return null
        return migrateLegacyDownload(context, asset, isInstalled, anyBuild = false)
    }

    private fun canMigrateLegacyDownload(context: Context, asset: Asset): Boolean {
        if (asset.repository !in sourceBuiltIns() || asset.sourceId != RepositorySources.source(asset.repository).id) return false
        val matches = cached(context)?.assets.orEmpty().filter {
            it.name == asset.name && it.repository in sourceBuiltIns() &&
                it.sourceId == RepositorySources.source(it.repository).id
        }
        return matches.size == 1 && matches.single().id == asset.id
    }

    fun isDownloaded(context: Context, id: String): Boolean {
        val d = downloads(context)
        return d.keys().asSequence().filterNot(::metadataKey).any { d.optString(it) == id }
    }

    fun recordDownload(context: Context, asset: Asset, id: String) = synchronized(downloadReceiptsLock) {
        val saved = downloads(context).put(asset.id, id)
        recordBuildMetadata(saved, asset, id)
        prefs(context).edit().putString(KEY_DOWNLOADS, saved.toString()).apply()
    }

    fun installedIdAnyBuild(context: Context, asset: Asset, isInstalled: (String) -> Boolean): String? {
        val saved = downloads(context)
        saved.optString(stableBuildKey(asset), "").takeIf { it.isNotEmpty() && isInstalled(it) }?.let { return it }
        if (saved.optString(asset.name).isEmpty() || !canMigrateLegacyDownload(context, asset)) return null
        return migrateLegacyDownload(context, asset, isInstalled, anyBuild = true)
    }

    private fun migrateLegacyDownload(
        context: Context, asset: Asset, isInstalled: (String) -> Boolean, anyBuild: Boolean,
    ): String? = synchronized(downloadReceiptsLock) {
        val saved = downloads(context)
        val currentKey = if (anyBuild) stableBuildKey(asset) else asset.id
        saved.optString(currentKey).takeIf { it.isNotEmpty() && isInstalled(it) }?.let { return@synchronized it }
        val installed = saved.optString(asset.name).takeIf { it.isNotEmpty() && isInstalled(it) } ?: return@synchronized null
        val nonAdreno = DriverPairs.isNonAdreno(asset.pair)
        val stable = stableBuildKey(asset)
        val sha = saved.optString(SHA_PREFIX + asset.name)
        val id = saved.optLong(ASSET_ID_PREFIX + asset.name)
        val updated = saved.optString(UPDATED_PREFIX + asset.name)
        val different = buildDiffers(sha, id, updated, asset)
        val exact = !nonAdreno || (!different && sha.isNotEmpty() && sha.equals(asset.sha256, ignoreCase = true))
        saved.remove(asset.name)
        if (nonAdreno) {
            saved.put(stable, installed)
            for (prefix in listOf(SHA_PREFIX, ASSET_ID_PREFIX, UPDATED_PREFIX)) {
                saved.remove(prefix + asset.name)?.let { saved.put(prefix + stable, it) }
            }
        }
        if (exact) saved.put(asset.id, installed)
        prefs(context).edit().putString(KEY_DOWNLOADS, saved.toString()).apply()
        installed.takeIf { anyBuild || exact }
    }

    fun updateAvailable(context: Context, asset: Asset): Boolean {
        if (!DriverPairs.isNonAdreno(asset.pair)) return false
        val saved = downloads(context)
        val key = stableBuildKey(asset)
        if (saved.optString(key).isEmpty()) return false
        val sha = saved.optString(SHA_PREFIX + key)
        val id = saved.optLong(ASSET_ID_PREFIX + key)
        val updated = saved.optString(UPDATED_PREFIX + key)
        return buildDiffers(sha, id, updated, asset)
    }

    private fun buildDiffers(sha: String, id: Long, updated: String, asset: Asset): Boolean =
        (sha.isNotEmpty() && asset.sha256.isNotEmpty() && !sha.equals(asset.sha256, ignoreCase = true)) ||
            (id != 0L && asset.assetId != 0L && id != asset.assetId) ||
            (updated.isNotEmpty() && asset.updatedAt.isNotEmpty() && updated != asset.updatedAt)

    fun installedBuiltOn(context: Context, asset: Asset): String =
        downloads(context).optString(UPDATED_PREFIX + stableBuildKey(asset)).take(10)

    fun forget(context: Context, id: String) = synchronized(downloadReceiptsLock) {
        val d = downloads(context)
        val keys = d.keys().asSequence().filterNot(::metadataKey).filter { d.optString(it) == id }.toList()
        if (keys.isEmpty()) return@synchronized
        keys.forEach { d.remove(it) }
        keys.filter { it.startsWith(PAIR_PREFIX) }.forEach { key ->
            d.remove(SHA_PREFIX + key)
            d.remove(ASSET_ID_PREFIX + key)
            d.remove(UPDATED_PREFIX + key)
        }
        prefs(context).edit().putString(KEY_DOWNLOADS, d.toString()).apply()
    }

    private const val PAIR_PREFIX = "pair:"
    private const val SHA_PREFIX = "sha256:"
    private const val ASSET_ID_PREFIX = "asset:"
    private const val UPDATED_PREFIX = "updated:"

    private fun stableBuildKey(asset: Asset): String =
        PAIR_PREFIX + asset.sourceId.ifEmpty { RepositorySources.digest(asset.repository.ifEmpty { asset.source }) } +
            ":" + asset.pairKind

    private fun recordBuildMetadata(saved: JSONObject, asset: Asset, installedId: String) {
        if (!DriverPairs.isNonAdreno(asset.pair)) return
        val key = stableBuildKey(asset)
        saved.put(key, installedId)
        saved.put(SHA_PREFIX + key, asset.sha256.takeIf { it.isNotEmpty() })
        saved.put(ASSET_ID_PREFIX + key, asset.assetId.takeIf { it != 0L })
        saved.put(UPDATED_PREFIX + key, asset.updatedAt.takeIf { it.isNotEmpty() })
    }

    private fun metadataKey(key: String): Boolean =
        key.startsWith(SHA_PREFIX) || key.startsWith(ASSET_ID_PREFIX) || key.startsWith(UPDATED_PREFIX)

    fun download(context: Context, asset: Asset, progress: (Int) -> Unit): File {
        if (asset.sha256.isEmpty()) throw IOException(context.getString(R.string.turnip_list_predates_checksums))
        val generation = if (asset.sourceId.isEmpty()) null else RepositorySources.generation(context, SOURCE_SCOPE, sourceBuiltIns())
        fun current() = generation == null || RepositorySources.isCurrent(context, SOURCE_SCOPE, sourceBuiltIns(), asset.sourceId, generation)
        val key = RepositorySources.digest("${asset.sourceId}:${asset.repository}:${asset.assetId}:${asset.url}:${asset.sha256}")
        return ResumableDownloads.withPartial(File(context.cacheDir, "turnip-downloads"), key) { part ->
            var resume = false
            try {
                if (!current()) throw IOException("Driver source is hidden or unavailable")
                val downloaded = Downloader.downloadFile(asset.url, part, true, asset.sha256) { fraction ->
                    progress(if (fraction < 0) -1 else (fraction * 100).toInt())
                }
                if (!downloaded) {
                    resume = current() && ResumableDownloads.retain(part, asset.size, asset.sha256)
                    throw IOException(context.getString(R.string.turnip_download_failed))
                }
                if (!asset.sha256.equals(Hashes.sha256(part), ignoreCase = true)) {
                    throw IOException(context.getString(R.string.turnip_checksum_mismatch))
                }
                if (!current()) throw IOException("Driver source changed while downloading")
                val archive = File.createTempFile("turnip-", ".zip", context.cacheDir)
                try {
                    Files.move(part.toPath(), archive.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    archive
                } catch (error: IOException) {
                    archive.delete()
                    throw error
                }
            } finally {
                if (!resume) Downloader.clearPartial(part)
            }
        }
    }

    private fun downloads(context: Context): JSONObject =
        runCatching { JSONObject(prefs(context).getString(KEY_DOWNLOADS, "{}")!!) }.getOrDefault(JSONObject())

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
