package com.droiddeck.launcher.session

/**
 * Settings > Performance > Graphics memory limit: every Vulkan program in the session (DXVK, VKD3D-Proton, Zink, native
 * Vulkan games) sees a device-local heap and budget no larger than this, so games that size their texture streaming
 * from the reported video memory use less of the shared RAM. Allocations are not refused (tools/gpuload, vram_cap).
 */
object VramCap {
    const val OFF = 0
    val CHOICES_MB = listOf(OFF, 2048, 3072, 4096, 6144)

    /** A limit at or above the device's RAM would not lower anything the driver reports. */
    fun choices(totalRamMb: Long): List<Int> = CHOICES_MB.filter { it == OFF || it < totalRamMb }

    fun guestEnv(mb: Int): List<String> =
        if (mb > OFF) listOf("DROIDDECK_VRAM_CAP=1", "DROIDDECK_VRAM_CAP_MB=$mb") else emptyList()
}
