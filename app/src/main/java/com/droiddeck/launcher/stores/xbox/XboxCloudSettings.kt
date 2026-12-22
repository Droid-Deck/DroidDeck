package com.droiddeck.launcher.stores.xbox

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

data class XboxCloudSettings(
    val resolution: String = "1080p",
    val region: String = "",
    val language: String = "",
    val codec: String = "default",
    val bitrateMbps: Int = 0,
    val preventDrops: Boolean = false,
    val statsLevel: Int = 0,
    val statsLayout: String = "horizontal",
    val statsCorner: String = "right",
    val volume: Int = 100,
    val rumble: Int = 100,
    val maxFps: Int = 0,
    val brightness: Int = 0,
    val contrast: Int = 0,
    val gamma: Float = 1f,
    val saturation: Int = 100,
    val sharpen: Int = 0,
    val sharpenMode: String = "cas",
    val deband: Int = 0,
    val fxaa: Boolean = false,
    val toon: Boolean = false,
    val crt: Boolean = false,
    val ntsc: Boolean = false,
    val playerEngine: String = "web",
    val frameGen: String = "ddfg",
    val fpsLimit: Int = 0,
    val fpsCustomOn: Boolean = false,
    val fpsCustom: Int = 60,
    val instantInput: Boolean = true,
    val smallBuffer: Boolean = false,
    val fastDecoder: Boolean = true,
    val zeroCopy: Boolean = false,
) {
    val fpsTarget get() = if (fpsCustomOn) fpsCustom else fpsLimit

    val osName get() = when (resolution) { "720p" -> "android"; "1080p_hq" -> "tizen"; else -> "windows" }

    fun toJson(): String = JSONObject()
        .put("resolution", resolution).put("region", region).put("language", language).put("codec", codec)
        .put("bitrateMbps", bitrateMbps).put("preventDrops", preventDrops).put("statsLevel", statsLevel).put("statsLayout", statsLayout).put("statsCorner", statsCorner)
        .put("volume", volume).put("rumble", rumble).put("maxFps", maxFps).put("brightness", brightness).put("contrast", contrast)
        .put("gamma", gamma.toDouble()).put("saturation", saturation).put("sharpen", sharpen).put("sharpenMode", sharpenMode)
        .put("deband", deband).put("fxaa", fxaa).put("toon", toon).put("crt", crt).put("ntsc", ntsc)
        .put("playerEngine", playerEngine).put("frameGen", frameGen)
        .put("fpsLimit", fpsLimit).put("fpsCustomOn", fpsCustomOn).put("fpsCustom", fpsCustom)
        .put("instantInput", instantInput).put("smallBuffer", smallBuffer).put("fastDecoder", fastDecoder).put("zeroCopy", zeroCopy)
        .toString()

    fun withoutEffects() = copy(brightness = 0, contrast = 0, gamma = 1f, saturation = 100, sharpen = 0, sharpenMode = "cas",
        deband = 0, fxaa = false, toon = false, crt = false, ntsc = false)

    fun withChangesFrom(previous: XboxCloudSettings, updated: XboxCloudSettings): XboxCloudSettings = copy(
        resolution = if (updated.resolution != previous.resolution) updated.resolution else resolution,
        region = if (updated.region != previous.region) updated.region else region,
        language = if (updated.language != previous.language) updated.language else language,
        codec = if (updated.codec != previous.codec) updated.codec else codec,
        bitrateMbps = if (updated.bitrateMbps != previous.bitrateMbps) updated.bitrateMbps else bitrateMbps,
        preventDrops = if (updated.preventDrops != previous.preventDrops) updated.preventDrops else preventDrops,
        statsLevel = if (updated.statsLevel != previous.statsLevel) updated.statsLevel else statsLevel,
        statsLayout = if (updated.statsLayout != previous.statsLayout) updated.statsLayout else statsLayout,
        statsCorner = if (updated.statsCorner != previous.statsCorner) updated.statsCorner else statsCorner,
        volume = if (updated.volume != previous.volume) updated.volume else volume,
        rumble = if (updated.rumble != previous.rumble) updated.rumble else rumble,
        maxFps = if (updated.maxFps != previous.maxFps) updated.maxFps else maxFps,
        brightness = if (updated.brightness != previous.brightness) updated.brightness else brightness,
        contrast = if (updated.contrast != previous.contrast) updated.contrast else contrast,
        gamma = if (updated.gamma != previous.gamma) updated.gamma else gamma,
        saturation = if (updated.saturation != previous.saturation) updated.saturation else saturation,
        sharpen = if (updated.sharpen != previous.sharpen) updated.sharpen else sharpen,
        sharpenMode = if (updated.sharpenMode != previous.sharpenMode) updated.sharpenMode else sharpenMode,
        deband = if (updated.deband != previous.deband) updated.deband else deband,
        fxaa = if (updated.fxaa != previous.fxaa) updated.fxaa else fxaa,
        toon = if (updated.toon != previous.toon) updated.toon else toon,
        crt = if (updated.crt != previous.crt) updated.crt else crt,
        ntsc = if (updated.ntsc != previous.ntsc) updated.ntsc else ntsc,
        playerEngine = if (updated.playerEngine != previous.playerEngine) updated.playerEngine else playerEngine,
        frameGen = if (updated.frameGen != previous.frameGen) updated.frameGen else frameGen,
        fpsLimit = if (updated.fpsLimit != previous.fpsLimit) updated.fpsLimit else fpsLimit,
        fpsCustomOn = if (updated.fpsCustomOn != previous.fpsCustomOn) updated.fpsCustomOn else fpsCustomOn,
        fpsCustom = if (updated.fpsCustom != previous.fpsCustom) updated.fpsCustom else fpsCustom,
        instantInput = if (updated.instantInput != previous.instantInput) updated.instantInput else instantInput,
        smallBuffer = if (updated.smallBuffer != previous.smallBuffer) updated.smallBuffer else smallBuffer,
        fastDecoder = if (updated.fastDecoder != previous.fastDecoder) updated.fastDecoder else fastDecoder,
        zeroCopy = if (updated.zeroCopy != previous.zeroCopy) updated.zeroCopy else zeroCopy,
    )

    companion object {
        private const val PREFS = "xbox_cloud"
        private const val KEY = "settings"
        private const val FILE_NAME = "xbox_cloud_settings.json"

        private fun settingsFile(context: Context) = File(context.filesDir, FILE_NAME)

        fun load(context: Context): XboxCloudSettings {
            val file = settingsFile(context)
            val fromFile = runCatching { if (file.isFile) file.readText() else null }.getOrNull()?.let(::decodeOrNull)
            if (fromFile != null) return fromFile
            return decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
        }

        internal fun decode(text: String?): XboxCloudSettings = decodeOrNull(text) ?: XboxCloudSettings()

        private fun decodeOrNull(text: String?): XboxCloudSettings? = runCatching {
            val json = JSONObject(text ?: return null)
            val d = XboxCloudSettings()
            XboxCloudSettings(
                resolution = json.optString("resolution", d.resolution).takeIf { it in setOf("720p", "1080p", "1080p_hq") } ?: d.resolution,
                region = json.optString("region", d.region).take(64), language = json.optString("language", d.language).take(16),
                codec = json.optString("codec", d.codec).takeIf { it in setOf("default", "high", "normal", "low") } ?: d.codec,
                bitrateMbps = json.optInt("bitrateMbps", d.bitrateMbps).coerceIn(0, 100),
                preventDrops = json.optBoolean("preventDrops", d.preventDrops),
                statsLevel = json.optInt("statsLevel", d.statsLevel).coerceIn(0, 4),
                statsLayout = json.optString("statsLayout", d.statsLayout).takeIf { it == "vertical" } ?: "horizontal",
                statsCorner = json.optString("statsCorner", d.statsCorner).takeIf { it == "left" } ?: "right",
                volume = json.optInt("volume", d.volume).coerceIn(100, 300), rumble = json.optInt("rumble", d.rumble).coerceIn(0, 100),
                maxFps = json.optInt("maxFps", d.maxFps).coerceIn(0, 120),
                brightness = json.optInt("brightness", d.brightness).coerceIn(-50, 50), contrast = json.optInt("contrast", d.contrast).coerceIn(-100, 100),
                gamma = json.optDouble("gamma", 1.0).toFloat().coerceIn(0.5f, 3f), saturation = json.optInt("saturation", d.saturation).coerceIn(0, 200),
                sharpen = json.optInt("sharpen", d.sharpen).coerceIn(0, 10),
                sharpenMode = json.optString("sharpenMode", d.sharpenMode).takeIf { it == "usm" } ?: "cas",
                deband = json.optInt("deband", d.deband).coerceIn(0, 8),
                fxaa = json.optBoolean("fxaa"), toon = json.optBoolean("toon"), crt = json.optBoolean("crt"), ntsc = json.optBoolean("ntsc"),
                playerEngine = json.optString("playerEngine", d.playerEngine).takeIf { it == "native" } ?: "web",
                frameGen = json.optString("frameGen", d.frameGen).let { if (it == "winfg") "ddfg" else it }
                    .takeIf { it in XboxNativeVideo.ALL_MODES } ?: d.frameGen,
                fpsLimit = json.optInt("fpsLimit", d.fpsLimit).takeIf { it in setOf(0, 30, 45, 60, 120, 144, 165) } ?: 0,
                fpsCustomOn = json.optBoolean("fpsCustomOn", d.fpsCustomOn),
                fpsCustom = json.optInt("fpsCustom", d.fpsCustom).coerceIn(10, 165),
                instantInput = json.optBoolean("instantInput", d.instantInput), smallBuffer = json.optBoolean("smallBuffer", d.smallBuffer),
                fastDecoder = json.optBoolean("fastDecoder", d.fastDecoder), zeroCopy = json.optBoolean("zeroCopy", d.zeroCopy),
            )
        }.getOrNull()

        fun save(context: Context, settings: XboxCloudSettings): Boolean =
            save(context, settings, context.filesDir) { tmp, target -> tmp.renameTo(target) }

        internal fun save(
            context: Context,
            settings: XboxCloudSettings,
            dir: File,
            rename: (File, File) -> Boolean,
        ): Boolean {
            val json = settings.toJson()
            val target = File(dir, FILE_NAME)
            val savedFile = runCatching {
                dir.mkdirs()
                val tmp = File.createTempFile("$FILE_NAME.", ".tmp", dir)
                try {
                    tmp.writeText(json)
                    if (!rename(tmp, target)) throw java.io.IOException("renameTo ${target.path} failed")
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }
            }.isSuccess
            if (!savedFile) {
                Log.w("XboxCloudSettings", "could not write ${target.path}")
                return false
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, json).apply()
            return true
        }

        val LANGUAGES = listOf("" to "Device language", "en-US" to "English (US)", "en-GB" to "English (UK)", "de-DE" to "Deutsch",
            "es-ES" to "Español (España)", "es-MX" to "Español (México)", "fr-FR" to "Français", "it-IT" to "Italiano",
            "ja-JP" to "日本語", "ko-KR" to "한국어", "nl-NL" to "Nederlands", "pl-PL" to "Polski", "pt-BR" to "Português (Brasil)",
            "pt-PT" to "Português (Portugal)", "ru-RU" to "Русский", "sv-SE" to "Svenska", "tr-TR" to "Türkçe", "zh-CN" to "中文 (简体)",
            "zh-TW" to "中文 (繁體)")
    }
}
