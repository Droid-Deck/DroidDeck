package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.droiddeck.launcher.power.AutoStatus
import com.droiddeck.launcher.power.Bias
import com.droiddeck.launcher.power.Cluster
import com.droiddeck.launcher.power.ClusterLimit
import com.droiddeck.launcher.power.FanCurve
import com.droiddeck.launcher.power.FanMode
import com.droiddeck.launcher.power.ForeignLimit
import com.droiddeck.launcher.power.Gpu
import com.droiddeck.launcher.power.GpuLimit
import com.droiddeck.launcher.power.Hardware
import com.droiddeck.launcher.power.Limits
import com.droiddeck.launcher.power.PowerAccess
import com.droiddeck.launcher.power.PowerConfig
import com.droiddeck.launcher.power.PowerLive
import com.droiddeck.launcher.power.PowerManager
import com.droiddeck.launcher.power.PowerMode
import com.droiddeck.launcher.power.PowerPause

private val SAMPLE_HARDWARE = Hardware(
    listOf(
        Cluster(0, "0–2", listOf(307200, 441600, 556800, 672000, 787200, 902400, 1017600, 1113600, 1228800, 1344000, 1459200, 1555200, 1670400, 1785600, 1900800, 2016000)),
        Cluster(3, "3–6", listOf(499200, 614400, 729600, 844800, 940800, 1056000, 1171200, 1286400, 1401600, 1536000, 1651200, 1785600, 1920000, 2054400, 2188800, 2323200, 2457600, 2592000, 2707200, 2803200)),
        Cluster(7, "7", listOf(595200, 729600, 864000, 998400, 1132800, 1248000, 1363200, 1478400, 1593600, 1708800, 1843200, 1977600, 2092800, 2227200, 2342400, 2476800, 2592000, 2726400, 2841600, 2956800, 3187200)),
    ),
    Gpu(listOf(124_800_000L, 220_000_000L, 295_000_000L, 348_000_000L, 401_000_000L, 475_000_000L, 550_000_000L, 615_000_000L, 680_000_000L)),
    listOf("walt", "conservative", "powersave", "performance", "schedutil"),
)

private enum class PowerSample { OFF, AUTO, CUSTOM, CURVE, FOREIGN, READ_ONLY, PAUSED }

private fun fill(sample: PowerSample) {
    val ui = PowerManager.ui
    PowerManager.previewing = true
    val hw = SAMPLE_HARDWARE
    ui.hardware = if (sample == PowerSample.READ_ONLY) Hardware(emptyList(), null) else hw
    ui.access = if (sample == PowerSample.READ_ONLY) PowerAccess.NONE else PowerAccess.SERVICE
    ui.rootOffered = false
    ui.fanPresent = sample != PowerSample.READ_ONLY
    ui.fanScaled = true
    ui.tuners = if (sample == PowerSample.FOREIGN) listOf("ClusterTune") else emptyList()
    ui.perGame = true
    ui.paused = null
    ui.foreign = emptyList()
    ui.foreignPending = false
    ui.active = false
    ui.ceilings = emptyList()
    ui.current = hw.stock()
    ui.status = AutoStatus.HOLDING
    ui.live = PowerLive(fps = 60.0, socC = 68.0, displayChipC = 68, fanPercent = 44, watts = 11.8, clustersMhz = listOf(1113, 1536, 1708), batteryC = 36.0, hoursLeft = 2.4)
    ui.deviceMode = if (sample == PowerSample.READ_ONLY) null else 0
    ui.menus = sample == PowerSample.AUTO
    ui.onMenus = false
    ui.sleep = sample == PowerSample.AUTO
    ui.asleep = false
    val auto = PowerConfig(enabled = true, mode = PowerMode.AUTO, bias = Bias.COOL, targetFps = 60, fan = FanMode.STEADY, batteryLimitC = 40)
    ui.config = when (sample) {
        PowerSample.OFF, PowerSample.READ_ONLY -> PowerConfig()
        PowerSample.CUSTOM -> auto.copy(mode = PowerMode.CUSTOM, budget = 70, fan = FanMode.QUIET, governor = "schedutil")
        PowerSample.CURVE -> auto.copy(mode = PowerMode.CUSTOM, budget = 70, fan = FanMode.CURVE, fanCurve = FanCurve.DEFAULT)
        else -> auto
    }
    if (sample == PowerSample.READ_ONLY) ui.live = PowerLive(fps = 34.0, socC = 74.0, displayChipC = 74, watts = 6.2, batteryC = 41.0, hoursLeft = 1.6, thermalStatus = 2)
    if (sample == PowerSample.AUTO || sample == PowerSample.PAUSED) {
        ui.active = true
        ui.ceilings = listOf(9, 10, 11, 4)
        ui.current = Limits(
            mapOf(0 to ClusterLimit(307200, 1344000), 3 to ClusterLimit(499200, 1651200), 7 to ClusterLimit(595200, 1843200)),
            GpuLimit(minLevel = 8, maxLevel = 4),
        )
    }
    if (sample == PowerSample.CUSTOM || sample == PowerSample.CURVE) {
        ui.active = true
        ui.ceilings = listOf(8, 10, 11, 5)
    }
    if (sample == PowerSample.PAUSED) ui.paused = PowerPause.SOMETHING_ELSE
    if (sample == PowerSample.FOREIGN) {
        ui.foreignPending = true
        ui.foreign = listOf(
            ForeignLimit(ForeignLimit.Kind.CPU_MAX, 0, 2016, 1555), ForeignLimit(ForeignLimit.Kind.CPU_MAX, 1, 2803, 2054),
            ForeignLimit(ForeignLimit.Kind.CPU_MAX, 2, 3187, 2092),
        )
    }
}

