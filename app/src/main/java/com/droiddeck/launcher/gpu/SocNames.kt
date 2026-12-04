package com.droiddeck.launcher.gpu

import android.os.Build

object SocNames {
    private val MODELS = mapOf(
        "SM8150" to "Snapdragon 855", "SM8250" to "Snapdragon 865", "SM8250-AC" to "Snapdragon 870",
        "SM8350" to "Snapdragon 888", "SM8450" to "Snapdragon 8 Gen 1", "SM8475" to "Snapdragon 8+ Gen 1",
        "SM8550" to "Snapdragon 8 Gen 2", "QCS8550" to "Snapdragon 8 Gen 2", "SM8650" to "Snapdragon 8 Gen 3",
        "SM8635" to "Snapdragon 8s Gen 3", "SM8735" to "Snapdragon 8s Gen 4",
        "SM8750" to "Snapdragon 8 Elite", "SM8750P" to "Snapdragon 8 Elite",
        "SM8850" to "Snapdragon 8 Elite Gen 5",
        "SM8975" to "Snapdragon 8 Elite Extreme Gen 6",
        "SM7325" to "Snapdragon 778G", "SM7450" to "Snapdragon 7 Gen 1", "SM7550" to "Snapdragon 7 Gen 3",
        "SM7675" to "Snapdragon 7+ Gen 3",
        "SM6375" to "Snapdragon 695",
<<<<<<< ours
        // Handheld parts: AYANEO Pocket FIT (SG8350P), Retroid Pocket Duo (CQ7790S).
        "SG8350P" to "Snapdragon G3 Gen 3", "CQ7790S" to "Dragonwing Q-7790",
=======
        "SC8380XP" to "Snapdragon X Elite", "X1E80100" to "Snapdragon X Elite", "X1E-80-100" to "Snapdragon X Elite",
        "X1E84100" to "Snapdragon X Elite", "X1E-84-100" to "Snapdragon X Elite",
        "X1E78100" to "Snapdragon X Elite", "X1E-78-100" to "Snapdragon X Elite",
        "X1P64100" to "Snapdragon X Plus", "X1P-64-100" to "Snapdragon X Plus",
        "X1P42100" to "Snapdragon X Plus", "X1P-42-100" to "Snapdragon X Plus",
>>>>>>> theirs
    )

    private val PLATFORMS = mapOf(
        "msmnile" to "Snapdragon 855/860", "kona" to "Snapdragon 865/870", "lahaina" to "Snapdragon 888",
        "taro" to "Snapdragon 8 Gen 1", "cape" to "Snapdragon 8+ Gen 1", "kalama" to "Snapdragon 8 Gen 2",
<<<<<<< ours
        "pineapple" to "Snapdragon 8 Gen 3", "sun" to "Snapdragon 8 Elite", "canoe" to "Snapdragon 8 Elite Gen 5",
=======
        "pineapple" to "Snapdragon 8 Gen 3", "sun" to "Snapdragon 8 Elite",
        "hamoa" to "Snapdragon X Elite", "purwa" to "Snapdragon X Plus",
        "sc8380xp" to "Snapdragon X Elite", "x1e80100" to "Snapdragon X Elite",
>>>>>>> theirs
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
