package com.droiddeck.launcher.power

import java.io.File

internal interface SysFs {
    fun read(path: String): String?
    fun list(path: String): List<String>
    fun readMany(paths: List<String>): Map<String, String?> = paths.associateWith { read(it) }
}

internal object RealSysFs : SysFs {
    override fun read(path: String): String? = runCatching { File(path).readText().trim() }.getOrNull()
    override fun list(path: String): List<String> = File(path).list()?.toList().orEmpty()
}

/** One cpufreq policy. [stepsKhz] ascends and always ends at the highest frequency the policy can boost to. */
data class Cluster(val policy: Int, val cores: String, val stepsKhz: List<Int>) {
    val lowest: Int get() = stepsKhz.first()
    val highest: Int get() = stepsKhz.last()
    val top: Int get() = stepsKhz.lastIndex

    fun indexAtOrBelow(khz: Int): Int = stepsKhz.indexOfLast { it <= khz }.coerceAtLeast(0)
    fun indexAtOrAbove(khz: Int): Int = stepsKhz.indexOfFirst { it >= khz }.let { if (it < 0) top else it }
}

/** Adreno power levels. kgsl numbers them from the fastest (0), so index [i] here maps to level `size - 1 - i`. */
data class Gpu(val stepsHz: List<Long>) {
    val top: Int get() = stepsHz.lastIndex
    fun levelOf(index: Int): Int = stepsHz.size - 1 - index
    fun indexOf(level: Int): Int = (stepsHz.size - 1 - level).coerceIn(0, top)
}

data class ClusterLimit(val minKhz: Int, val maxKhz: Int)

/** kgsl semantics: [maxLevel] is the fastest level allowed, [minLevel] the slowest, and a larger number is slower. */
data class GpuLimit(val minLevel: Int, val maxLevel: Int)

data class Limits(val cpu: Map<Int, ClusterLimit>, val gpu: GpuLimit?)

data class Hardware(val clusters: List<Cluster>, val gpu: Gpu?, val governors: List<String> = emptyList()) {
    val supported: Boolean get() = clusters.isNotEmpty()

    fun stock(): Limits = Limits(
        clusters.associate { it.policy to ClusterLimit(it.lowest, it.highest) },
        gpu?.let { GpuLimit(minLevel = it.stepsHz.lastIndex, maxLevel = 0) },
    )
}

/** A limit that is tighter than the device ships with, whoever set it. [cluster] is the index in [Hardware.clusters]. */
data class ForeignLimit(val kind: Kind, val cluster: Int, val shipsMhz: Int, val nowMhz: Int) {
    enum class Kind { CPU_MAX, GPU_MAX }
}

internal object PowerNodes {
    const val CPUFREQ = "/sys/devices/system/cpu/cpufreq"
    const val KGSL = "/sys/class/kgsl/kgsl-3d0"

    fun scalingMin(policy: Int) = "$CPUFREQ/policy$policy/scaling_min_freq"
    fun scalingMax(policy: Int) = "$CPUFREQ/policy$policy/scaling_max_freq"
    fun governor(policy: Int) = "$CPUFREQ/policy$policy/scaling_governor"
    fun curFreq(policy: Int) = "$CPUFREQ/policy$policy/scaling_cur_freq"
    const val GPU_MIN_LEVEL = "$KGSL/min_pwrlevel"
    const val GPU_MAX_LEVEL = "$KGSL/max_pwrlevel"
    const val GPU_FREQS = "$KGSL/gpu_available_frequencies"
    const val GPU_CLOCK_MHZ = "$KGSL/clock_mhz"
}

