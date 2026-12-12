package com.droiddeck.launcher.core

import java.io.File

object CpuCores {
    val all: List<Int> by lazy { (0 until Runtime.getRuntime().availableProcessors()).toList() }

    fun maxGhz(core: Int): Double? =
        FileUtils.readString(File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq"))
            ?.trim()?.toLongOrNull()?.let { it / 1_000_000.0 }

    private fun readFreqs(): Map<Int, Double> {
        val freqs = HashMap<Int, Double>(all.size)
        for (core in all) {
            val ghz = maxGhz(core) ?: return emptyMap()
            freqs[core] = ghz
        }
        return freqs
    }

    fun nonPrimeCores(freqs: Map<Int, Double> = readFreqs()): Set<Int> {
        if (freqs.size <= 2) return emptySet()
        if (freqs.values.any { it <= 0.0 || it.isNaN() }) return emptySet()
        val max = freqs.values.maxOrNull() ?: return emptySet()
        val min = freqs.values.minOrNull() ?: return emptySet()
        if (max == min) return emptySet()
        val nonPrime = freqs.filterValues { it < max }.keys
        return if (nonPrime.size < 2 || nonPrime.size <= freqs.size - nonPrime.size) emptySet() else nonPrime
    }

    fun nonPrimeList(freqs: Map<Int, Double> = readFreqs()): String = format(nonPrimeCores(freqs))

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
}
