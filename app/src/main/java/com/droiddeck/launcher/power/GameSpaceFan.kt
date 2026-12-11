package com.droiddeck.launcher.power

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.util.Log
import java.util.concurrent.Executors

/**
 * RedMagic's Game Space starts the fan whenever an app in its game list is in front, so the fan also runs on
 * DroidDeck's own menus. Between games this turns off Game Space's fan switch for DroidDeck's entries, and turns it
 * back on when a game starts. Entries the user had already switched off are left alone.
 */
object GameSpaceFan {
    private const val TAG = "GameSpaceFan"
    private const val PREFS = "game_space_fan"
    private const val COLUMN = "autoOpenFan"
    private const val HELD = "heldComponents"
    private val GAMES = Uri.parse("content://cn.nubia.gamelauncher.db.AppAddProvider/appadd")

    // The fan service follows this list through the change notification the provider sends for "notify=true".
    private val GAMES_NOTIFY = Uri.parse("content://cn.nubia.gamelauncher.db.AppAddProvider/appadd?notify=true")

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "game-space-fan").apply { isDaemon = true } }
    @Volatile private var lastOff: Boolean? = null
    @Volatile private var lastGame = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", true)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("enabled", on).apply()
        lastOff = null
        update(context, lastGame)
    }

    /** Whether Game Space lists DroidDeck, so the switch would do something. Reads the provider: call off the UI thread. */
    fun supported(context: Context): Boolean = runCatching { entries(context).isNotEmpty() }.getOrDefault(false)

    fun update(context: Context, gameRunning: Boolean) {
        lastGame = gameRunning
        val off = !gameRunning && enabled(context)
        if (lastOff == off) return
        lastOff = off
        val app = context.applicationContext
        worker.execute {
            runCatching { apply(app, off) }.onFailure {
                lastOff = null
                Log.w(TAG, "game space fan", it)
            }
        }
    }

    private fun apply(context: Context, off: Boolean) {
        val held = prefs(context).getStringSet(HELD, emptySet())!!
        val rows = entries(context)
        if (rows.isEmpty()) return
        if (off) {
            val on = rows.filterValues { it == 1 }.keys
            if (on.isEmpty()) return
            write(context, on, 0)
            val now = entries(context).filter { it.key in on && it.value == 0 }.keys
            save(context, held + now)
            Log.i(TAG, "fan off between games for ${now.size} of ${on.size} entries")
        } else {
            val back = rows.filter { it.key in held && it.value == 0 }.keys
            if (back.isNotEmpty()) write(context, back, 1)
            val stuck = entries(context).filter { it.key in back && it.value == 0 }.keys
            save(context, stuck + held.filter { it !in rows })
            Log.i(TAG, "fan handed back to Game Space; ${stuck.size} entries did not take the write")
        }
    }

    /** DroidDeck's entries by component. Game Space re-creates entries under new ids, so ids are not kept. */
    private fun entries(context: Context): Map<String, Int> {
        val prefix = context.packageName + ","
        return context.contentResolver.query(GAMES, arrayOf("component", COLUMN), null, null, null)?.use { c ->
            buildMap {
                while (c.moveToNext()) c.getString(0)?.takeIf { it.startsWith(prefix) }?.let { put(it, c.getInt(1)) }
            }
        } ?: emptyMap()
    }

    private fun write(context: Context, components: Set<String>, value: Int) {
        context.contentResolver.update(
            GAMES_NOTIFY, ContentValues().apply { put(COLUMN, value) },
            "component IN (${components.joinToString(",") { "?" }})", components.toTypedArray(),
        )
    }

    private fun save(context: Context, components: Set<String>) {
        prefs(context).edit().putStringSet(HELD, HashSet(components)).commit()
    }
}
