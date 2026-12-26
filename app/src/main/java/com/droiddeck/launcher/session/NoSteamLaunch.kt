package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.frontend.SteamShortcuts
import com.droiddeck.launcher.stores.epic.EpicClient

object NoSteamLaunch {
    const val PROTON_RUN = "/usr/local/bin/droiddeck-proton-run"
    const val EPIC = "/usr/local/bin/droiddeck-epic"
    const val BATTLENET = com.droiddeck.launcher.runtime.BattleNet.PROGRAM

    class Command(val program: String, val args: List<String>, val name: String)

    fun running(mode: String, program: String?): Boolean =
        mode == SessionService.MODE_RUN && program in setOf(PROTON_RUN, EPIC, BATTLENET)

    fun windowsGames(mode: String, program: String?): Boolean =
        mode == SessionService.MODE_STEAM || mode == SessionService.MODE_DESKTOP || running(mode, program)

    fun scope(game: Library.SteamGame): String? = when {
        game.library == Library.EPIC_LAUNCHER -> EpicClient.shortcutAppId.toString()
        game.library == Library.BATTLENET_LAUNCHER -> com.droiddeck.launcher.runtime.BattleNet.APP_ID.toString()
        game.library == Library.STEAM_SHORTCUT -> game.profileKey.takeIf { game.shortcutDirect }
        game.library == Library.ADDED || game.appId > 0 -> game.profileKey
        else -> null
    }?.takeIf { it.isNotEmpty() && GameEnvironment.validScope(it) }

    fun enabled(config: GameEnvironment.Config, game: Library.SteamGame): Boolean =
        scope(game)?.let { GameEnvironment.gameNoSteam(config, it) } == true

    fun enabled(context: Context, game: Library.SteamGame): Boolean =
        scope(game) != null && game.gameFiles?.let { com.droiddeck.launcher.stores.StoreGameSidecar.read(it)?.isMac } != true &&
            runCatching { enabled(GameEnvironmentStore.read(context), game) }.getOrDefault(false)

    fun enabled(context: Context, appId: Long): Boolean = runCatching {
        GameEnvironment.gameNoSteam(GameEnvironmentStore.read(context), (appId and 0xFFFFFFFFL).toString())
    }.getOrDefault(false)

    fun scopeOf(program: String?, args: List<String>, battleNetTitle: (String) -> String? = { null }): String? = when (program) {
        EPIC -> EpicClient.shortcutAppId.toString()
        BATTLENET -> args.getOrNull(args.indexOf("launch") + 1)?.takeIf { args.contains("launch") }?.let(battleNetTitle)
            ?: com.droiddeck.launcher.runtime.BattleNet.APP_ID.toString()
        PROTON_RUN -> args.getOrNull(args.indexOf("--app") + 1)?.takeIf { args.contains("--app") }
        else -> null
    }?.takeIf { it.isNotEmpty() && GameEnvironment.validScope(it) }

    fun sessionScope(
        program: String?, args: List<String>, gameId: String?,
        battleNetTitle: (String) -> String? = { null },
    ): String? = scopeOf(program, args, battleNetTitle)
        ?: gameId?.takeIf { it.isNotEmpty() && GameEnvironment.validScope(it) }

    fun resolutionScope(
        mode: String?, program: String?, args: List<String>, gameId: String?,
        battleNetTitle: (String) -> String? = { null },
    ): String? = when {
        mode == com.droiddeck.launcher.runtime.LinuxRuntime.MODE_RUN && program in setOf(PROTON_RUN, EPIC, BATTLENET) ->
            scopeOf(program, args, battleNetTitle)
        program == BATTLENET || gameId == com.droiddeck.launcher.runtime.BattleNet.APP_ID.toString() ->
            sessionScope(BATTLENET, args, gameId, battleNetTitle)
        else -> null
    }

    fun battleNetTitleScope(context: Context, code: String): String? =
        AddedGames.scan(context).firstOrNull { game ->
            game.source == com.droiddeck.launcher.stores.Store.BATTLENET.id &&
                game.storeId?.let(com.droiddeck.launcher.runtime.BattleNet::title)?.code == code
        }?.let { settingsId(it).toString() }

    fun resolution(config: GameEnvironment.Config, scope: String?, output: Pair<Int, Int>): Pair<Int, Int>? {
        val choice = scope?.let { GameEnvironment.gameResolution(config, it) } ?: return null
        return com.droiddeck.launcher.core.GameResolution.resolve(choice, output)
    }

    fun needsAddedGame(game: Library.SteamGame): Boolean = game.library == Library.ADDED && !viaBattleNet(game)

