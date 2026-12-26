package com.droiddeck.launcher.gpu

import android.os.Build

object SocNames {
    private val MODELS = mapOf(
        "SM8150" to "Snapdragon 855", "SM8150-AC" to "Snapdragon 855+/860",
        "SM8250" to "Snapdragon 865", "SM8250-AC" to "Snapdragon 870",
        "SM8350" to "Snapdragon 888", "SM8350-AC" to "Snapdragon 888+", "SM8450" to "Snapdragon 8 Gen 1", "SM8475" to "Snapdragon 8+ Gen 1",
        "SM8550" to "Snapdragon 8 Gen 2", "QCS8550" to "Snapdragon 8 Gen 2", "SM8650" to "Snapdragon 8 Gen 3",
        "SM8635" to "Snapdragon 8s Gen 3", "SM8735" to "Snapdragon 8s Gen 4",
        "SM8750" to "Snapdragon 8 Elite", "SM8750P" to "Snapdragon 8 Elite",
        "SM8850" to "Snapdragon 8 Elite Gen 5",
        "SM8975" to "Snapdragon 8 Elite Extreme Gen 6",
        "SM7325" to "Snapdragon 778G", "SM7450" to "Snapdragon 7 Gen 1", "SM7550" to "Snapdragon 7 Gen 3",
        "SM7675" to "Snapdragon 7+ Gen 3",
        "SM6375" to "Snapdragon 695",
        "SM7150" to "Snapdragon 730/730G", "SM7150-AA" to "Snapdragon 730",
        "SM7150-AB" to "Snapdragon 730G", "SM7150-AC" to "Snapdragon 732G",
        "SDM730" to "Snapdragon 730", "SDM730G" to "Snapdragon 730G",
        // Handheld parts: AYANEO Pocket EVO (SG8275), AYANEO Pocket FIT (SG8350P), Retroid Pocket Duo (CQ7790S), AYN Odin 3 Portal (CQ8725S).
        "SG8275" to "Snapdragon G3x Gen 2",
        "SG8350P" to "Snapdragon G3 Gen 3", "CQ7790S" to "Dragonwing Q-7790", "CQ8725S" to "Dragonwing Q-8750",
    )

    private val PLATFORMS = mapOf(
        "msmnile" to "Snapdragon 855/860", "kona" to "Snapdragon 865/870", "lahaina" to "Snapdragon 888",
        "taro" to "Snapdragon 8 Gen 1", "cape" to "Snapdragon 8+ Gen 1", "kalama" to "Snapdragon 8 Gen 2",
        "pineapple" to "Snapdragon 8 Gen 3", "sun" to "Snapdragon 8 Elite", "canoe" to "Snapdragon 8 Elite Gen 5",
    )

    fun model(prop: (String) -> String = GpuInfo::systemProperty): String {
        val sdk = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.takeIf { it != Build.UNKNOWN }.orEmpty() else ""
        return listOf(prop("ro.soc.model"), prop("ro.vendor.qti.soc_model"), sdk, prop("ro.fota.platform"))
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.equals(Build.UNKNOWN, ignoreCase = true) && !Regex("(?i)^msm_\\d").containsMatchIn(it) }
            .orEmpty()
    }

    internal fun normalizedModel(model: String): String = model.trim().uppercase().removePrefix("QTI ").trim()

    /**
     * The exact model's name; the board platform's family only for an empty model or a phone "SM" part, since
     * different chips share a platform (the Retroid Pocket Duo's CQ7790S and the Snapdragon 8 Elite are both "sun").
     */
    fun name(model: String, platform: String = GpuInfo.systemProperty("ro.board.platform")): String? {
        val m = normalizedModel(model)
        MODELS[m]?.let { return it }
        // From 8 Gen 2 on, -AC is the "for Galaxy" bin of the same chip; other suffixes are different chips.
        MODELS[m.removeSuffix("-AC")]?.let { return it }
        if (m.isNotEmpty() && !m.startsWith("SM")) return null
        return PLATFORMS[platform.lowercase()]?.let { "$it family" }
    }

    // Without label's platform-family guess: a rebadged chip such as the Duo's CQ7790S reports a platform it is not.
    fun plainName(model: String = model(), maker: String = manufacturer()): String =
        MODELS[normalizedModel(model)]?.let { "$it ($model)" } ?: "$maker $model".trim()

    private fun manufacturer(): String =
        if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.takeIf { it != Build.UNKNOWN }.orEmpty() else ""

    fun label(model: String = model(), platform: String = GpuInfo.systemProperty("ro.board.platform")): String {
        val name = name(model, platform)
        return when {
            name != null && model.isNotEmpty() -> "$name ($model)"
            name != null -> name
            else -> model
        }
    }
}
