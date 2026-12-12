package com.droiddeck.launcher.gameport

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

// The Steam games that ship a native Android build, read from the public catalog of the GamePort project
// (gameport-project/gameport-catalog). DroidDeck keeps no list of its own: the file is cached and revalidated with its ETag.
object GamePortCatalog {
    private const val TAG = "GamePortCatalog"
    const val URL = "https://raw.githubusercontent.com/gameport-project/gameport-catalog/main/v1/catalog.json"
    const val SITE = "https://gameport-project.github.io/"
    private const val MAX_AGE_MS = 3L * 60 * 60 * 1000

    // [vrMode] is "none" (a flat game), "supported" (plays flat or in a headset) or "only" (needs a headset).
    class Game(
        val appId: Int, val name: String, val type: String, val vrMode: String, val ready: Boolean, val installable: Boolean,
        val cover: String?, val banner: String?, val developer: String, val release: String, val updated: String,
        val reviewPercent: Int, val controller: String?, val installBytes: Long, val downloadBytes: Long, val store: String,
    ) {
        val flat: Boolean get() = vrMode != "only"
        val vr: Boolean get() = vrMode != "none"
        val demo: Boolean get() = type == "demo"
    }

    @Volatile private var cached: List<Game>? = null
    @Volatile private var cachedAt = 0L

    fun cachedGames(): List<Game>? = cached

    // [offline] reads only what an earlier load saved, however old.
    fun load(context: Context, refresh: Boolean = false, offline: Boolean = false): List<Game> {
        if (!refresh) cached?.let { if (offline || System.currentTimeMillis() - cachedAt < MAX_AGE_MS) return it }
        val dir = File(context.filesDir, "gameport").apply { mkdirs() }
        val file = if (offline) File(dir, "catalog.json").takeIf { it.isFile }
            else runCatching { fetch(dir, refresh) }.onFailure { Log.w(TAG, "fetch: $it") }.getOrNull()
        val list = file?.let { f -> runCatching { parse(f.readText()) }.onFailure { Log.w(TAG, "parse: $it") }.getOrNull() }.orEmpty()
        if (list.isNotEmpty() && !offline) {
            cached = list
            cachedAt = System.currentTimeMillis()
        }
        return list.ifEmpty { cached.orEmpty() }
    }

    internal fun parse(text: String): List<Game> {
        val apps = JSONObject(text).getJSONArray("apps")
        return (0 until apps.length()).mapNotNull { i ->
            val o = apps.getJSONObject(i)
            val id = o.optInt("appid")
            val name = o.optString("name")
            if (id <= 0 || name.isBlank()) return@mapNotNull null
            fun str(key: String) = o.optString(key).takeIf { it.isNotBlank() && it != "null" }
            Game(
                appId = id, name = name, type = o.optString("type", "game"), vrMode = o.optString("vrMode", "none"),
                ready = o.optString("android") == "ready", installable = o.optBoolean("installable"),
                cover = str("cover"), banner = str("header") ?: str("banner"),
                developer = o.optJSONArray("developer")?.optString(0).orEmpty(), release = o.optString("release"),
                updated = o.optString("updated"), reviewPercent = o.optInt("reviewPercent", -1),
                controller = str("controller"), installBytes = o.optLong("installBytes"), downloadBytes = o.optLong("downloadBytes"),
                store = str("store") ?: "https://store.steampowered.com/app/$id",
            )
        }
    }

    private fun fetch(dir: File, force: Boolean): File? {
        val file = File(dir, "catalog.json")
        val etag = File(dir, "catalog.etag")
        if (!force && file.isFile && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS) return file
        val conn = (URL(URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "DroidDeck")
            if (file.isFile) etag.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }?.let { setRequestProperty("If-None-Match", it) }
        }
        return try {
            when (conn.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> { file.setLastModified(System.currentTimeMillis()); file }
                HttpURLConnection.HTTP_OK -> {
                    val tmp = File(dir, "catalog.json.part")
                    conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    if (runCatching { parse(tmp.readText()).isNotEmpty() }.getOrDefault(false).not()) {
                        tmp.delete()
                        return file.takeIf { it.isFile }
                    }
                    etag.delete()
                    java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    conn.getHeaderField("ETag")?.let { runCatching { etag.writeText(it) } }
                    file
                }
                else -> file.takeIf { it.isFile }
            }
        } finally {
            conn.disconnect()
        }
    }
}