    private fun viaBattleNet(game: Library.SteamGame): Boolean =
        game.library == Library.ADDED && game.source == com.droiddeck.launcher.stores.Store.BATTLENET.id

    fun command(game: Library.SteamGame, added: AddedGames.Game?, shortcut: SteamShortcuts.Resolved? = null): Command? = when {
        game.library == Library.EPIC_LAUNCHER -> Command(EPIC, listOf("run"), game.name)
        viaBattleNet(game) ->
            game.storeId?.let(com.droiddeck.launcher.runtime.BattleNet::title)?.let { Command(BATTLENET, listOf("launch", it.code), game.name) }
        game.library == Library.STEAM_SHORTCUT -> shortcut?.takeIf { it.direct }?.let(::shortcutCommand)
        game.library == Library.ADDED -> added?.takeUnless { it.linux || it.mac }?.let { a -> a.steamAppId?.let { Command(PROTON_RUN, listOf("--app", it.toString()), a.name) } ?: addedCommand(a) }
        game.appId > 0 -> Command(PROTON_RUN, listOf("--app", game.appId.toString()), game.name)
        else -> null
    }

    // No --options: droiddeck-proton-run reads the shortcut's current launch options from shortcuts.vdf.
    fun shortcutCommand(s: SteamShortcuts.Resolved): Command? {
        val exe = s.guestExe ?: return null
        val dir = s.guestDir ?: return null
        return Command(PROTON_RUN, listOf("--app", s.entry.id.toString(), "--dir", dir, "--", exe), s.entry.name)
    }

    fun addedCommand(game: AddedGames.Game): Command = Command(
        PROTON_RUN,
        listOf("--app", (game.appId and 0xFFFFFFFFL).toString(), "--dir", game.guestDir) +
            (if (game.launchOptions.isEmpty()) emptyList() else listOf("--options", game.launchOptions)) +
            listOf("--", game.guestExe),
        game.name,
    )

    fun settingsId(game: AddedGames.Game): Long = (game.steamAppId?.toLong() ?: game.appId) and 0xFFFFFFFFL

    fun addedGame(context: Context, game: Library.SteamGame): AddedGames.Game? {
        val id = game.appId.toLong() and 0xFFFFFFFFL
        val one = game.gameFiles?.let { AddedGames.single(context, it.path, reuse = true) }
        return one?.takeIf { settingsId(it) == id } ?: AddedGames.scan(context).firstOrNull { settingsId(it) == id }
    }

    private fun option(args: List<String>, name: String): String? {
        val at = args.indexOf(name)
        return if (at >= 0) args.getOrNull(at + 1) else null
    }

    fun addedGame(context: Context, args: List<String>): AddedGames.Game? {
        val id = option(args, "--app")?.toLongOrNull() ?: return null
        return AddedGames.scan(context).firstOrNull { settingsId(it) == id }
    }

    /** The added game the session is playing. With the Steam client, the one in front comes before the one the app
     *  asked for: Steam's own library can start games too. */
    fun currentGame(context: Context, mode: String, gameId: String?, args: List<String>, focused: Long = 0): AddedGames.Game? {
        if (mode != SessionService.MODE_STEAM) return addedGame(context, args)
        if (gameId.isNullOrEmpty() && focused <= 0) return null
        val games = AddedGames.scan(context)
        return games.firstOrNull { focused > 0 && settingsId(it) == focused }
            ?: games.firstOrNull { java.lang.Long.toUnsignedString(it.gameId) == gameId }
    }

    class Attach(val appId: Long, val dir: String?)

    fun attach(program: String?, args: List<String>): Attach? {
        if (program != PROTON_RUN) return null
        val id = option(args, "--app")?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return Attach(id, option(args, "--dir")?.takeIf { it.isNotEmpty() })
    }

    fun nameFor(program: String?, args: List<String>): String? = when (program) {
        EPIC -> Library.EPIC_LAUNCHER_NAME
        BATTLENET -> args.getOrNull(args.indexOf("launch") + 1)?.takeIf { args.contains("launch") }?.let { names[it] } ?: com.droiddeck.launcher.stores.Store.BATTLENET.label
        PROTON_RUN -> args.getOrNull(args.indexOf("--app") + 1)?.takeIf { args.contains("--app") }?.let { names[it] }
        else -> null
    }

    val names = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun remember(command: Command) {
        if (command.program == PROTON_RUN) command.args.getOrNull(command.args.indexOf("--app") + 1)?.let { names[it] = command.name }
        if (command.program == BATTLENET) command.args.getOrNull(command.args.indexOf("launch") + 1)?.takeIf { command.args.contains("launch") }?.let { names[it] = command.name }
    }
}
