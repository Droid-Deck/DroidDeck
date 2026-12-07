package com.droiddeck.launcher.core

import android.os.Build
import java.io.File

object CpuFeatures {
    internal fun lacksAtomics(cpuInfo: String): Boolean {
        val cores = cpuInfo.lineSequence()
            .filter { it.substringBefore(':').trim() == "Features" }
            .map { it.substringAfter(':').trim().split(Regex("\\s+")) }
            .toList()
        return cores.isNotEmpty() && cores.any { "atomics" !in it }
    }

    val lacksAtomics: Boolean by lazy {
        runCatching { lacksAtomics(File("/proc/cpuinfo").readText()) }.getOrDefault(false)
    }

    internal fun needsArmv8Proton(abis: Collection<String>, cpuInfo: String): Boolean =
        abis.any { it.equals("arm64-v8a", ignoreCase = true) } && lacksAtomics(cpuInfo)

    /** Only baseline ARM64 devices need the additional ARMv8.0 Proton build in their tool list. */
    val needsArmv8Proton: Boolean by lazy {
        needsArmv8Proton(Build.SUPPORTED_ABIS.toList(), runCatching { File("/proc/cpuinfo").readText() }.getOrDefault(""))
    }
}
