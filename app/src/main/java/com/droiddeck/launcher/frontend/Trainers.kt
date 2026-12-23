package com.droiddeck.launcher.frontend

import android.content.Context
import com.droiddeck.launcher.session.SessionPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A program that starts after an added game's own executable, in the game's prefix. */
object Trainers {
    const val DEFAULT_DELAY = 10
    private const val MAX_DELAY = 600

    class Trainer(val exe: String, val args: String = "", val delay: Int = DEFAULT_DELAY, val enabled: Boolean = true) {
        fun with(exe: String = this.exe, args: String = this.args, delay: Int = this.delay, enabled: Boolean = this.enabled) =
            Trainer(exe, args, delay.coerceIn(0, MAX_DELAY), enabled)
    }

    class Entry(val exe: String, val args: String, val delay: Int, val appId: Long, val dir: String)

    fun load(context: Context, folder: String): List<Trainer> = parse(SessionPrefs.addedGameTrainers(context, folder))

    /** The folders of every game's enabled trainers. */
    fun folders(context: Context): List<File> = SessionPrefs.allAddedGameTrainers(context).flatMap(::parse)
        .filter { it.enabled }.mapNotNull { File(it.exe).parentFile }.distinctBy { it.path }

    private fun parse(raw: String): List<Trainer> {
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val entry = array.optJSONObject(index) ?: return@mapNotNull null
                val exe = entry.optString("exe").trim()
                if (exe.isEmpty()) return@mapNotNull null
                Trainer(
                    exe,
                    entry.optString("args"),
                    entry.optInt("delay", DEFAULT_DELAY).coerceIn(0, MAX_DELAY),
                    entry.optBoolean("enabled", true),
                )
            }.distinctBy { it.exe }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, folder: String, trainers: List<Trainer>) {
        val array = JSONArray()
        for (trainer in trainers.distinctBy { it.exe }) array.put(JSONObject().put("exe", trainer.exe).put("args", trainer.args)
            .put("delay", trainer.delay).put("enabled", trainer.enabled))
        SessionPrefs.setAddedGameTrainers(context, folder, if (array.length() == 0) "" else array.toString())
    }

    /** Whether [exe] is there and the session can see it. */
    fun usable(context: Context, exe: File): Boolean = exe.isFile && AddedGames.guestPath(context, exe) != null

    fun add(trainers: List<Trainer>, exe: File): List<Trainer> =
        if (trainers.any { it.exe == exe.path }) trainers else trainers + Trainer(exe.path)

    fun move(trainers: List<Trainer>, from: Int, to: Int): List<Trainer> {
        if (from !in trainers.indices || to !in trainers.indices || from == to) return trainers
        return trainers.toMutableList().apply { add(to, removeAt(from)) }
    }

    /** The game's own program in the session. A store game's [AddedGames.Game.guestExe] is the script that starts it. */
    fun gameExe(context: Context, game: AddedGames.Game): String = AddedGames.guestPath(context, game.exe) ?: game.guestExe

    /** [json] with every program under [from] moved to [to]. */
    fun moved(json: String, from: String, to: String): String = runCatching {
        val array = JSONArray(json)
        for (index in 0 until array.length()) array.optJSONObject(index)?.let { entry ->
            val exe = entry.optString("exe")
            if (exe.startsWith("$from/")) entry.put("exe", to + exe.removePrefix(from))
        }
        array.toString()
    }.getOrDefault(json)

    fun entries(context: Context, game: AddedGames.Game): List<Entry> {
        val appId = game.steamAppId?.toLong()?.takeIf { it > 0 } ?: game.appId
        return load(context, game.folder.path).asSequence()
            .filter { it.enabled }
            .mapNotNull { trainer ->
                val host = File(trainer.exe)
                if (!host.isFile) return@mapNotNull null
                val guest = AddedGames.guestPath(context, host) ?: return@mapNotNull null
                Entry(guest, trainer.args, trainer.delay, appId, game.guestDir)
            }
            .toList()
    }

    /** The guest's trainer list: what droiddeck-trainers reads, and what the app hands the session. */
    fun json(entries: List<Entry>): String {
        val array = JSONArray()
        for (entry in entries) array.put(JSONObject().put("exe", entry.exe).put("args", entry.args)
            .put("delay", entry.delay).put("app", entry.appId).put("dir", entry.dir))
        return array.toString()
    }

    /** Read at launch time, where the game itself is in hand: no lookup by app id can go wrong later. */
    fun entriesJson(context: Context, game: AddedGames.Game): String {
        val list = entries(context, game)
        return if (list.isEmpty()) "" else json(list)
    }

    fun write(file: File, entries: List<Entry>): Boolean {
        if (entries.isEmpty()) {
            file.delete()
            return false
        }
        return runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json(entries))
            true
        }.getOrDefault(false)
    }
}
