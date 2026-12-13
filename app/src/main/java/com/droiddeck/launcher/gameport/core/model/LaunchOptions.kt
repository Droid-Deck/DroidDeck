package com.droiddeck.launcher.gameport.core.model

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/model/LaunchOptions.kt

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One way Steam says a game can be started: the arguments it is given, and what its developer calls that way, when they say.
 * [android] is true when Steam lists it for the Android start of the game and not for another system's.
 */
data class LaunchOption(val arguments: String, val description: String?, val vr: Boolean, val android: Boolean = false)

/** Where the arguments a game is started with come from. [wire] is how the relay writes it. */
enum class LaunchSource(val wire: String) {
    PLAYER("player"),

    /** The developer's list of the relay (see [GameDefaultsList.launchArgs]). */
    LIST("list"),
    STEAM("steam"),

    /** Nothing said anything, and no argument is given. */
    NONE("none"),
}

/** The arguments a game is started with, as one line (empty for none), and where they come from. */
@Serializable
data class LaunchChoice(val args: String, val source: LaunchSource) {
    /** True when the relay takes it: what does not fit is not sent, and the rest of the answer goes without it. */
    val sendable: Boolean get() = LaunchOptions.isLine(args) && (source != LaunchSource.NONE || args.isEmpty())
}

/**
 * What GamePort knows of the arguments of the runs of one game. Only a run GamePort started has known arguments: what it asked for waits in
 * [requested] until the game says it runs, in the process [pid].
 */
@Serializable
data class LaunchRecord(val applied: LaunchChoice? = null, val requested: LaunchChoice? = null, val requestedAt: Long = 0, val pid: Int = 0) {
    /** GamePort asks the game to start with [choice]. */
    fun asked(choice: LaunchChoice, at: Long): LaunchRecord = copy(requested = choice, requestedAt = at)

    /**
     * The game says it runs, in the process [process]. The same process as before is the same run: it keeps the arguments it started with, and
     * what was asked meanwhile only brought it back to the screen. A new process has what GamePort asked for a moment ago, or else was started
     * some other way and its arguments are not known.
     */
    fun running(process: Int, at: Long): LaunchRecord = when {
        process <= 0 -> this
        process == pid -> if (requested == null) this else copy(requested = null, requestedAt = 0)
        else -> LaunchRecord(applied = requested?.takeIf { at - requestedAt in 0..CLAIM_MS }, pid = process)
    }

    /** The arguments of the last run, or null when they are not known. A game that never said it ran has what GamePort asked for. */
    val inUse: LaunchChoice? get() = requested ?: applied

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        /** A game that GamePort starts says so within this time. */
        const val CLAIM_MS = 2 * 60 * 1000L

        private val json = Json { ignoreUnknownKeys = true }

        fun fromJson(text: String?): LaunchRecord = runCatching { json.decodeFromString(serializer(), text.orEmpty()) }.getOrDefault(LaunchRecord())
    }
}

/**
 * The arguments a game is started with. A Unity game reads them from the `unity` extra of the intent that starts it, and some decide from them
 * whether to run in VR: they look for a sign of it, find none and stop the VR after their logo, which leaves a black screen. Steam lists the
 * arguments of a game with the kind of start each belongs to, so the ones meant for VR can be given without the player having to know them.
 */
object LaunchOptions {
    const val UNITY_EXTRA = "unity"

    /** The relay's rule for a line of arguments: short, and a few characters only. */
    const val MAX_LINE = 120
    private val LINE = Regex("""[A-Za-z0-9 ._:=,+/\-]*""")

    fun isLine(args: String): Boolean = args.length <= MAX_LINE && LINE.matches(args)

    /** Unity's flags that make the engine load code or data from somewhere else. */
    private val LOADING_FLAGS = setOf("xrsdk-pre-init-library", "datafolder", "overridemonosearchpath", "monoprofiler")

    /**
     * The rule for a line of the developer's list, which comes from the network and is given to a game without anyone looking: stricter than [isLine], with no
     * path at all and none of the flags that load something. Steam's own arguments are not held to it.
     */
    fun isListLine(args: String): Boolean = isLine(args) && '/' !in args &&
        args.split(' ').none { it.startsWith("-") && it.substringBefore('=').trimStart('-').lowercase() in LOADING_FLAGS }

    private val VR_TYPES = setOf("vr", "openxr", "openvr")
    private val VR_WORD = Regex("""\bvr\b""", RegexOption.IGNORE_CASE)

    /** Words that turn "VR" into its opposite: "Play without VR", "Non-VR mode", "Flat screen", "No VR". */
    private val NOT_VR = Regex("""\b(no|non|not|without|sans)[\s\-_]*(vr|hmd|headset)\b|\b(flat|desktop|2d|monitor)\b|\bno[\-_]?vr\b|\bnohmd\b""", RegexOption.IGNORE_CASE)

    /**
     * True when an entry of Steam's list is meant for VR. Its type says so when it has one that Steam uses for VR (any other type, such as the
     * default one, says it is not). Without a type the developer's words decide, unless they negate it, and so do the arguments themselves.
     */
    fun isVr(type: String?, description: String?, arguments: String? = null): Boolean {
        val kind = type?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (kind != null) return kind in VR_TYPES
        if (arguments?.let(NOT_VR::containsMatchIn) == true) return false
        val words = description ?: return false
        return VR_WORD.containsMatchIn(words) && !NOT_VR.containsMatchIn(words)
    }

