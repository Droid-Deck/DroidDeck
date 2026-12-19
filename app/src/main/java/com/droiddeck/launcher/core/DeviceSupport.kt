package com.droiddeck.launcher.core

import android.content.Context
import android.os.Build
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.gpu.VulkanInfo
import java.io.File

object DeviceSupport {
    private val adrenoGpu by lazy {
        adreno(File("/dev/kgsl-3d0"), File("/sys/class/kgsl/kgsl-3d0"), File("/vendor/lib64/hw/vulkan.adreno.so")) ||
            adrenoNamed(vulkanDeviceName())
    }

    fun adreno(): Boolean = adrenoGpu

    internal fun adreno(kgslNode: File, kgslSysfs: File, adrenoHal: File): Boolean =
        kgslNode.exists() || kgslSysfs.exists() || adrenoHal.exists()

    internal fun adreno(kgslNode: File, kgslSysfs: File, adrenoHal: File, vulkanName: String?): Boolean =
        adreno(kgslNode, kgslSysfs, adrenoHal) || adrenoNamed(vulkanName)

    internal fun adrenoNamed(vulkanName: String?): Boolean =
        vulkanName?.contains("Adreno", ignoreCase = true) == true

    private fun vulkanDeviceName(): String? {
        VulkanInfo.cachedOrNull()?.let { return it["device"] }
        if (!Build.HARDWARE.contains("qcom", ignoreCase = true)) return null
        return VulkanInfo.query()["device"]
    }

    fun switchTegra(): Boolean = Build.DEVICE == "nx" && Build.HARDWARE == "nx" &&
        File("/vendor/lib64/hw/vulkan.tegra.so").isFile

    fun graphicsAvailable(): Boolean = graphicsAvailable(adreno(), SystemVulkanDriver.isAvailable())

    internal fun graphicsAvailable(adreno: Boolean, powerVrReady: Boolean): Boolean = adreno || powerVrReady

    fun vkBridge(context: Context): Boolean =
        bridgeUsable() && !com.droiddeck.launcher.session.VenusComponent.wanted(context) &&
            com.droiddeck.launcher.session.SessionPrefs.vkBridge(context)

    fun mali(): Boolean = isMali

    private val isMali by lazy {
        !adreno() && (File("/dev/mali0").exists() ||
            com.droiddeck.launcher.gpu.GpuInfo.detect().family.name.startsWith("MALI"))
    }

    fun bridgeUsable(): Boolean = bridgeUsable(adreno(), SystemVulkanDriver.isAvailable())

    internal fun bridgeUsable(adreno: Boolean, systemDriverReady: Boolean): Boolean = !adreno && !systemDriverReady

    fun openDriverActive(context: Context): Boolean {
        if (adreno()) return false
        if (com.droiddeck.launcher.session.VenusComponent.wanted(context)) return false
        if (bridgeUsable() && com.droiddeck.launcher.session.SessionPrefs.vkBridge(context)) return false
        val linux = com.droiddeck.launcher.session.SessionPrefs.linuxDriver(context).ifEmpty { return false }
        return com.droiddeck.launcher.gpu.DriverPairs.isNonAdreno(com.droiddeck.launcher.gpu.DriverBundle.containing(context, linux, true)?.id)
    }

    fun canDraw(context: Context): Boolean = graphicsAvailable() || openDriverActive(context) || vkBridge(context) ||
        com.droiddeck.launcher.session.VenusComponent.wanted(context)

    fun gpuName(context: Context): String {
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN } else null
        return soc?.let { "$it (${Build.HARDWARE})" } ?: Build.HARDWARE.ifBlank { context.getString(R.string.gpu_this_gpu) }
    }

    fun lowLatencyWifiSafe(): Boolean = Build.VERSION.SDK_INT < 31 || Build.SOC_MODEL != "CQ8725S"
}
