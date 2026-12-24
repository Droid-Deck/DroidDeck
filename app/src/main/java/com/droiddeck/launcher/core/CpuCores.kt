package com.droiddeck.launcher.core

import java.io.File

object CpuCores {
    val all: List<Int> by lazy { (0 until Runtime.getRuntime().availableProcessors()).toList() }

    fun maxGhz(core: Int): Double? =
        FileUtils.readString(File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq"))
            ?.trim()?.toLongOrNull()?.let { it / 1_000_000.0 }

    fun parse(list: String): Set<Int> =
        list.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in all }.toSet()

    fun format(cores: Set<Int>): String = cores.sorted().joinToString(",")

    fun listOrAll(list: String): String {
        val cores = parse(list)
        return format(if (cores.isEmpty()) all.toSet() else cores)
    }

    fun gameLaunchList(list: String, clientPinned: Boolean): String =
        restrictionOrEmpty(list).ifEmpty { if (clientPinned) listOrAll("") else "" }

    fun restrictionOrEmpty(list: String): String {
        val cores = parse(list)
        return if (cores.isEmpty() || cores.size >= all.size) "" else format(cores)
    }

    /**
     * The cores the settings keep games on: [session] for all games, empty for every core, and [single] what
     * single games have in its place. Which game runs is not known here, so [single] is what any of them has.
     */
    data class GameCores(val session: Set<Int>, val single: Set<Int> = emptySet())

    fun gameCores(session: String, single: Collection<String>) =
        GameCores(parse(restrictionOrEmpty(session)), single.flatMapTo(HashSet()) { ranges(it) })

    // As droiddeck-game-env reads it: ranges such as 0-4, any decimal digits, and nothing if a part is wrong.
    private fun ranges(list: String): Set<Int> {
        val text = StringBuilder()
        var at = 0
        while (at < list.length) {
            val char = list.codePointAt(at)
            val digit = Character.digit(char, 10)
            if (digit >= 0) text.append(digit) else text.appendCodePoint(char)
            at += Character.charCount(char)
        }
        val cores = HashSet<Int>()
        // Python's strip() takes U+0085 for whitespace too.
        for (part in text.trim { it.isWhitespace() || it == '\u0085' }.toString().replace(" ", "").split(',')) {
            val (first, last) = RANGE.matchEntire(part)?.destructured ?: return emptySet()
            val range = first.toInt()..last.ifEmpty { first }.toInt()
            if (range.isEmpty()) return emptySet()
            cores += range
        }
        return cores
    }

    private val RANGE = Regex("([0-9]{1,3})(?:-([0-9]{1,3}))?")

    /** How fast each core is compared with the others. Empty if the kernel does not say it for all of them. */
    fun capacities(cpuDir: File = File("/sys/devices/system/cpu"), cores: List<Int> = all): Map<Int, Int> {
        val known = cores.mapNotNull { core ->
            FileUtils.readString(File(cpuDir, "cpu$core/cpu_capacity"))?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { core to it }
        }
        return if (known.size == cores.size) known.toMap() else emptyMap()
    }

    /**
     * The cores, of those [allowed], for background work that should not hold up a game: the ones games are kept
     * off, or the little ones if games may use every core. Empty if there are none.
     */
    fun besideGames(allowed: Set<Int>, games: GameCores, capacity: Map<Int, Int>): Set<Int> {
        val unused = if (games.session.isEmpty()) little(allowed, capacity) else allowed - games.session
        val free = unused - games.single
        val speeds = free.mapNotNull { capacity[it] }
        if (speeds.size < free.size) return free
        // Nothing waits for this work, so it goes to the slowest: they need the least power for it.
        val slowest = speeds.minOrNull()
        return free.filterTo(HashSet()) { capacity[it] == slowest }
    }

    // Less than half as fast as the fastest core: the middle one of three sizes is not little, a game needs it.
    private fun little(allowed: Set<Int>, capacity: Map<Int, Int>): Set<Int> {
        val fastest = capacity.values.maxOrNull() ?: return emptySet()
        return allowed.filterTo(HashSet()) { core -> capacity[core]?.let { it * 2 < fastest } == true }
    }

    /** The cores in an affinity mask as the kernel takes it, and the other way round. */
    fun ofMask(mask: ByteArray): Set<Int> =
        (0 until mask.size * 8).filterTo(HashSet()) { mask[it / 8].toInt() shr (it % 8) and 1 == 1 }

    fun toMask(cores: Set<Int>, bytes: Int): ByteArray = ByteArray(bytes).also { mask ->
        for (core in cores) mask[core / 8] = (mask[core / 8].toInt() or (1 shl core % 8)).toByte()
    }
}
