package com.droiddeck.launcher.runtime

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.Downloader
import com.droiddeck.launcher.stores.Store
import org.json.JSONArray
import org.json.JSONObject

object RecompCatalog {
    private const val TAG = "RecompCatalog"
    const val SCHEMA = 1
    const val CATALOG_URL = "https://raw.githubusercontent.com/Droid-Deck/DroidDeck-Components/main/recomps.json"
    const val BUNDLED = "recomps/catalog.json"

    enum class Platform(val key: String) {
        LINUX_ARM64("linux-arm64"), LINUX_X64("linux-x64"), WINDOWS_X64("windows-x64"), ANDROID("android");

        companion object {
            fun of(key: String) = entries.firstOrNull { it.key == key }
        }
    }

    // Native arm64 Linux first, then an Android APK, then x86-64 Linux through FEX, then Windows through Proton.
    val PREFERENCE = listOf(Platform.LINUX_ARM64, Platform.ANDROID, Platform.LINUX_X64, Platform.WINDOWS_X64)

    const val SOURCE_DROIDDECK = "droiddeck"
    const val SOURCE_RECOMP_LAUNCHER = "recomp-launcher"
    const val SOURCE_RECOMPA = "recompa"

    class Build(
        val platform: Platform, val asset: Regex, val entry: String, val args: List<String>, val inData: Boolean,
        val file: String? = null, val sha256: String? = null, val url: String? = null,
        val pkg: String? = null, val signer: String? = null,
    )

    enum class DataKind { STORE, ROM, DUMP, NONE }

    class StoreRef(val store: Store, val id: String)

    class Data(
        val kind: DataKind, val label: String, val stores: List<StoreRef>, val probe: String?,
        val sha1: List<String>, val note: String,
    )

    class Entry(
        val id: String, val name: String, val game: String, val origin: String, val type: String,
        val repo: String, val license: String, val homepage: String, val art: String?,
        val builds: List<Build>, val data: Data, val prerelease: Boolean,
        val tag: String? = null, val published: String = "",
        val sources: List<String> = listOf(SOURCE_DROIDDECK), val popularity: Long = 0, val setup: String? = null,
        val androidTag: String? = null, val androidPublished: String = "",
    ) {
        fun build(platform: Platform) = builds.firstOrNull { it.platform == platform }

        fun preferred(): Build? = PREFERENCE.firstNotNullOfOrNull { build(it) }

        fun tagFor(platform: Platform) = if (platform == Platform.ANDROID) androidTag ?: tag else tag

        fun publishedFor(platform: Platform) = if (platform == Platform.ANDROID && androidTag != null) androidPublished else published

        val android get() = build(Platform.ANDROID)
    }

    @Volatile private var cached: List<Entry>? = null

    fun load(context: Context, refresh: Boolean = false): List<Entry> {
        if (!refresh) cached?.let { return it }
        val remote = Downloader.downloadString(CATALOG_URL)?.let { parse(it) }?.takeIf { it.isNotEmpty() }
        val list = remote ?: bundled(context)
        cached = list
        return list
    }

    fun bundled(context: Context): List<Entry> =
        runCatching { context.assets.open(BUNDLED).use { it.readBytes().decodeToString() } }.getOrNull()?.let { parse(it) }.orEmpty()

    fun parse(body: String): List<Entry>? = try {
        val json = JSONObject(body)
        if (json.optInt("schema", 0) > SCHEMA) {
            Log.w(TAG, "catalog schema ${json.optInt("schema")} is newer than $SCHEMA")
            null
        } else {
            val arr = json.getJSONArray("recomps")
            (0 until arr.length()).mapNotNull { i -> runCatching { entry(arr.getJSONObject(i)) }.onFailure { Log.w(TAG, "entry $i: $it") }.getOrNull() }
                .distinctBy { it.id }
        }
    } catch (e: Exception) {
        Log.w(TAG, "catalog: $e"); null
    }

    private fun strings(arr: JSONArray?): List<String> = (0 until (arr?.length() ?: 0)).map { arr!!.getString(it) }

    private fun entry(o: JSONObject): Entry {
        val id = o.getString("id")
        require(Regex("[a-z0-9][a-z0-9-]{0,47}").matches(id)) { "bad id $id" }
        val repo = o.getString("repo")
        require(Regex("[\\w.-]+/[\\w.-]+").matches(repo)) { "bad repo $repo" }
        val builds = o.optJSONObject("builds")?.let { b ->
            b.keys().asSequence().mapNotNull { key ->
                val platform = Platform.of(key) ?: return@mapNotNull null
                val spec = b.getJSONObject(key)
                Build(platform, Regex(spec.getString("asset"), RegexOption.IGNORE_CASE),
                    spec.optString("entry").takeIf { '/' !in it && it != "." && it != ".." }.orEmpty(), strings(spec.optJSONArray("args")),
                    spec.optString("workdir") == "data",
                    spec.optString("file").takeIf { it.isNotEmpty() && '/' !in it && it != "." && it != ".." },
                    spec.optString("sha256").lowercase().takeIf { Regex("[0-9a-f]{64}").matches(it) },
                    spec.optString("url").takeIf { it.startsWith("https://") },
                    spec.optString("package").takeIf { Regex("[A-Za-z][\\w]*(\\.[A-Za-z][\\w]*)+").matches(it) },
                    spec.optString("signer").lowercase().takeIf { Regex("[0-9a-f]{64}").matches(it) })
            }.toList()
        }.orEmpty()
        val d = o.optJSONObject("data") ?: JSONObject()
        val kind = runCatching { DataKind.valueOf(d.optString("kind", "none").uppercase()) }.getOrDefault(DataKind.NONE)
        val stores = d.optJSONArray("stores")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val s = arr.getJSONObject(i)
                val store = Store.entries.firstOrNull { it.name.equals(s.getString("store"), ignoreCase = true) } ?: return@mapNotNull null
                StoreRef(store, s.getString("id"))
            }
        }.orEmpty()
        return Entry(
            id, o.getString("name"), o.optString("game", o.getString("name")), o.optString("origin"), o.optString("type", "recomp"),
            repo, o.optString("license"), o.optString("homepage", "https://github.com/$repo"), o.optString("art").takeIf { it.startsWith("https://") },
            builds,
            Data(kind, d.optString("label"), stores, d.optString("probe").takeIf { it.isNotEmpty() && ".." !in it && !it.startsWith("/") },
                strings(d.optJSONArray("sha1")).map { it.lowercase() }, d.optString("note")),
            o.optBoolean("prerelease", false),
            o.optJSONObject("release")?.optString("tag")?.takeIf { it.isNotEmpty() },
            o.optJSONObject("release")?.optString("published").orEmpty(),
            strings(o.optJSONArray("sources")).ifEmpty { listOf(SOURCE_DROIDDECK) },
            o.optLong("popularity", 0),
            o.optString("setup").takeIf { it.isNotEmpty() },
            o.optJSONObject("android_release")?.optString("tag")?.takeIf { it.isNotEmpty() },
            o.optJSONObject("android_release")?.optString("published").orEmpty(),
        )
    }
}
