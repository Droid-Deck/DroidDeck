package com.droiddeck.launcher.discord

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.frontend.LibraryCache
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import org.json.JSONObject
import java.util.concurrent.Executors

/** Shows the game running in a session as the user's Discord status, through the Discord app on this device. */
object DiscordPresence {
    /** The Discord application the status is published as; its name is the "Playing ..." line outside a game. */
    const val APPLICATION_ID = 1559596981876432946L

    val available: Boolean get() = APPLICATION_ID != 0L

    private const val ICON = "https://raw.githubusercontent.com/Droid-Deck/DroidDeck/main/artwork/discord/droiddeck-icon.png"
    private const val STEAM_ART = "https://cdn.cloudflare.steamstatic.com/steam/apps/"

    internal data class Status(val game: String?, val activity: String?, val steamAppId: Int?)

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "discord-presence").apply { isDaemon = true } }
    private var rpc: DiscordRpc? = null
    private var shown: Status? = null
    private var since = 0L
    @Volatile private var active = false

    /** Starts publishing for the session that is starting, when the user turned it on. */
    fun start(context: Context) {
        if (!available || !SessionPrefs.discordPresence(context)) return
        val app = context.applicationContext
        active = true
        AgentGuest.focusChanged = { refresh(app) }
        refresh(app)
    }

    /** Clears the status when the session ends. */
    fun stop() {
        if (!active) return
        active = false
        AgentGuest.focusChanged = null
        worker.execute {
            rpc?.close()
            rpc = null
            shown = null
        }
    }

    fun setEnabled(context: Context, on: Boolean) {
        SessionPrefs.setDiscordPresence(context, on)
        if (on && SessionState.running) start(context) else if (!on) stop()
    }

    private fun refresh(context: Context) = worker.execute {
        if (!active || !SessionState.running) return@execute
        val status = runCatching { status(context) }.getOrNull() ?: return@execute
        if (status == shown) return@execute
        shown = status
        since = System.currentTimeMillis()
        val client = rpc ?: DiscordRpc(context, APPLICATION_ID).also { rpc = it }
        client.show(activity(status, since))
    }

    private fun status(context: Context): Status = when (SessionState.mode) {
        SessionService.MODE_STEAM -> {
            val games = LibraryCache.load(context)
            val ids = games.mapNotNull { it.profileKey.toLongOrNull() }.toSet()
            val id = AgentGuest.activeSteamAppId(context, ids)
            val game = id?.let { active -> games.firstOrNull { it.profileKey == active.toString() } }
            if (game == null) Status(null, context.getString(R.string.discord_presence_steam), null)
            else Status(game.name, null, game.appId.takeIf { game.source == Library.SOURCE_STEAM && game.library != Library.ADDED })
        }
        SessionService.MODE_DESKTOP -> Status(null, context.getString(R.string.discord_presence_desktop), null)
        else -> SessionState.program.let { program ->
            Status(Library.nameForProgram(program) ?: program?.substringAfterLast('/')?.substringBefore('.'), null, null)
        }
    }

    /** The activity Discord shows: "Playing <game>" in a game, "Playing DroidDeck" with what the user is doing otherwise. */
    internal fun activity(status: Status, since: Long): JSONObject {
        val art = status.steamAppId?.let { "$STEAM_ART$it/header.jpg" }
        val assets = JSONObject()
            .put("large_image", art ?: ICON)
            .put("large_text", status.game ?: "DroidDeck")
        if (art != null) assets.put("small_image", ICON).put("small_text", "DroidDeck")
        val activity = JSONObject()
            .put("name", "DroidDeck")
            .put("type", 0)
            .put("timestamps", JSONObject().put("start", since))
            .put("assets", assets)
        if (status.game != null) activity.put("details", status.game).put("status_display_type", 2)
        else if (status.activity != null) activity.put("details", status.activity)
        return activity
    }
}
