package com.droiddeck.launcher.nexus

import org.json.JSONArray
import org.json.JSONObject

/** Browsing Nexus Mods through GraphQL v2, which needs no account. Adult mods are left out unless asked for. */
object NexusMods {
    enum class Sort(val field: String) { POPULAR("endorsements"), DOWNLOADS("downloads"), UPDATED("updatedAt"), NEW("createdAt") }

    data class Mod(
        val gameId: Int, val modId: Int, val name: String, val author: String, val summary: String, val version: String,
        val endorsements: Int, val downloads: Int, val thumbnail: String?, val picture: String?, val adult: Boolean = false,
    )

    data class Page(val mods: List<Mod>, val total: Int)

    data class File(
        val fileId: Int, val name: String, val version: String, val category: String, val size: Long, val date: Long,
        val description: String,
    ) {
        val current: Boolean get() = category == "MAIN" || category == "OPTIONAL" || category == "UPDATE" || category == "MISCELLANEOUS"
    }

    private const val FIELDS = "modId gameId name author summary version endorsements downloads thumbnailUrl pictureUrl adultContent"

    private fun value(v: Any) = JSONArray().put(JSONObject().put("value", v))

    internal fun filter(game: NexusGames.Game, query: String, adult: Boolean = false): JSONObject {
        val filter = JSONObject().put("gameDomainName", value(game.domain))
        if (!adult) filter.put("adultContent", value(false))
        val id = modLink(query)
        // Nexus takes ids here as strings, and refuses a mod id without a game id.
        if (id != null) filter.put("gameId", value(game.id.toString())).put("modId", value(id.toString()))
        else if (query.isNotBlank()) filter.put("nameStemmed", value(query.trim()))
        return filter
    }

    fun search(game: NexusGames.Game, query: String, sort: Sort, offset: Int = 0, count: Int = 30, adult: Boolean = false): Page {
        val filter = filter(game, query, adult)
        // Nexus ranks stemmed matches by relevance poorly ("skse" puts SKSE64 nowhere near the top); the chosen order serves better.
        val order = JSONArray().put(JSONObject().put(sort.field, JSONObject().put("direction", "DESC")))
        val data = NexusApi.graphql(
            "query(\$f: ModsFilter, \$s: [ModsSort!], \$o: Int, \$c: Int) { mods(filter: \$f, sort: \$s, offset: \$o, count: \$c) { totalCount nodes { $FIELDS } } }",
            JSONObject().put("f", filter).put("s", order).put("o", offset).put("c", count),
        ).getJSONObject("mods")
        val nodes = data.getJSONArray("nodes")
        return Page((0 until nodes.length()).map { mod(nodes.getJSONObject(it)) }, data.optInt("totalCount"))
    }

    /** The mod number in a pasted Nexus link or typed on its own, so a search can go straight to it. */
    internal fun modLink(query: String): Int? {
        val q = query.trim()
        q.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        return Regex("nexusmods\\.com/[^/\\s]+/mods/(\\d+)").find(q)?.groupValues?.get(1)?.toIntOrNull()
    }

    data class Detail(val mod: Mod, val description: String, val files: List<File>)

    fun detail(gameId: Int, modId: Int): Detail {
        val data = NexusApi.graphql(
            "query(\$g: ID!, \$m: ID!) { mod(gameId: \$g, modId: \$m) { $FIELDS description } " +
                "modFiles(gameId: \$g, modId: \$m) { fileId name version category sizeInBytes date description } }",
            JSONObject().put("g", gameId.toString()).put("m", modId.toString()),
        )
        val mod = data.getJSONObject("mod")
        return Detail(mod(mod), plainText(mod.optString("description")), files(data.getJSONArray("modFiles")))
    }

    fun files(gameId: Int, modId: Int): List<File> = files(
        NexusApi.graphql(
            "query(\$g: ID!, \$m: ID!) { modFiles(gameId: \$g, modId: \$m) { fileId name version category sizeInBytes date description } }",
            JSONObject().put("g", gameId.toString()).put("m", modId.toString()),
        ).getJSONArray("modFiles"),
    )

    private fun files(array: JSONArray): List<File> = (0 until array.length()).map { i ->
        val f = array.getJSONObject(i)
        File(
            f.getInt("fileId"), f.optString("name"), f.optString("version"), f.optString("category"),
            f.optString("sizeInBytes").toLongOrNull() ?: 0L, f.optLong("date"), plainText(f.optString("description")),
        )
    }.sortedWith(compareBy<File>({ order(it.category) }, { -it.date }))

    private fun order(category: String) = listOf("MAIN", "UPDATE", "OPTIONAL", "MISCELLANEOUS", "OLD_VERSION", "ARCHIVED", "REMOVED")
        .indexOf(category).let { if (it < 0) 99 else it }

    private fun mod(o: JSONObject) = Mod(
        o.optInt("gameId"), o.getInt("modId"), o.optString("name"), o.optString("author"), plainText(o.optString("summary")),
        o.optString("version"), o.optInt("endorsements"), o.optInt("downloads"),
        o.optString("thumbnailUrl").ifEmpty { null }, o.optString("pictureUrl").ifEmpty { null }, o.optBoolean("adultContent"),
    )

    /** Nexus text is BBCode mixed with HTML line breaks; this keeps the words and the paragraphs. */
    internal fun plainText(text: String): String = text
        .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
        .replace(Regex("\\[url=([^\\]]*)\\]"), "")
        .replace(Regex("\\[/?[a-zA-Z*]+(=[^\\]]*)?\\]"), "")
        .replace(Regex("<[^>]+>"), "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ")
        .replace(Regex("[ \\t]+\\n"), "\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()
}
