package com.droiddeck.launcher.core

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.droiddeck.launcher.HomeApp
import com.droiddeck.launcher.session.SessionEvents
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

object RedmagicPerformance {
    private const val TAG = "RedmagicPerformance"
    const val LEAVE = 0
    const val ECO = 100
    const val BALANCE = 200
    const val RISE = 300
    val CHOICES = listOf(LEAVE, ECO, BALANCE, RISE)

    private const val MODES = "NubiaperformanceMode"
    private const val DIABLO = "db_game_chicken_value"
    private const val SPLIT = "---droiddeck---"
    private const val SETTINGS = "redmagic_performance"
    private const val STATE = "redmagic-performance-state"
    private const val APPLIED = "applied"
    private const val PREVIOUS = "previous"
    private const val WROTE = "wrote"
    private val SAFE = Regex("[A-Za-z0-9_.+,-]+")
    private val VALUE = Regex("[0-9]{1,5}")

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "redmagic-performance").apply { isDaemon = true } }
    @Volatile private var supported: Boolean? = null
    @Volatile private var wanted: Int? = null
    @Volatile private var inSession = false
    @Volatile private var retryAfter = 0L
    @Volatile private var failures = 0
    private val RETRY_MS = longArrayOf(3_000L, 10_000L, 30_000L, 60_000L)
    private const val RESTORE_TRIES = 6
    /** The one retry that is waiting. Only the worker thread touches it. */
    private var pending: ScheduledFuture<*>? = null
    private val watchLock = Any()
    private var diabloWatch: ContentObserver? = null

    fun supported(context: Context): Boolean =
        supported ?: runCatching { HomeApp.hasGameSpace(context.applicationContext) }.getOrDefault(false).also { supported = it }

    private fun settings(context: Context) = context.applicationContext.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)
    private fun state(context: Context) = context.applicationContext.getSharedPreferences(STATE, Context.MODE_PRIVATE)

    fun default(context: Context): Int = settings(context).getInt("mode", LEAVE).takeIf { it in CHOICES } ?: LEAVE

    fun setDefault(context: Context, mode: Int) {
        require(mode in CHOICES)
        settings(context).edit().putInt("mode", mode).apply()
    }

    fun forGame(context: Context, game: String): Int? =
        settings(context).takeIf { it.contains("game.$game.mode") }?.getInt("game.$game.mode", LEAVE)?.takeIf { it in CHOICES }

    fun setForGame(context: Context, game: String, mode: Int?) {
        require(mode == null || mode in CHOICES)
        settings(context).edit().apply { if (mode == null) remove("game.$game.mode") else putInt("game.$game.mode", mode) }.apply()
    }

    internal fun pick(forGame: Int?, default: Int): Int = forGame ?: default

    internal fun retryDelay(failures: Int): Long = RETRY_MS[(failures - 1).coerceIn(0, RETRY_MS.lastIndex)]

    internal fun readCommand() = "settings get global $MODES; echo $SPLIT; settings get global $DIABLO"

    internal fun writeCommand(list: String): String {
        require(SAFE.matches(list))
        return "settings put global $MODES '$list'"
    }

    internal class Read(val list: String, val diablo: String)

    internal fun parse(output: String): Read? {
        val parts = output.split(SPLIT)
        if (parts.size != 2) return null
        val list = parts[0].trim('\n', '\r').takeIf { it != "null" && SAFE.matches(it) } ?: return null
        return Read(list, parts[1].trim('\n', '\r').takeIf { it != "null" }.orEmpty())
    }

    internal fun entry(list: String, pkg: String): String? =
        list.split(',').firstOrNull { it.startsWith("$pkg+") }?.removePrefix("$pkg+")?.takeIf { VALUE.matches(it) }

    internal fun withEntry(list: String, pkg: String, value: String): String? {
        if (!VALUE.matches(value) || entry(list, pkg) == null) return null
        return list.split(',').joinToString(",") { if (it.startsWith("$pkg+")) "$pkg+$value" else it }
    }

    internal fun inDiablo(diablo: String, pkg: String): Boolean = diablo.split(',').any { it == pkg }

    internal fun change(read: Read, pkg: String, value: String): String? {
        if (inDiablo(read.diablo, pkg) || entry(read.list, pkg) == value) return null
        return withEntry(read.list, pkg, value)
    }

    /** [wrote] lists every value this app may have written last: two while a write is under way. */
    internal fun pickedElsewhere(read: Read, pkg: String, wrote: String?, previous: String): Boolean =
        wrote != null && entry(read.list, pkg).let { it != null && it !in wrote.split(',') && it != previous }

    internal sealed interface PutBack {
        data class Write(val list: String) : PutBack
        object Done : PutBack
        object Leave : PutBack
        data class Wait(val why: String) : PutBack
    }

    internal fun putBack(read: Read, pkg: String, wrote: String?, previous: String): PutBack {
        val now = entry(read.list, pkg) ?: return PutBack.Wait("no entry for $pkg")
        if (pickedElsewhere(read, pkg, wrote, previous)) return PutBack.Leave
        if (now == previous) return PutBack.Done
        if (inDiablo(read.diablo, pkg)) return PutBack.Wait("Diablo is on")
        return withEntry(read.list, pkg, previous)?.let { PutBack.Write(it) } ?: PutBack.Done
    }

    /** What REDMAGIC holds for an app, read back to show in the in-game menu. */
    sealed interface AppMode {
        data class Held(val value: String, val diablo: Boolean) : AppMode
        object NotListed : AppMode
        data class Failed(val why: String) : AppMode
    }

    internal fun appMode(read: Read, pkg: String): AppMode =
        entry(read.list, pkg)?.let { AppMode.Held(it, inDiablo(read.diablo, pkg)) } ?: AppMode.NotListed

    fun readAppMode(context: Context, pkg: String, done: (AppMode) -> Unit) {
        val app = context.applicationContext
        worker.execute { done(readApp(app, pkg)) }
    }

    private fun readApp(app: Context, pkg: String): AppMode = runCatching {
        appMode(parse(WirelessAdbFix.shell(app, readCommand())) ?: error("the mode list could not be read"), pkg)
    }.getOrElse { AppMode.Failed(it.message ?: it.javaClass.simpleName) }

    /** The game the running session last named, so a mode picked in the in-game menu is saved for it. */
    @Volatile var activeGame: String? = null
        private set

    fun onActiveGame(context: Context, game: String?) {
        val app = context.applicationContext
        activeGame = game?.takeIf { it.isNotBlank() }
        if (!supported(app)) return
        inSession = true
        watchDiablo(app)
        val want = pick(activeGame?.let { forGame(app, it) }, default(app))
        if (want == wanted || System.currentTimeMillis() < retryAfter) return
        wanted = want
        worker.execute { if (want == LEAVE) restore(app) else apply(app, want) }
    }

    /**
     * A mode picked in the in-game menu. It is saved as the running game's own mode, or as the default when the
     * session names no game, so the in-game row and the launch setting are one setting. It applies straight away.
     * [mode] null means "use the default", which only a game has.
     */
    fun chooseNow(context: Context, mode: Int?, game: String? = activeGame) {
        require(mode == null || mode in CHOICES)
        val app = context.applicationContext
        if (game != null) setForGame(app, game, mode) else setDefault(app, mode ?: LEAVE)
        wanted = null
        retryAfter = 0L
        failures = 0
        if (inSession) onActiveGame(app, activeGame)
    }

    fun recoverAsync(context: Context) {
        if (!inSession) restoreAsync(context)
    }

    fun restoreAsync(context: Context) {
        val app = context.applicationContext
        inSession = false
        wanted = null
        retryAfter = 0L
        failures = 0
        activeGame = null
        worker.execute { restore(app) }
    }

    private fun apply(app: Context, mode: Int) {
        runCatching {
            val read = parse(WirelessAdbFix.shell(app, readCommand())) ?: error("the mode list could not be read")
            val current = entry(read.list, app.packageName) ?: error("no entry for ${app.packageName}")
            check(!inDiablo(read.diablo, app.packageName)) { "Diablo is on" }
            val saved = state(app)
            val owed = saved.getString(PREVIOUS, null)
            val wrote = saved.getString(WROTE, null)
            val repicked = owed != null && pickedElsewhere(read, app.packageName, wrote, owed)
            if (!saved.getBoolean(APPLIED, false) || repicked) {
                check(saved.edit().putBoolean(APPLIED, true).putString(PREVIOUS, current).commit()) { "previous mode not saved" }
            }
            change(read, app.packageName, mode.toString())?.let {
                val either = (wrote?.split(',').orEmpty() + mode.toString()).distinct().joinToString(",")
                check(saved.edit().putString(WROTE, either).commit()) { "written mode not saved" }
                WirelessAdbFix.shell(app, writeCommand(it))
            }
            saved.edit().putString(WROTE, mode.toString()).commit()
        }.onSuccess {
            failures = 0
            Log.i(TAG, "performance mode $mode while this game runs")
            SessionEvents.record("redmagic.mode_set", mapOf("mode" to mode, "game" to activeGame))
        }.onFailure {
            Log.w(TAG, "mode not set: ${it.message}")
            if (failures == 0) SessionEvents.record("redmagic.mode_not_set", mapOf("mode" to mode, "why" to it.message))
            retryLater(app)
        }
    }

    private fun retryLater(app: Context) {
        val wait = retryDelay(++failures)
        if (inSession) {
            wanted = null
            retryAfter = System.currentTimeMillis() + wait
        } else if (failures > RESTORE_TRIES) {
            return
        }
        pending?.cancel(false)
        pending = worker.schedule({ retryNow(app) }, wait, TimeUnit.MILLISECONDS)
    }

    private fun retryNow(app: Context) {
        if (!inSession) {
            restore(app)
        } else if (wanted == null) {
            retryAfter = 0L
            onActiveGame(app, activeGame)
        }
    }

    /**
     * REDMAGIC ignores an app's listed mode while the app is in Diablo. Watching the Diablo list lets a mode
     * that was waiting for Diablo be set, or put back, as soon as it is turned off, not at the next timed retry.
     * The watch is kept for as long as a session runs or a mode is still to be put back.
     */
    private fun watchDiablo(app: Context) {
        synchronized(watchLock) {
            if (diabloWatch != null) return
            val watch = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    worker.execute {
                        Log.i(TAG, "the Diablo list changed")
                        retryNow(app)
                    }
                }
            }
            runCatching { app.contentResolver.registerContentObserver(Settings.Global.getUriFor(DIABLO), false, watch) }
                .onSuccess { diabloWatch = watch }
                .onFailure { Log.w(TAG, "the Diablo list is not watched: ${it.message}") }
        }
    }

    private fun unwatchDiablo(app: Context) {
        synchronized(watchLock) {
            if (inSession) return
            diabloWatch?.let { runCatching { app.contentResolver.unregisterContentObserver(it) } }
            diabloWatch = null
        }
    }

    private fun restore(app: Context) {
        if (!state(app).getBoolean(APPLIED, false)) {
            unwatchDiablo(app)
            return
        }
        val previous = state(app).getString(PREVIOUS, null)
        val wrote = state(app).getString(WROTE, null)
        runCatching {
            if (previous == null) return@runCatching false
            val read = parse(WirelessAdbFix.shell(app, readCommand())) ?: error("the mode list could not be read")
            when (val plan = putBack(read, app.packageName, wrote, previous)) {
                is PutBack.Write -> true.also { WirelessAdbFix.shell(app, writeCommand(plan.list)) }
                PutBack.Done -> true
                PutBack.Leave -> false
                is PutBack.Wait -> error(plan.why)
            }
        }.onSuccess { putBack ->
            state(app).edit().putBoolean(APPLIED, false).remove(PREVIOUS).remove(WROTE).commit()
            failures = 0
            unwatchDiablo(app)
            Log.i(TAG, if (putBack) "performance mode put back ($previous)" else "performance mode left as it is")
            SessionEvents.record("redmagic.mode_put_back", mapOf("mode" to previous, "left" to !putBack))
        }.onFailure {
            Log.w(TAG, "mode not put back yet: ${it.message}")
            if (failures == 0) SessionEvents.record("redmagic.mode_not_put_back", mapOf("why" to it.message))
            retryLater(app)
        }
    }
}
