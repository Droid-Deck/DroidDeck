package com.droiddeck.launcher.power

import android.content.Context
import org.json.JSONObject

enum class PowerMode { AUTO, CUSTOM }

/** What to do when something else already set clock limits before the session. */
enum class ForeignChoice { WORK_WITHIN, TAKE_OVER, READ_ONLY }

/**
 * Everything the Power page remembers for a game, or for all games. [budget] is the share of the way from the lowest
 * to the highest step that Custom allows every resource; the per-resource indexes override it once moved.
 */
data class PowerConfig(
    val enabled: Boolean = false,
    val mode: PowerMode = PowerMode.AUTO,
    val bias: Bias = Bias.COOL,
    val targetFps: Int = 60,
    val budget: Int = 100,
    val clusterMax: List<Int?> = emptyList(),
    val clusterMin: List<Int?> = emptyList(),
    val gpuMax: Int? = null,
    val gpuMin: Int? = null,
    val governor: String? = null,
    val performanceMode: Int? = null,
    val batteryLimitC: Int? = null,
    val fan: FanMode = FanMode.STOCK,
    val fanTargetC: Int = 72,
    val fanShiftC: Int = 0,
    val fanCurve: FanCurve = FanCurve.DEFAULT,
) {
    fun encode(): String = JSONObject().apply {
        put("enabled", enabled); put("mode", mode.name); put("bias", bias.name); put("fps", targetFps)
        put("budget", budget)
        put("cmax", clusterMax.joinToString(",") { it?.toString() ?: "" })
        put("cmin", clusterMin.joinToString(",") { it?.toString() ?: "" })
        gpuMax?.let { put("gmax", it) }
        governor?.let { put("gov", it) }
        gpuMin?.let { put("gmin", it) }
        performanceMode?.let { put("perf", it) }
        batteryLimitC?.let { put("batt", it) }
        put("fan", fan.name); put("fanT", fanTargetC); put("fanS", fanShiftC); put("curve", fanCurve.encode())
    }.toString()

    companion object {
        fun decode(text: String?): PowerConfig? = runCatching {
            val j = JSONObject(text!!)
            PowerConfig(
                enabled = j.optBoolean("enabled"),
                mode = enumOr(j.optString("mode"), PowerMode.AUTO),
                bias = enumOr(j.optString("bias"), Bias.COOL),
                targetFps = j.optInt("fps", 60).coerceIn(15, 240),
                budget = j.optInt("budget", 100).coerceIn(0, 100),
                clusterMax = ints(j.optString("cmax")),
                clusterMin = ints(j.optString("cmin")),
                gpuMax = if (j.has("gmax")) j.getInt("gmax") else null,
                gpuMin = if (j.has("gmin")) j.getInt("gmin") else null,
                performanceMode = if (j.has("perf")) j.getInt("perf").coerceIn(0, 9) else null,
                batteryLimitC = if (j.has("batt")) j.getInt("batt").coerceIn(30, 50) else null,
                governor = j.optString("gov").takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '_' } },
                fan = enumOr(j.optString("fan"), FanMode.STOCK),
                fanTargetC = j.optInt("fanT", 72).coerceIn(50, 95),
                fanShiftC = j.optInt("fanS", 0).coerceIn(-15, 15),
                fanCurve = FanCurve.decode(j.optString("curve")),
            )
        }.getOrNull()

        private fun ints(text: String) = if (text.isEmpty()) emptyList() else text.split(",").map { it.toIntOrNull() }

        private inline fun <reified E : Enum<E>> enumOr(name: String, fallback: E): E =
            enumValues<E>().firstOrNull { it.name == name } ?: fallback
    }
}

/** Remembered power settings: one set for all games and one per game that was given its own. */
object PowerStore {
    private const val FILE = "power"
    private const val DEFAULT_KEY = "config.default"
    private const val FOREIGN_KEY = "foreign.choice"
    private const val SNAPSHOT_KEY = "snapshot"

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private fun gameKey(game: String) = "config.game.$game"

    fun hasGameConfig(context: Context, game: String?): Boolean = game != null && prefs(context).contains(gameKey(game))

    fun load(context: Context, game: String?): PowerConfig {
        val p = prefs(context)
        val own = game?.let { PowerConfig.decode(p.getString(gameKey(it), null)) }
        return own ?: PowerConfig.decode(p.getString(DEFAULT_KEY, null)) ?: PowerConfig()
    }

    /** Saves to the game's own entry when it has one or [perGame] asks for one, else to the shared default. */
    fun save(context: Context, game: String?, config: PowerConfig, perGame: Boolean) {
        val key = if (game != null && (perGame || hasGameConfig(context, game))) gameKey(game) else DEFAULT_KEY
        prefs(context).edit().putString(key, config.encode()).apply()
    }

    fun forgetGame(context: Context, game: String?) {
        if (game != null) prefs(context).edit().remove(gameKey(game)).apply()
    }

    fun foreignChoice(context: Context): ForeignChoice? =
        prefs(context).getString(FOREIGN_KEY, null)?.let { name -> ForeignChoice.entries.firstOrNull { it.name == name } }

    fun setForeignChoice(context: Context, choice: ForeignChoice?) {
        prefs(context).edit().apply { if (choice == null) remove(FOREIGN_KEY) else putString(FOREIGN_KEY, choice.name) }.apply()
    }

    fun learned(context: Context, game: String?, fps: Int, bias: Bias): IntArray? =
        prefs(context).getString("learn.${game ?: "any"}.$fps.${bias.name}", null)
            ?.split(",")?.mapNotNull { it.toIntOrNull() }?.toIntArray()

    fun saveLearned(context: Context, game: String?, fps: Int, bias: Bias, ceilings: IntArray) {
        prefs(context).edit().putString("learn.${game ?: "any"}.$fps.${bias.name}", ceilings.joinToString(",")).apply()
    }

    /** Lower clocks on the Steam menus between games. One setting for all games, since the menus are not a game. */
    fun menus(context: Context): Boolean = prefs(context).getBoolean("menus", false)

    /** Lowest clocks and a quiet fan while the screen is off during a session. One setting for the whole device. */
    fun sleep(context: Context): Boolean = prefs(context).getBoolean("sleep", false)

    fun setSleep(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("sleep", on).apply()
    }

    fun setMenus(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("menus", on).apply()
    }

    fun snapshot(context: Context): String? = prefs(context).getString(SNAPSHOT_KEY, null)

    fun setSnapshot(context: Context, text: String?) {
        prefs(context).edit().apply { if (text == null) remove(SNAPSHOT_KEY) else putString(SNAPSHOT_KEY, text) }.commit()
    }
}
