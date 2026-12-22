package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object ProtonDefault {
    private const val TAG = "ProtonDefault"
    private const val DIR = "root/.local/share/droiddeck-compat"
    private const val GAMES = "games.json"
    private const val BUILDS = "builds.json"

    data class Tool(val name: String, val display: String, val dir: String, val valve: Boolean)
    data class Request(val seq: Long, val valve: Boolean, val dir: String, val automatic: Boolean = false)
    data class State(val default: String?, val applied: Long, val live: Boolean, val pending: String?, val tools: List<Tool>,
                     val source: String? = null)
    data class GameChoice(val valve: Boolean, val dir: String)

    enum class Outcome { LIVE, NEXT_START, NOT_RUNNABLE }

    private fun dir(context: Context) = File(LinuxRuntime.rootDir(context), DIR)

    internal fun parseState(text: String?): State {
        val o = runCatching { JSONObject(text ?: "") }.getOrNull() ?: return State(null, 0, false, null, emptyList())
        val tools = o.optJSONArray("tools")
        return State(
            default = o.optString("default").ifEmpty { null },
            applied = o.optLong("applied", 0),
            live = o.optBoolean("live", false),
            pending = o.optString("pending").ifEmpty { null },
            tools = (0 until (tools?.length() ?: 0)).mapNotNull { i ->
                tools?.optJSONObject(i)?.let { t ->
                    Tool(t.optString("name"), t.optString("display"), t.optString("dir"), t.optBoolean("valve"))
                }?.takeIf { it.name.isNotEmpty() }
            },
            source = o.optString("source").ifEmpty { null },
        )
    }

    internal fun parseRequest(text: String?): Request? {
        val o = runCatching { JSONObject(text ?: "") }.getOrNull() ?: return null
        val seq = o.optLong("seq", 0)
        val dir = o.optString("dir")
        return if (seq > 0 && dir.isNotEmpty()) Request(seq, o.optBoolean("valve"), dir, o.optBoolean("automatic")) else null
    }

    internal fun chosen(state: State, request: Request?): Pair<Boolean, String>? {
        if (request != null && request.seq > state.applied) return request.valve to request.dir
        val tool = state.tools.firstOrNull { it.name == state.default } ?: return null
        return tool.valve to tool.dir
    }

    internal fun runnable(state: State, proton: ComponentsManager.Proton): Boolean =
        !ProtonExtras.registrationPending(proton.dir) && listed(state, GameChoice(proton.valve, proton.dir.name))

    /** The guest resolves a pick against the tools it lists; before it has listed any, nothing counts as missing. */
    internal fun listed(state: State, choice: GameChoice): Boolean =
        state.tools.isEmpty() || state.tools.any { it.valve == choice.valve && it.dir == choice.dir }

    private fun read(file: File): String? = runCatching { file.readText() }.getOrNull()

    fun state(context: Context): State = parseState(read(File(dir(context), "state.json")))

    fun selectedId(context: Context, protons: List<ComponentsManager.Proton>): String? {
        val d = dir(context)
        val pick = chosen(parseState(read(File(d, "state.json"))), parseRequest(read(File(d, "request.json")))) ?: return null
        return protons.firstOrNull { it.valve == pick.first && it.dir.name == pick.second }?.id
    }

    internal fun parseGames(text: String?): Map<String, GameChoice?> {
        val root = runCatching { JSONObject(text ?: "") }.getOrNull() ?: return emptyMap()
        if (root.optInt("version", 0) != 1) return emptyMap()
        val games = root.optJSONObject("games") ?: return emptyMap()
        return buildMap {
            games.keys().forEach { id ->
                if (!GameEnvironment.validScope(id)) return@forEach
                if (games.isNull(id)) {
                    put(id, null)
                } else {
                    val value = games.optJSONObject(id) ?: return@forEach
                    val gameDir = value.optString("dir")
                    val valve = value.opt("valve")
                    if (gameDir.isNotEmpty() && valve is Boolean) put(id, GameChoice(valve, gameDir))
                }
            }
        }
    }

    /** The Proton the default points at now (a newer request first): (Valve tool, folder name). */
    fun defaultChoice(context: Context): Pair<Boolean, String>? {
        val d = dir(context)
        return chosen(parseState(read(File(d, "state.json"))), parseRequest(read(File(d, "request.json"))))
    }

    /** The default (a newer request first) and every game choice; null when a file that exists could not be read. */
    fun choices(context: Context): List<GameChoice?>? {
        val d = dir(context)
        val texts = listOf("state.json", "request.json", GAMES).map { name ->
            File(d, name).let { f -> if (Files.notExists(f.toPath())) null else read(f) ?: return null }
        }
        val default = chosen(parseState(texts[0]), parseRequest(texts[1]))?.let { GameChoice(it.first, it.second) }
        return listOf(default) + parseGames(texts[2]).values
    }

    fun gameChoice(context: Context, scope: String): GameChoice? =
        parseGames(read(File(dir(context), GAMES)))[scope]

    /** A request to follow the default (a null choice) counts too. */
    fun hasGameRequest(context: Context, scope: String): Boolean =
        scope in parseGames(read(File(dir(context), GAMES)))

    fun gameSelectedId(context: Context, scope: String, protons: List<ComponentsManager.Proton>): String? {
        val pick = gameChoice(context, scope) ?: return null
        return protons.firstOrNull { it.valve == pick.valve && it.dir.name == pick.dir }?.id
    }

    internal fun nextSeq(now: Long, state: State, previous: Request?): Long =
        maxOf(now, state.applied + 1, (previous?.seq ?: 0) + 1)

    @Synchronized
    fun request(context: Context, proton: ComponentsManager.Proton): Outcome {
        val state = state(context)
        if (!runnable(state, proton)) return Outcome.NOT_RUNNABLE
        val d = dir(context)
        val seq = nextSeq(System.currentTimeMillis(), state, parseRequest(read(File(d, "request.json"))))
        writeRequest(d, Request(seq, proton.valve, proton.dir.name))
        val tool = state.tools.firstOrNull { it.valve == proton.valve && it.dir == proton.dir.name }
        return if (SessionState.running && state.live && (tool == null || state.pending != tool.name)) Outcome.LIVE else Outcome.NEXT_START
    }

    private fun writeRequest(d: File, request: Request) {
        val body = JSONObject().put("seq", request.seq).put("valve", request.valve).put("dir", request.dir)
        if (request.automatic) body.put("automatic", true)
        replace(d, "request.json", body)
    }

    fun buildsPublished(context: Context): Boolean = File(dir(context), BUILDS).exists()

    fun writeBuilds(context: Context, dirs: List<String>) {
        val body = JSONObject().put("dirs", JSONArray(dirs))
        val current = runCatching { JSONObject(File(dir(context), BUILDS).readText()).toString() }.getOrNull()
        if (current != body.toString()) replace(dir(context), BUILDS, body)
    }

    private fun replace(d: File, name: String, body: JSONObject) {
        val staged = File(d, "$name.staged")
        try {
            d.mkdirs()
            staged.writeText(body.toString(1) + "\n")
            Files.move(staged.toPath(), File(d, name).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            staged.delete()
            Log.w(TAG, "could not write $name", e)
            throw e
        }
    }

    // The default that names a tool an update replaces moves to the new one, as the per-game picks do: otherwise the guest
    // no longer finds it and falls back to DroidDeck-Proton.
    internal fun movedDefault(
        state: State, request: Request?, from: Set<String>, to: String, now: Long, officialArm64: Boolean = false,
    ): Request? {
        val (valve, dir) = chosen(state, request) ?: return null
        if (valve || dir !in from) return null
        // Carry the successor across interruption without turning an automatic default into a user pick.
        val automatic = request?.takeIf { it.seq > state.applied }?.automatic
            ?: (state.source != "app" && state.source != "steam")
        return Request(nextSeq(now, state, request), false, to, officialArm64 && automatic)
    }

    @Synchronized
    fun moveDefault(context: Context, from: Set<String>, to: String, officialArm64: Boolean = false) {
        val d = dir(context)
        val moved = movedDefault(
            state(context), parseRequest(read(File(d, "request.json"))), from, to, System.currentTimeMillis(), officialArm64,
        ) ?: return
        writeRequest(d, moved)
    }

    // DroidDeck-Bionic keeps one build. A default naming another one moves to the installed build: an app from before
    // updates carried the default over left it, or the guest fell back to its own tool when that build was gone (the
    // request the app last wrote still names it).
    internal fun bionicDefault(state: State, request: Request?, prefix: String, newest: String, now: Long): Request? {
        val current = chosen(state, request)
        val stale = when {
            current != null && !current.first && current.second.startsWith(prefix) -> current.second
            state.source == "fallback" && request != null && !request.valve && request.dir.startsWith(prefix) -> request.dir
            else -> return null
        }
        return if (stale == newest) null else Request(nextSeq(now, state, request), false, newest)
    }

    /** The default and the per-game picks that name a DroidDeck-Bionic build other than [newest] move to it. */
    @Synchronized
    fun keepBionicCurrent(context: Context, prefix: String, newest: String) {
        val d = dir(context)
        bionicDefault(state(context), parseRequest(read(File(d, "request.json"))), prefix, newest, System.currentTimeMillis())
            ?.let { writeRequest(d, it) }
        editGames(d) { games ->
            val stale = games.values.filterNotNull().filter { !it.valve && it.dir.startsWith(prefix) && it.dir != newest }.map { it.dir }.toSet()
            movedGames(games, stale, newest)
        }
    }

    internal fun movedGames(choices: Map<String, GameChoice?>, from: Set<String>, to: String): Map<String, GameChoice?>? {
        if (choices.values.none { it != null && !it.valve && it.dir in from }) return null
        return choices.mapValues { (_, choice) -> if (choice != null && !choice.valve && choice.dir in from) GameChoice(false, to) else choice }
    }

    @Synchronized
    fun moveGames(context: Context, from: Set<String>, to: String) {
        editGames(dir(context)) { movedGames(it, from, to) }
    }

    private inline fun editGames(d: File, edit: (Map<String, GameChoice?>) -> Map<String, GameChoice?>?): Boolean {
        d.mkdirs()
        // The guest uses lockf on the same stable file. Both writers replace games.json by rename.
        RandomAccessFile(File(d, "games.lock"), "rw").use { file ->
            file.channel.lock().use {
                val choices = edit(parseGames(read(File(d, GAMES)))) ?: return false
                writeGames(d, choices)
                return true
            }
        }
    }

    private fun writeGames(d: File, choices: Map<String, GameChoice?>) {
        val games = JSONObject()
        choices.forEach { (id, choice) ->
            games.put(id, choice?.let { JSONObject().put("valve", it.valve).put("dir", it.dir) } ?: JSONObject.NULL)
        }
        val staged = File(d, "$GAMES.staged")
        try {
            staged.writeText(JSONObject().put("version", 1).put("games", games).toString(1) + "\n")
            Files.move(staged.toPath(), File(d, GAMES).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            staged.delete()
            Log.w(TAG, "could not write the per-game Proton request", e)
            throw e
        }
    }

    /** Writes a follow-the-default request only when the game has none, so a pick saved meanwhile is kept. */
    @Synchronized
    fun requestDefaultIfAbsent(context: Context, scope: String): Boolean {
        require(GameEnvironment.validScope(scope))
        return editGames(dir(context)) { if (scope in it) null else it + (scope to null) }
    }

    @Synchronized
    fun requestGame(context: Context, scope: String, proton: ComponentsManager.Proton?): Outcome {
        require(GameEnvironment.validScope(scope))
        val choice = proton?.let { GameChoice(it.valve, it.dir.name) }
        editGames(dir(context)) { it + (scope to choice) }
        val state = state(context)
        val tool = proton?.let { selected -> state.tools.firstOrNull { it.valve == selected.valve && it.dir == selected.dir.name } }
        return if (SessionState.running && state.live && (proton == null || tool != null && state.pending != tool.name)) {
            Outcome.LIVE
        } else {
            Outcome.NEXT_START
        }
    }
}
