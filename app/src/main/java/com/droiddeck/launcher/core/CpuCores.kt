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

    fun sustainedCores(
        speeds: Map<Int, Double> = all.mapNotNull { core -> maxGhz(core)?.let { core to it } }.toMap(),
    ): String {
        if (speeds.size < 8) return ""
        val perf = speeds.filterValues { it in 2.8..3.95 }.keys
        val prime = speeds.filterValues { it >= 4.0 }.keys
        return if (perf.size >= 6 && prime.isNotEmpty()) format(perf) else ""
    }
}
