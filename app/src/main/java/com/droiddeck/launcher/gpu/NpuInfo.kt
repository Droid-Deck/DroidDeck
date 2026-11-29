package com.droiddeck.launcher.gpu

import java.io.File

/** What this device's Qualcomm Hexagon NPU would offer a neural upscaler, and whether the app can reach it. */
object NpuInfo {
    enum class Hexagon(val arch: String, val vtcmMb: Int) {
        V68("v68", 4), V69("v69", 4), V73("v73", 4), V75("v75", 8), V79("v79", 8), V81("v81", 8),
    }

    enum class Access { OPEN, BROKERED, NO_NODE, DENIED }

    data class Status(
        val hexagon: Hexagon?,
        val node: String?,
        val access: Access,
        val qnnRuntime: Boolean,
    ) {
        val usable: Boolean get() = hexagon != null && (access == Access.OPEN || access == Access.BROKERED) && qnnRuntime
    }

    private val BY_MODEL = mapOf(
        "SM8350" to Hexagon.V68, "SM8450" to Hexagon.V69, "SM8475" to Hexagon.V69,
        "SM8550" to Hexagon.V73, "QCS8550" to Hexagon.V73, "SM8650" to Hexagon.V75,
        "SM8750" to Hexagon.V79, "SM8850" to Hexagon.V81,
    )
    private val BY_PLATFORM = mapOf(
        "lahaina" to Hexagon.V68, "taro" to Hexagon.V69, "cape" to Hexagon.V69, "kalama" to Hexagon.V73,
        "pineapple" to Hexagon.V75, "sun" to Hexagon.V79, "canoe" to Hexagon.V81,
    )

    // The compute DSP is the one that runs HTP graphs; /dev/adsprpc-smd is the pre-5.x name of the same service.
    internal val NODES = listOf("/dev/fastrpc-cdsp", "/dev/adsprpc-smd", "/dev/cdsprpc-smd")
    // Qualcomm's dspservice hands an app a FastRPC fd over binder when the node itself is closed to apps.
    internal const val DSP_SERVICE_MANIFEST = "/vendor/etc/vintf/manifest/vendor.qti.hardware.dsp-service.xml"
    internal val QNN_LIBS = listOf("libQnnHtp.so", "libQnnSystem.so")

    fun hexagon(
        model: String = SocNames.model(),
        platform: String = GpuInfo.systemProperty("ro.board.platform"),
    ): Hexagon? = BY_MODEL[SocNames.normalizedModel(model)] ?: BY_PLATFORM[platform.trim().lowercase()]

    /** `canWrite` is access(2) for the app's own uid, so it answers for DAC but not SELinux. */
    internal fun access(nodes: List<File>, broker: File = File(DSP_SERVICE_MANIFEST)): Pair<File?, Access> {
        val present = nodes.firstOrNull { it.exists() } ?: return null to Access.NO_NODE
        val access = when {
            present.canRead() && present.canWrite() -> Access.OPEN
            broker.exists() -> Access.BROKERED
            else -> Access.DENIED
        }
        return present to access
    }

    fun detect(nativeLibDir: File?, hexagon: Hexagon? = hexagon()): Status {
        val (node, access) = access(NODES.map(::File))
        val qnn = nativeLibDir != null && QNN_LIBS.all { File(nativeLibDir, it).exists() }
        return Status(hexagon, node?.path, access, qnn)
    }

    fun rows(status: Status): List<Pair<String, String>> = buildList {
        add("Hexagon" to (status.hexagon?.let { "${it.arch} (${it.vtcmMb} MB VTCM)" } ?: "not recognised"))
        add("FastRPC node" to when (status.access) {
            Access.NO_NODE -> "none found"
            Access.OPEN -> "${status.node} (app can open it)"
            Access.BROKERED -> "${status.node} (closed to apps; the DSP service can hand over a descriptor)"
            Access.DENIED -> "${status.node} (app cannot open it)"
        })
        add("QNN runtime" to if (status.qnnRuntime) "bundled" else "not bundled")
        add("Neural upscaling" to if (status.usable) "possible" else "not available")
    }
}