    /** A bare switch for VR (`-vr`, `--vr`, `vrmode`, `-xr`): the whole of the arguments, and nothing else that depends on a system or a runtime. */
    private val VR_SWITCH = Regex("""-{0,2}(vr|xr|vr_?mode)""", RegexOption.IGNORE_CASE)

    /**
     * True when an option can be given without the player knowing it. Steam files under VR arguments that pick a runtime (`forceSteam`), a graphics
     * API (`-d3d11`), a window or capture (`-windowed`, `-mrc`): those belong to the Windows start of the game and could break the Android one, so
     * they are offered but never picked alone. What is picked is an option meant for VR whose arguments are only a switch for it, or that Steam
     * lists for the Android start.
     */
    fun isSuggested(option: LaunchOption): Boolean =
        option.vr && (option.android || option.arguments.split(' ').filter { it.isNotEmpty() }.let { tokens -> tokens.isNotEmpty() && tokens.all(VR_SWITCH::matches) })

    /** What a game is given when the player has not chosen: the arguments of the options that can be given without asking. */
    fun preselected(options: List<LaunchOption>): Set<String> = options.filter(::isSuggested).map { it.arguments }.toSet()

    /** The switch an option sets: `-vrmode openvr` and `-vrmode oculus` set the same one, and so do `-ResX=800` and `-ResX=1280`. */
    fun switchOf(arguments: String): String {
        val first = arguments.trim().substringBefore(' ')
        return if (first.startsWith("-") || first.startsWith("+")) first.substringBefore('=').lowercase() else arguments.trim().lowercase()
    }

    /** What is picked once the player touches [argument]: picking one value of a switch lets go of the others. */
    fun toggled(picked: Set<String>, argument: String): Set<String> =
        if (argument in picked) picked - argument else picked.filterNot { switchOf(it) == switchOf(argument) }.toSet() + argument

    /** One option for each switch: where several are picked, the one Steam lists for the Android start, else the first listed. */
    private fun onePerSwitch(options: List<LaunchOption>): List<LaunchOption> {
        val kept = options.groupBy { switchOf(it.arguments) }.values.map { same -> same.firstOrNull { it.android } ?: same.first() }.toSet()
        return options.filter { it in kept }
    }

    /** The options the player can pick from: what Steam lists, and the flags of the developer's list that Steam does not. */
    fun offered(options: List<LaunchOption>, listed: String?): List<LaunchOption> =
        options + flags(listed.orEmpty()).distinct().filter { flag -> options.none { it.arguments == flag } }.map { LaunchOption(it, null, vr = false) }

    /** What the developer's list says for this start: like the arguments picked without asking, it is not for a flat game, nor for a device that is not a headset ([isVr] false). */
    fun applicable(listed: String?, isVr: Boolean?): String? = listed.takeIf { isVr != false }

    /**
     * The arguments to start a game with, flag by flag. The player's choice ([picked], null when there is none) wins, then what the developer's
     * list says ([listed], null when it says nothing, empty for no argument; see [applicable]), then Steam's list (see [chosen]).
     */
    fun effective(options: List<LaunchOption>, picked: Set<String>?, listed: String?, isVr: Boolean?): List<String> {
        val said = applicable(listed, isVr)
        return when {
            picked != null -> chosen(offered(options, said), picked, isVr)
            said != null -> flags(said)
            else -> chosen(options, null, isVr)
        }
    }

    /** [effective] as one line, with where it comes from. */
    fun resolve(options: List<LaunchOption>, picked: Set<String>?, listed: String?, isVr: Boolean?): LaunchChoice {
        val args = effective(options, picked, listed, isVr).joinToString(" ")
        val source = when {
            picked != null -> LaunchSource.PLAYER
            applicable(listed, isVr) != null -> LaunchSource.LIST
            args.isNotEmpty() -> LaunchSource.STEAM
            else -> LaunchSource.NONE
        }
        return LaunchChoice(args, source)
    }

    /**
     * The arguments to start a game with, in the order Steam lists them. [picked] is the player's choice (null when there is none), which wins;
     * without one a game that runs in VR gets the options that can be given without asking, and a flat game gets nothing.
     */
    fun chosen(options: List<LaunchOption>, picked: Set<String>?, isVr: Boolean?): List<String> {
        val wanted = picked ?: if (isVr == false) emptySet() else preselected(options)
        return onePerSwitch(options.filter { it.arguments in wanted }).map { it.arguments }
    }

    /**
     * Splits what Steam gives an entry into the flags it holds: `-vr -dx11` is `-vr` and `-dx11`, while `-game x` stays whole, since `x` is the value
     * of `-game`. Arguments that start with no flag stay as they are.
     */
    fun flags(arguments: String): List<String> {
        val tokens = arguments.split(' ').filter { it.isNotEmpty() }
        val out = mutableListOf<String>()
        tokens.forEach { token ->
            if (token.startsWith("-") || out.isEmpty()) out += token else out[out.lastIndex] = out.last() + " " + token
        }
        return out
    }

    /** What the `unity` extra holds for [arguments], or null when there is nothing to pass. */
    fun unityExtra(arguments: List<String>): String? = arguments.joinToString(" ").takeIf { it.isNotBlank() }
}