@Composable
private fun PowerMenu(sample: PowerSample) {
    val context = androidx.compose.ui.platform.LocalContext.current
    remember(sample) {
        fill(sample)
        DrawerSectionState.openForPreview(
            context,
            listOf("power-manage", "power-mode", "power-now", "power-custom", "power-fan", "power-foreign", "power-readonly", "power-helps", "power-paused"),
        )
    }
    SessionMenuPage(SessionDrawerPage.POWER)
}

@Composable
internal fun SessionMenuPage(page: SessionDrawerPage) = PreviewHost {
    SessionDrawer(true, page, controllerActive = true, onPageChange = {}, a = sampleDrawerActions(true, false))
}

@DroidDeckPreviews @Composable private fun PowerOffPreview() = PowerMenu(PowerSample.OFF)
@DroidDeckPreviews @Composable private fun PowerAutoPreview() = PowerMenu(PowerSample.AUTO)
@DroidDeckPreviews @Composable private fun PowerCustomPreview() = PowerMenu(PowerSample.CUSTOM)
@DroidDeckPreviews @Composable private fun PowerCurvePreview() = PowerMenu(PowerSample.CURVE)
@DroidDeckPreviews @Composable private fun PowerForeignPreview() = PowerMenu(PowerSample.FOREIGN)
@DroidDeckPreviews @Composable private fun PowerReadOnlyPreview() = PowerMenu(PowerSample.READ_ONLY)
@DroidDeckPreviews @Composable private fun PowerPausedPreview() = PowerMenu(PowerSample.PAUSED)

internal val powerPreviewCases = listOf(
    PreviewCase("session-menu-power-off") { PowerMenu(PowerSample.OFF) },
    PreviewCase("session-menu-power-auto") { PowerMenu(PowerSample.AUTO) },
    PreviewCase("session-menu-power-custom") { PowerMenu(PowerSample.CUSTOM) },
    PreviewCase("session-menu-power-fan-curve") { PowerMenu(PowerSample.CURVE) },
    PreviewCase("session-menu-power-foreign") { PowerMenu(PowerSample.FOREIGN) },
    PreviewCase("session-menu-power-read-only") { PowerMenu(PowerSample.READ_ONLY) },
    PreviewCase("session-menu-power-paused") { PowerMenu(PowerSample.PAUSED) },
)
