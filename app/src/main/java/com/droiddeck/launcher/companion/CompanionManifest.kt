package com.droiddeck.launcher.companion

import org.json.JSONArray
import org.json.JSONObject

/** `companion.json` at the root of a `.ddcompanion` package. */
data class CompanionManifest(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val steamApps: List<Long>,
    val page: String,
    val link: Link?,
    val install: Install,
    val permissions: Set<String>,
    val minDroidDeck: String?,
    val requires: List<Need> = emptyList(),
) {
    /**
     * A mod the package needs that it cannot ship, found on Nexus Mods as [domain]/mods/[modId]: the newest main, optional
     * or miscellaneous file (never an update file) whose name contains [file]. Any path in [present] existing in the game folder means it is installed already.
     */
    data class Need(val name: String, val domain: String, val modId: Int, val file: String?, val present: List<String>)

    enum class Transport { TCP, WS }
    enum class Framing { LINES }

    /** How DroidDeck reaches the mod running in the game. [listen] means DroidDeck is the server. */
    /**
     * With [token], DroidDeck keeps a secret for the package and gives it to the game in `DROIDDECK_COMPANION_TOKEN` and
     * wherever `{token}` appears in its arguments. A listening link then needs it as the mod's first line; a connect link
     * can send it in [hello], the first line DroidDeck writes after connecting.
     */
    data class Link(
        val listen: Boolean, val transport: Transport, val port: Int, val path: String, val framing: Framing,
        val token: Boolean = false, val hello: String? = null,
    )

    data class FileCopy(val from: String, val to: String)

    /**
     * A file fetched at install time and pinned by hash; [unzip] extracts it into [to]. [from] picks a folder inside the
     * zip, or a zip inside the zip (SMAPI ships its files as `internal/windows/install.dat`), and extracts only that.
     */
    data class Download(val url: String, val sha256: String, val to: String, val unzip: Boolean, val ifMissing: String?, val from: String? = null)

    /** A copy of a file already in the game folder, made after the files and downloads (SMAPI's copy of the game's deps.json). */
    data class GameCopy(val from: String, val to: String, val ifMissing: String?)

    data class ExeSwap(val replace: String, val with: String)

    data class Install(
        val files: List<FileCopy> = emptyList(),
        val downloads: List<Download> = emptyList(),
        val copies: List<GameCopy> = emptyList(),
        val exe: ExeSwap? = null,
        val args: List<String> = emptyList(),
        val env: Map<String, String> = emptyMap(),
    ) {
        val changesLaunch: Boolean get() = exe != null || args.isNotEmpty() || env.isNotEmpty()
    }

    fun launchJson(token: String? = null): JSONObject = JSONObject().apply {
        put("id", id)
        install.exe?.let { put("exe", JSONObject().put("replace", it.replace).put("with", it.with)) }
        if (install.args.isNotEmpty()) put("args", JSONArray(install.args.map { if (token != null) it.replace(TOKEN, token) else it }))
        val env = install.env + listOfNotNull(
            token?.let { "DROIDDECK_COMPANION_TOKEN" to it },
            link?.takeIf { token != null }?.let { "DROIDDECK_COMPANION_PORT" to it.port.toString() },
        )
        if (env.isNotEmpty()) put("env", JSONObject(env as Map<*, *>))
    }

    /** Whether enabling the package changes how the game starts, and so needs an entry in the guest's launch file. */
    val changesLaunch: Boolean get() = install.changesLaunch || link?.token == true

    /** Whether a running game only sees the package after a restart: launch changes, or files put in its folder. */
    val needsRestart: Boolean get() = changesLaunch || writesGameFiles

    val writesGameFiles: Boolean get() = install.files.isNotEmpty() || install.downloads.isNotEmpty() || install.copies.isNotEmpty()

    companion object {
        const val FILE = "companion.json"
        const val TOKEN = "{token}"
        const val FORMAT = 1
        const val GAME_FILES_READ = "game-files:read"
        const val COMMANDS = "commands"
        private val KNOWN_PERMISSIONS = setOf(GAME_FILES_READ, COMMANDS)
        private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val LOOPBACK = setOf("127.0.0.1", "localhost")

        fun parse(text: String): CompanionManifest {
            val json = JSONObject(text)
            val format = json.optInt("format", -1)
            require(format == FORMAT) { "Unsupported package format $format" }
            val id = json.getString("id")
            require(ID.matches(id)) { "Package id must be lowercase letters, digits, '.', '_' or '-'" }
            val games = json.getJSONArray("games")
            val steam = (0 until games.length()).map { games.getJSONObject(it).getLong("steam") }
            require(steam.isNotEmpty() && steam.all { it in 1..0xFFFFFFFFL }) { "games needs at least one Steam app id" }
            val page = relative(json.getString("page"), "page")
            require(page.endsWith(".html")) { "page must be an .html file" }
            val permissions = json.optJSONArray("permissions")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
            val unknown = permissions - KNOWN_PERMISSIONS
            require(unknown.isEmpty()) { "Unknown permissions: ${unknown.joinToString()}" }
            return CompanionManifest(
                id = id,
                name = json.getString("name").trim().also { require(it.isNotEmpty() && it.length <= 80) { "name must be 1 to 80 characters" } },
                version = json.getString("version").trim().also { require(it.isNotEmpty() && it.length <= 32) { "version must be 1 to 32 characters" } },
                author = json.optString("author").trim().take(80),
                description = json.optString("description").trim().take(300),
                steamApps = steam,
                page = page,
                link = json.optJSONObject("link")?.let(::link),
                install = json.optJSONObject("install")?.let(::install) ?: Install(),
                permissions = permissions,
                minDroidDeck = json.optString("minDroidDeck").takeIf { it.isNotBlank() },
                requires = json.optJSONArray("requires").objects().map(::need),
            )
        }

        private val NEXUS = Regex("([a-z0-9]+)/(\\d+)")

        private fun need(json: JSONObject): Need {
            val name = json.getString("name").trim()
            require(name.isNotEmpty() && name.length <= 80) { "requires.name must be 1 to 80 characters" }
            val nexus = NEXUS.matchEntire(json.getString("nexus")) ?: throw IllegalArgumentException("requires.nexus must be <game>/<mod id>")
            val present = json.optJSONArray("present")?.let { a -> (0 until a.length()).map { relative(a.getString(it), "requires.present") } }.orEmpty()
            require(present.isNotEmpty()) { "requires.present needs a file that shows the mod is installed" }
            return Need(name, nexus.groupValues[1], nexus.groupValues[2].toInt(), json.optString("file").trim().ifEmpty { null }, present)
        }

        private fun link(json: JSONObject): Link {
            val listen = json.has("listen")
            require(listen != json.has("connect")) { "link needs exactly one of listen or connect" }
            val uri = java.net.URI(json.getString(if (listen) "listen" else "connect"))
            val transport = when (uri.scheme) {
                "tcp" -> Transport.TCP
                "ws" -> Transport.WS
                else -> throw IllegalArgumentException("link must be tcp:// or ws://")
            }
            require(uri.host in LOOPBACK) { "link must stay on 127.0.0.1" }
            require(uri.port in 1024..65535) { "link port must be 1024 to 65535" }
            require(!(listen && transport == Transport.WS)) { "DroidDeck cannot listen for WebSocket mods yet; use tcp:// or connect" }
            val framing = when (json.optString("framing", "lines")) {
                "lines" -> Framing.LINES
                else -> throw IllegalArgumentException("framing must be lines")
            }
            val token = json.optBoolean("token", false)
            val hello = json.optString("hello").takeIf { it.isNotEmpty() }
            require(hello == null || (!listen && hello.length <= 256 && hello.none(Char::isISOControl))) { "hello is one short line, for connect links" }
            require(hello?.contains(TOKEN) != true || token) { "hello uses $TOKEN, so the link needs \"token\": true" }
            return Link(listen, transport, uri.port, uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/", framing, token, hello)
        }

        private fun install(json: JSONObject): Install {
            val files = json.optJSONArray("files").objects().map { FileCopy(relative(it.getString("from"), "files.from"), relative(it.getString("to"), "files.to")) }
            require(files.all { it.from == "game" || it.from.startsWith("game/") }) { "files.from must be inside the package's game/ folder" }
            val downloads = json.optJSONArray("downloads").objects().map {
                val url = it.getString("url")
                require(url.startsWith("https://")) { "downloads must use https" }
                val sha = it.getString("sha256").lowercase()
                require(SHA256.matches(sha)) { "downloads need a sha256" }
                val unzip = it.optBoolean("unzip", false)
                val from = it.optString("from").takeIf { s -> s.isNotEmpty() }?.let { s -> relative(s, "downloads.from") }
                require(from == null || unzip) { "downloads.from needs \"unzip\": true" }
                // An unzipped download without "to" goes in the game folder itself, as SMAPI and script extenders do.
                val to = if (unzip && it.optString("to").isEmpty()) "" else relative(it.getString("to"), "downloads.to")
                Download(url, sha, to, unzip,
                    it.optString("ifMissing").takeIf { s -> s.isNotEmpty() }?.let { s -> relative(s, "downloads.ifMissing") }, from)
            }
            val copies = json.optJSONArray("copies").objects().map {
                GameCopy(relative(it.getString("from"), "copies.from"), relative(it.getString("to"), "copies.to"),
                    it.optString("ifMissing").takeIf { s -> s.isNotEmpty() }?.let { s -> relative(s, "copies.ifMissing") })
            }
            val exe = json.optJSONObject("exe")?.let {
                val replace = it.getString("replace")
                require(replace.isNotEmpty() && '/' !in replace && '\\' !in replace && replace.endsWith(".exe", true)) { "exe.replace must be an .exe file name" }
                ExeSwap(replace, relative(it.getString("with"), "exe.with"))
            }
            val args = json.optJSONArray("args")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            require(args.size <= 32 && args.all { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) }) { "args must be at most 32 plain strings" }
            val env = json.optJSONObject("env")?.let { e -> e.keys().asSequence().associateWith { e.getString(it) } }.orEmpty()
            require(env.keys.all(ENV_NAME::matches) && env.values.all { it.length <= 1024 && it.none(Char::isISOControl) }) { "env has an invalid name or value" }
            return Install(files, downloads, copies, exe, args, env)
        }

        private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

        /** A package or game relative path: forward slashes, no `..`, no absolute paths. */
        fun relative(path: String, field: String): String {
            val clean = path.trim().trim('/')
            val parts = clean.split('/')
            require(clean.isNotEmpty() && '\\' !in clean && ':' !in clean && parts.none { it.isEmpty() || it == "." || it == ".." } &&
                clean.none(Char::isISOControl)) { "$field must be a relative path: ${path.take(200).filterNot(Char::isISOControl)}" }
            return clean
        }
    }
}
