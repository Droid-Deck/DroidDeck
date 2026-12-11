package com.droiddeck.launcher.power

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.HomeApp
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
    private const val MENU_SETTLE_MS = 10_000L
    private val GAMES = Uri.parse("content://cn.nubia.gamelauncher.db.AppAddProvider/appadd")

    // The fan service follows this list through the change notification the provider sends for "notify=true".
    private val GAMES_NOTIFY = Uri.parse("content://cn.nubia.gamelauncher.db.AppAddProvider/appadd?notify=true")

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "game-space-fan").apply { isDaemon = true } }
    private val lock = Any()
    private var lastOff: Boolean? = null
    private var menuSince = 0L
    @Volatile private var lastGame = false

    /** Whether Game Space listed DroidDeck when last read, for the settings search, which may not read the provider. */
    @Volatile var listed = false
        private set

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", true)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("enabled", on).commit()
        update(context, lastGame, now = true)
    }

    /** Whether Game Space lists DroidDeck, so the switch would do something. Reads the provider: call off the UI thread. */
    fun supported(context: Context): Boolean =
        (HomeApp.hasGameSpace(context) && runCatching { entries(context) }.getOrNull()?.isNotEmpty() == true).also { listed = it }

    /**
     * [now] reads Game Space again and applies at once: for the launcher coming back and the session ending. Otherwise
     * nothing is read while the wanted state is unchanged, and a game's end waits until the menus have lasted
     * [MENU_SETTLE_MS], as a Steam game's focus can read as unknown for a few seconds while it runs.
     */
    fun update(context: Context, gameRunning: Boolean, now: Boolean = false) {
        lastGame = gameRunning
        val off = !gameRunning && enabled(context)
        val app = context.applicationContext
        synchronized(lock) {
            if (off && lastOff == false && !now) {
                val at = SystemClock.elapsedRealtime()
                if (menuSince == 0L) menuSince = at
                if (at - menuSince < MENU_SETTLE_MS) return
            }
            menuSince = 0L
            if (!now && lastOff == off) return
            lastOff = off
            // queued under the lock, so the worker applies decisions in the order they were made
            worker.execute {
                val settled = runCatching { apply(app, off) }.onFailure { Log.w(TAG, "game space fan", it) }.getOrDefault(false)
                if (!settled) synchronized(lock) { if (lastOff == off) lastOff = null }
            }
        }
    }

    /** False when Game Space's list could not be read or a write did not take: the next update tries again. */
    private fun apply(context: Context, off: Boolean): Boolean {
        if (!HomeApp.hasGameSpace(context)) {
            listed = false
            return true
        }
        val rows = entries(context) ?: return false
        listed = rows.isNotEmpty()
        if (rows.isEmpty()) return true
        val held = prefs(context).getStringSet(HELD, emptySet())!!.toSet()
        if (off) {
            val on = rows.filterValues { it == 1 }.keys
            if (on.isEmpty()) return true
            // recorded first: an entry turned off with no record would never be turned back on
            if (!save(context, held + on)) return false
            write(context, on, 0)
            val after = entries(context) ?: return false
            val kept = on.filter { after[it] != 0 }.toSet()
            if (kept.isNotEmpty()) save(context, held + on - kept)
            Log.i(TAG, "fan off between games for ${on.size - kept.size} of ${on.size} entries")
            return kept.isEmpty()
        }
        val back = rows.filter { it.key in held && it.value == 0 }.keys
        if (back.isEmpty()) {
            if (held.any { it in rows }) save(context, held.filterTo(HashSet()) { it !in rows })
            return true
        }
        write(context, back, 1)
        val after = entries(context) ?: return false
        val stuck = back.filter { after[it] == 0 }.toSet()
        save(context, stuck + held.filter { it !in rows })
        Log.i(TAG, "fan handed back to Game Space for ${back.size - stuck.size} of ${back.size} entries")
        return stuck.isEmpty()
    }

    /** DroidDeck's entries by component, or null when the list cannot be read. Game Space re-creates entries under new ids. */
    private fun entries(context: Context): Map<String, Int>? {
        val prefix = context.packageName + ","
        return context.contentResolver.query(GAMES, arrayOf("component", COLUMN), null, null, null)?.use { c ->
            buildMap {
                while (c.moveToNext()) c.getString(0)?.takeIf { it.startsWith(prefix) }?.let { put(it, c.getInt(1)) }
            }
        }
    }

    private fun write(context: Context, components: Set<String>, value: Int) {
        context.contentResolver.update(
            GAMES_NOTIFY, ContentValues().apply { put(COLUMN, value) },
            "component IN (${components.joinToString(",") { "?" }})", components.toTypedArray(),
        )
    }

    private fun save(context: Context, components: Set<String>): Boolean =
        prefs(context).edit().putStringSet(HELD, HashSet(components)).commit()
}
