package com.droiddeck.launcher.nexus

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Which Nexus Mods game a Steam game is. Nexus lists no store ids, so it goes by a table and then by name. */
object NexusGames {
    data class Game(val id: Int, val domain: String, val name: String)

    // Steam names that differ from the Nexus name, and games whose name matches more than one Nexus entry.
    private val KNOWN = mapOf(
        489830L to "skyrimspecialedition", 72850L to "skyrim", 377160L to "fallout4", 22380L to "newvegas",
        22300L to "fallout3", 22330L to "oblivion", 2623190L to "oblivionremastered", 22320L to "morrowind",
        1716740L to "starfield", 1091500L to "cyberpunk2077", 292030L to "witcher3", 1086940L to "baldursgate3",
        413150L to "stardewvalley", 250900L to "thebindingofisaacrebirth", 1245620L to "eldenring", 374320L to "darksouls3",
        814380L to "sekiro", 582010L to "monsterhunterworld", 2246340L to "monsterhunterwilds", 1174180L to "reddeadredemption2",
        271590L to "gta5", 105600L to "terraria", 892970L to "valheim", 1145360L to "hades", 1145350L to "hades2",
        108600L to "projectzomboid", 1222670L to "thesims4", 1328670L to "masseffectlegendaryedition", 239140L to "dyinglight",
        534380L to "dyinglight2", 264710L to "subnautica", 526870L to "satisfactory", 990080L to "hogwartslegacy",
        2358720L to "blackmythwukong", 1903340L to "clairobscurexpedition33", 367520L to "hollowknight", 646570L to "slaythespire",
    )

    /** How a lookup ended: [game] is null when Nexus has no such game; [failed] when Nexus could not be asked, so it is worth asking again. */
    data class Lookup(val game: Game?, val failed: Boolean = false)

    private class Cached(val game: Game?, val at: Long)

    private val cache = HashMap<Long, Cached>()

    private fun file(context: Context) = File(context.filesDir, "nexus/games.json")

    private const val MISS_MS = 7L * 24 * 3600 * 1000

    /**
     * The Nexus game for [appId] (a Steam app id, or a store game's id), named [steamName]. A game Nexus lacks is asked
     * about again after a week, as Nexus adds games; a lookup that fails on the network is not remembered at all.
     */
    @Synchronized
    fun find(context: Context, appId: Long, steamName: String, now: Long = System.currentTimeMillis()): Lookup {
        cache[appId]?.let { c -> if (c.game != null || now - c.at < MISS_MS) return Lookup(c.game) }
        val saved = runCatching { JSONObject(file(context).readText()) }.getOrDefault(JSONObject())
        saved.optJSONObject(appId.toString())?.let { g ->
            if (g.has("id")) return Lookup(Game(g.getInt("id"), g.getString("domain"), g.getString("name")).also { cache[appId] = Cached(it, now) })
            val missed = g.optLong("missed")
            if (now - missed < MISS_MS) return Lookup(null).also { cache[appId] = Cached(null, missed) }
        }
        val found = try {
            KNOWN[appId]?.let(::lookupDomain) ?: candidates(steamName).firstNotNullOfOrNull(::byName)
        } catch (e: Exception) {
            return Lookup(null, failed = true)
        }
        cache[appId] = Cached(found, now)
        saved.put(appId.toString(), if (found == null) JSONObject().put("missed", now)
            else JSONObject().put("id", found.id).put("domain", found.domain).put("name", found.name))
        file(context).also { it.parentFile?.mkdirs() }.writeText(saved.toString())
        return Lookup(found)
    }

    /** Names to try for a Steam title: as it is, without trademark marks, and either side of a colon (series and subtitle). */
    internal fun candidates(steamName: String): List<String> {
        val plain = steamName.replace(Regex("[™®©]"), "").replace(Regex("\\s+"), " ").trim()
        return listOfNotNull(
            plain, plain.substringAfter(": ", "").ifEmpty { null }, plain.substringBefore(": ").takeIf { it != plain },
            plain.removePrefix("The ").takeIf { it != plain },
        ).distinct()
    }

    fun byDomain(domain: String): Game? = runCatching { lookupDomain(domain) }.getOrNull()

    private fun lookupDomain(domain: String): Game? =
        NexusApi.graphql("query(\$d: String) { game(domainName: \$d) { id domainName name } }", JSONObject().put("d", domain))
            .optJSONObject("game")?.let { Game(it.getInt("id"), it.getString("domainName"), it.getString("name")) }

    private fun byName(name: String): Game? {
        val filter = JSONObject().put("name", org.json.JSONArray().put(JSONObject().put("value", name).put("op", "EQUALS")))
        return NexusApi.graphql("query(\$f: GamesSearchFilter) { games(filter: \$f, count: 1) { nodes { id domainName name } } }", JSONObject().put("f", filter))
            .getJSONObject("games").getJSONArray("nodes").optJSONObject(0)
            ?.let { Game(it.getInt("id"), it.getString("domainName"), it.getString("name")) }
    }
}