internal object HardwareProbe {
    fun read(fs: SysFs = RealSysFs): Hardware {
        val clusters = fs.list(PowerNodes.CPUFREQ)
            .mapNotNull { name -> name.removePrefix("policy").takeIf { name.startsWith("policy") }?.toIntOrNull() }
            .sorted()
            .mapNotNull { cluster(fs, it) }
        val governors = clusters.firstOrNull()?.let { fs.read("${PowerNodes.CPUFREQ}/policy${it.policy}/scaling_available_governors") }
            ?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }.orEmpty()
        return Hardware(clusters, gpu(fs), governors)
    }

    private fun cluster(fs: SysFs, policy: Int): Cluster? {
        val dir = "${PowerNodes.CPUFREQ}/policy$policy"
        val steps = fs.read("$dir/scaling_available_frequencies")?.split(Regex("\\s+"))
            ?.mapNotNull { it.toIntOrNull() }.orEmpty().toMutableSet()
        fs.read("$dir/cpuinfo_max_freq")?.toIntOrNull()?.let { steps.add(it) }
        fs.read("$dir/cpuinfo_min_freq")?.toIntOrNull()?.let { steps.add(it) }
        if (steps.size < 2) return null
        val cores = fs.read("$dir/related_cpus")?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }.orEmpty()
        return Cluster(policy, coreRange(cores), steps.sorted())
    }

    private fun gpu(fs: SysFs): Gpu? {
        val steps = fs.read(PowerNodes.GPU_FREQS)?.split(Regex("\\s+"))?.mapNotNull { it.toLongOrNull() }.orEmpty()
        return if (steps.size < 2) null else Gpu(steps.sorted())
    }

    fun limits(fs: SysFs, hw: Hardware): Limits? {
        val paths = hw.clusters.flatMap { listOf(PowerNodes.scalingMin(it.policy), PowerNodes.scalingMax(it.policy)) } +
            if (hw.gpu != null) listOf(PowerNodes.GPU_MIN_LEVEL, PowerNodes.GPU_MAX_LEVEL) else emptyList()
        val values = fs.readMany(paths)
        val cpu = HashMap<Int, ClusterLimit>()
        for (c in hw.clusters) {
            val min = values[PowerNodes.scalingMin(c.policy)]?.toIntOrNull() ?: return null
            val max = values[PowerNodes.scalingMax(c.policy)]?.toIntOrNull() ?: return null
            cpu[c.policy] = ClusterLimit(min, max)
        }
        val gpu = hw.gpu?.let {
            val min = values[PowerNodes.GPU_MIN_LEVEL]?.toIntOrNull()
            val max = values[PowerNodes.GPU_MAX_LEVEL]?.toIntOrNull()
            if (min != null && max != null) GpuLimit(min, max) else null
        }
        return Limits(cpu, gpu)
    }

    fun governors(fs: SysFs, hw: Hardware): Map<Int, String> =
        fs.readMany(hw.clusters.map { PowerNodes.governor(it.policy) }).entries
            .mapNotNull { (path, value) -> hw.clusters.firstOrNull { PowerNodes.governor(it.policy) == path }?.policy?.let { p -> value?.let { p to it } } }
            .toMap()

    /** Just the ceilings: the floors belong to the vendor's performance service and change every second or two. */
    fun ceilings(fs: SysFs, hw: Hardware): Limits? {
        val paths = hw.clusters.map { PowerNodes.scalingMax(it.policy) } + if (hw.gpu != null) listOf(PowerNodes.GPU_MAX_LEVEL) else emptyList()
        val values = fs.readMany(paths)
        val cpu = HashMap<Int, ClusterLimit>()
        for (c in hw.clusters) {
            val max = values[PowerNodes.scalingMax(c.policy)]?.toIntOrNull() ?: return null
            cpu[c.policy] = ClusterLimit(c.lowest, max)
        }
        val gpu = hw.gpu?.let { values[PowerNodes.GPU_MAX_LEVEL]?.toIntOrNull()?.let { max -> GpuLimit(it.top, max) } }
        return Limits(cpu, gpu)
    }

    fun coreRange(cores: List<String>): String {
        val ids = cores.mapNotNull { it.toIntOrNull() }.sorted()
        if (ids.isEmpty()) return ""
        val parts = ArrayList<String>()
        var start = ids.first()
        var prev = start
        for (id in ids.drop(1) + Int.MAX_VALUE) {
            if (id == prev + 1) { prev = id; continue }
            parts += if (start == prev) "$start" else "$start–$prev"
            start = id
            prev = id
        }
        return parts.joinToString(", ")
    }
}

/** Ceilings below what the device ships with. Floors are not reported: the vendor's own service moves them. */
internal object ForeignLimits {
    fun detect(hw: Hardware, now: Limits): List<ForeignLimit> {
        val out = ArrayList<ForeignLimit>()
        for ((i, c) in hw.clusters.withIndex()) {
            val l = now.cpu[c.policy] ?: continue
            if (l.maxKhz < c.highest) out += ForeignLimit(ForeignLimit.Kind.CPU_MAX, i, c.highest / 1000, l.maxKhz / 1000)
        }
        val gpu = hw.gpu
        val g = now.gpu
        if (gpu != null && g != null && g.maxLevel > 0) {
            fun mhz(level: Int) = (gpu.stepsHz[gpu.indexOf(level)] / 1_000_000).toInt()
            out += ForeignLimit(ForeignLimit.Kind.GPU_MAX, 0, mhz(0), mhz(g.maxLevel))
        }
        return out
    }
}
