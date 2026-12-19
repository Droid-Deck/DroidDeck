package com.droiddeck.launcher.frontend

import android.content.Context
import com.droiddeck.launcher.stores.SteamLiveShortcuts
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File

object SteamGameArt {
    internal fun dir(context: Context, appId: Int) = File(context.filesDir, "steam-art/$appId")

    private fun sourceFile(context: Context, appId: Int, slot: AddedGameArt.Slot) = File(dir(context, appId), "source-${slot.key}")

    internal fun setSource(context: Context, appId: Int, slot: AddedGameArt.Slot, value: String) {
        val file = sourceFile(context, appId, slot)
        if (value.isEmpty()) file.delete() else file.apply { parentFile?.mkdirs() }.writeText(value)
    }

    fun chosenFile(context: Context, appId: Int, slot: AddedGameArt.Slot): File? = AddedGameArt.chosen(dir(context, appId), slot)

    fun withOverrides(context: Context, game: Library.SteamGame): Library.SteamGame {
        if (game.library == Library.ADDED || !dir(context, game.appId).isDirectory) return game
        val cover = chosenFile(context, game.appId, AddedGameArt.Slot.COVER)
        val hero = chosenFile(context, game.appId, AddedGameArt.Slot.BACKGROUND)
        val icon = chosenFile(context, game.appId, AddedGameArt.Slot.ICON)
        val logo = chosenFile(context, game.appId, AddedGameArt.Slot.LOGO)
        if (cover == null && hero == null && icon == null && logo == null) return game
        return game.withArt(cover ?: game.art, hero ?: game.hero, icon ?: game.icon, logo ?: game.logo)
    }

    fun chosenSource(context: Context, appId: Int, slot: AddedGameArt.Slot): Pair<String, String> {
        val value = sourceFile(context, appId, slot).takeIf { it.isFile }?.readText()?.trim().orEmpty()
        return value.substringBefore('|') to value.substringAfter('|', "")
    }

    fun describe(context: Context, game: Library.SteamGame): List<AddedGameArt.SlotState> {
        val cache = File(SessionPrefs.activeSteamRoot(context), "appcache/librarycache")
        val own = withOverrides(context, game)
        val shortcut = game.library == Library.STEAM_SHORTCUT
        val grid = if (shortcut) SteamGrid.dir(context) else null
        val wide = grid?.let { g -> listOf("png", "jpg", "jpeg", "webp").map { File(g, "${game.appId.toLong() and 0xFFFFFFFFL}.$it") }.firstOrNull { it.isFile && it.length() > 0L } }
        return AddedGameArt.Slot.values().map { slot ->
            chosenFile(context, game.appId, slot)?.let {
                return@map AddedGameArt.SlotState(slot, it, chosenSource(context, game.appId, slot).first.ifEmpty { AddedGameArt.FILE }, true)
            }
            val auto = when (slot) {
                AddedGameArt.Slot.COVER -> own.art
                AddedGameArt.Slot.WIDE -> if (shortcut) wide else Library.steamCacheImage(cache, game.appId, listOf("library_header.jpg", "header.jpg"))
                AddedGameArt.Slot.BACKGROUND -> own.hero
                AddedGameArt.Slot.ICON -> own.icon
                AddedGameArt.Slot.LOGO -> if (shortcut) own.logo else Library.steamCacheImage(cache, game.appId, listOf("logo.png"))
            }
            AddedGameArt.SlotState(slot, auto, if (auto != null) AddedGameArt.STEAM else AddedGameArt.AUTO, false)
        }
    }

    fun choices(context: Context, game: Library.SteamGame, slot: AddedGameArt.Slot): AddedGameArt.Choices {
        val out = ArrayList<AddedGameArt.Option>()
        val steamId = game.appId.takeIf { game.library != Library.STEAM_SHORTCUT }
        steamId?.let { AddedGameArt.steamOption(it.toString(), slot) }?.let { out.add(it) }
        val (found, status) = AddedGameArt.sgdbChoices(context, File(dir(context, game.appId), "sgdb-id"), steamId, game.name, slot)
        out.addAll(found)
        return AddedGameArt.Choices(out, status)
    }

    fun choose(context: Context, game: Library.SteamGame, slot: AddedGameArt.Slot, option: AddedGameArt.Option): Boolean {
        return synchronized(SteamGrid.lock) {
            val folder = dir(context, game.appId)
            val fresh = AddedGameArt.storeNew(folder, slot, option) ?: return@synchronized false
            if (!push(context, game, slot, fresh)) {
                fresh.delete()
                return@synchronized false
            }
            AddedGameArt.dropOlder(folder, slot, fresh)
            setSource(context, game.appId, slot, option.group + "|" + option.full)
            true
        }
    }

    fun reset(context: Context, game: Library.SteamGame, slot: AddedGameArt.Slot) {
        synchronized(SteamGrid.lock) {
            if (!push(context, game, slot, null)) return@synchronized
            AddedGameArt.chosen(dir(context, game.appId), slot)?.delete()
            setSource(context, game.appId, slot, "")
        }
    }

    fun position(context: Context, game: Library.SteamGame): LogoPosition.Value? = SteamGrid.position(SteamGrid.target(game, context))

    fun setPosition(context: Context, game: Library.SteamGame, value: LogoPosition.Value?): Boolean {
        if (!SteamGrid.writePosition(context, SteamGrid.target(game, context), value)) return false
        AddedGamesPublisher.later(context) { SteamLiveShortcuts.setLogoPosition(context, game.appId.toLong(), value) }
        return true
    }

    private fun push(context: Context, game: Library.SteamGame, slot: AddedGameArt.Slot, file: File?): Boolean {
        val type = slot.assetType ?: return true
        if (!SteamGrid.write(context, SteamGrid.target(game, context), slot, file)) return false
        AddedGamesPublisher.later(context) { SteamLiveShortcuts.setArt(context, game.appId.toLong(), type, file) }
        return true
    }
}
