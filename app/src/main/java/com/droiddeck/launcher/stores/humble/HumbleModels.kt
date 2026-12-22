package com.droiddeck.launcher.stores.humble

import org.json.JSONArray
import org.json.JSONObject

/** One entry of the account's Humble library. [itemId] addresses its page and links; [contentId] is the product. */
internal class HumbleEntry(
    val itemId: String,
    val contentId: String,
    val title: String,
    val subTitle: String,
    val type: String,
    val image: String,
    val raw: JSONObject,
) {
    companion object {
        fun from(o: JSONObject?): HumbleEntry? {
            if (o == null) return null
            val delivery = o.optJSONArray("deliveryMethods")
            val methods = if (delivery == null) emptyList() else (0 until delivery.length()).map { delivery.optString(it) }
            if (o.optString("type") != "download_drm_free" && "download" !in methods) return null
            val itemId = o.optString("id").ifBlank { return null }
            return HumbleEntry(
                itemId = itemId,
                contentId = o.optString("contentId").ifBlank { itemId },
                title = o.optString("title").trim().ifBlank { return null },
                subTitle = o.optString("subTitle").takeUnless { it == "\$undefined" }.orEmpty(),
                type = o.optString("type"),
                image = image(o),
                raw = o,
            )
        }

        /** The entry's art, whichever of Humble's image fields it carries. */
        fun image(o: JSONObject): String {
            for (key in listOf("titleImageUrl", "tileImage", "image", "imageUrl", "thumbnail", "icon", "iconUrl", "logo")) {
                val v = o.optString(key)
                if (v.startsWith("https://")) return v
                o.optJSONObject(key)?.let { nested -> for (k in nested.keys()) nested.optString(k).takeIf { it.startsWith("https://") }?.let { return it } }
            }
            return ""
        }
    }
}

internal class HumbleFile(val name: String, val size: Long, val md5: String, val web: String) {
    /** The archive or installer name the link points at. */
    val filename: String get() = web.substringBefore('?').substringAfterLast('/').ifBlank { name }

    fun toJson(): JSONObject = JSONObject().put("name", name).put("size", size).put("md5", md5).put("web", web)

    companion object {
        fun from(o: JSONObject?): HumbleFile? {
            if (o == null) return null
            val web = o.optJSONObject("url")?.optString("web").orEmpty().ifBlank { o.optString("web") }
            if (web.isBlank()) return null
            return HumbleFile(o.optString("name"), o.optLong("fileSize", o.optLong("size")), o.optString("md5"), web)
        }
    }
}

/** One platform's downloads of a library entry. [platform] is windows, linux, osx or Humble's own word for anything else. */
internal class HumbleVariant(val id: String, val key: String, val platform: String, val files: List<HumbleFile>) {
    val game: Boolean get() = platform in GAME_PLATFORMS
    val installable: Boolean get() = platform in INSTALLABLE

    fun toJson(): JSONObject = JSONObject().put("id", id).put("key", key).put("platform", platform).put("files", JSONArray(files.map { it.toJson() }))

    companion object {
        val GAME_PLATFORMS = setOf("windows", "linux", "osx", "android")
        val INSTALLABLE = setOf("windows", "linux")

        fun platform(raw: String): String = when (raw.lowercase()) {
            "mac", "osx", "macos" -> "osx"
            "windows", "win" -> "windows"
            "linux" -> "linux"
            else -> raw.lowercase()
        }

        fun from(o: JSONObject?): HumbleVariant? {
            if (o == null) return null
            val structs = o.optJSONArray("downloadStruct") ?: o.optJSONArray("files")
            val files = if (structs == null) emptyList() else (0 until structs.length()).mapNotNull { HumbleFile.from(structs.optJSONObject(it)) }
            if (files.isEmpty()) return null
            return HumbleVariant(o.optString("id"), o.optString("key"), platform(o.optString("platform")), files)
        }

        fun fromItem(item: JSONObject?): List<HumbleVariant> {
            val groups = item?.optJSONObject("entitlements")?.optJSONArray("downloads") ?: return emptyList()
            val out = ArrayList<HumbleVariant>()
            for (i in 0 until groups.length()) {
                val variants = groups.optJSONObject(i)?.optJSONArray("downloads") ?: continue
                for (j in 0 until variants.length()) from(variants.optJSONObject(j))?.let(out::add)
            }
            return out
        }

        fun encode(list: List<HumbleVariant>): String = JSONArray(list.map { it.toJson() }).toString()

        fun decode(text: String?): List<HumbleVariant> {
            val array = runCatching { JSONArray(text.orEmpty()) }.getOrNull() ?: return emptyList()
            return (0 until array.length()).mapNotNull { from(array.optJSONObject(it)) }
        }
    }
}

/** One installable file: what the version picker lists and what an install records. */
internal class HumbleBuild(val variant: HumbleVariant, val file: HumbleFile) {
    val platform: String get() = variant.platform
    val installable: Boolean get() = variant.installable
    val id: String get() = variant.key + "|" + file.web
}

internal object HumbleBuilds {
    private val LINUX_ORDER = listOf(".tar.gz", ".tgz", ".tar.xz", ".tar.bz2", ".tar", ".zip", ".sh", ".run", ".bin", ".appimage", ".deb")
    private val WINDOWS_ORDER = listOf(".zip", ".7z", ".rar", ".exe", ".msi")

    fun all(variants: List<HumbleVariant>): List<HumbleBuild> =
        variants.filter { it.game }.flatMap { v -> v.files.map { HumbleBuild(v, it) } }
            .sortedWith(compareBy<HumbleBuild> { rank(it.platform) }.thenBy { fileRank(it) })

    private fun rank(platform: String): Int = when (platform) {
        "windows" -> 0
        "linux" -> 1
        "osx" -> 2
        else -> 3
    }

    private fun fileRank(build: HumbleBuild): Int {
        val name = build.file.filename.lowercase()
        val order = if (build.platform == "linux") LINUX_ORDER else WINDOWS_ORDER
        val at = order.indexOfFirst { name.endsWith(it) }
        val bits = if (name.contains("32") && !name.contains("64")) 1 else 0
        return (if (at < 0) order.size else at) * 2 + bits
    }

    /** The build an install with no choice takes: Windows first, as every DroidDeck store does, then Linux. */
    fun preferred(variants: List<HumbleVariant>): HumbleBuild? = all(variants).firstOrNull { it.installable }

    fun byId(variants: List<HumbleVariant>, id: String): HumbleBuild? = all(variants).firstOrNull { it.id == id }

    /** The build that replaces an installed one: the same variant and file name, else the platform's preferred file. */
    fun successor(variants: List<HumbleVariant>, platform: String, variantKey: String, fileName: String): HumbleBuild? {
        val builds = all(variants).filter { it.installable && it.platform == platform }
        return builds.firstOrNull { it.variant.key == variantKey && it.file.name == fileName }
            ?: builds.firstOrNull { it.file.name == fileName }
            ?: builds.firstOrNull { it.variant.key == variantKey }
            ?: builds.firstOrNull()
    }

    fun hasGame(variants: List<HumbleVariant>): Boolean = variants.any { it.game }

    fun platforms(variants: List<HumbleVariant>): List<String> = variants.filter { it.game }.map { it.platform }.distinct()
}
