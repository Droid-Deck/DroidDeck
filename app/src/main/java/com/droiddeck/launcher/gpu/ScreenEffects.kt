package com.droiddeck.launcher.gpu

import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import org.json.JSONObject
import kotlin.math.abs

data class ScreenEffects(
    val brightness: Int = 0,
    val contrast: Int = 0,
    val gamma: Float = 1f,
    val saturation: Int = 100,
    val cas: Boolean = false,
    val casLevel: Int = 50,
    val hdr: Boolean = false,
    val deband: Boolean = false,
    val debandStrength: Int = 100,
    val aaMode: Int = AA_OFF,
    val toon: Boolean = false,
    val crtMode: Int = CRT_OFF,
    val crtCurvature: Boolean = false,
    val ntsc: Boolean = false,
) {
    val fxaa: Boolean get() = aaMode == AA_FXAA
    val smaa: Boolean get() = aaMode == AA_SMAA
    val crt: Boolean get() = crtMode != CRT_OFF
    val effectiveCas: Int get() = if (cas) casLevel else 0

    val any: Boolean get() = brightness != 0 || contrast != 0 || abs(gamma - 1f) > 0.005f || saturation != 100 ||
        effectiveCas > 0 || hdr || deband || aaMode != AA_OFF || toon || crtMode != CRT_OFF || ntsc

    fun push(upscaler: Int) {
        WaylandCompositor.nativeSetCas(cas, casLevel)
        WaylandCompositor.nativeSetHdr(hdr && !SessionState.hdrDisplay)
        WaylandCompositor.nativeSetDeband(deband, debandStrength)
        WaylandCompositor.nativeSetScreenEffects(brightness.toFloat(), contrast.toFloat(), gamma, saturation.toFloat(), aaMode, toon, crtMode, crtCurvature, ntsc)
        WaylandCompositor.nativeSetLookName(ScreenEffectLooks.match(this, upscaler)?.name)
    }

    fun encode(): JSONObject = JSONObject()
        .put("brightness", brightness).put("contrast", contrast).put("gamma", gamma.toDouble()).put("saturation", saturation)
        .put("cas", cas).put("casLevel", casLevel).put("hdr", hdr).put("deband", deband).put("debandStrength", debandStrength)
        .put("aaMode", aaMode).put("fxaa", fxaa).put("toon", toon)
        .put("crtMode", crtMode).put("crt", crt).put("crtCurvature", crtCurvature).put("ntsc", ntsc)

    companion object {
        const val AA_OFF = 0
        const val AA_FXAA = 1
        const val AA_SMAA = 2

        const val CRT_OFF = 0
        const val CRT_CLASSIC = 1
        const val CRT_NEW_PIXIE = 2
        const val CRT_GUEST = 3
        const val CRT_LOTTES = 4
        const val CRT_PVM = 5
        const val CRT_LCD = 6
        const val CRT_HYLLIAN = 7
        const val CRT_GEOM = 8

        val OFF = ScreenEffects()

        fun decode(json: JSONObject): ScreenEffects = ScreenEffects(
            brightness = json.optInt("brightness", 0).coerceIn(-100, 100),
            contrast = json.optInt("contrast", 0).coerceIn(-100, 100),
            gamma = json.optDouble("gamma", 1.0).toFloat().coerceIn(0.5f, 3f),
            saturation = json.optInt("saturation", 100).coerceIn(0, 200),
            cas = json.optBoolean("cas", false),
            casLevel = json.optInt("casLevel", 50).coerceIn(0, 100),
            hdr = json.optBoolean("hdr", false),
            deband = json.optBoolean("deband", false),
            debandStrength = json.optInt("debandStrength", 100).coerceIn(0, 200),
            aaMode = json.optInt("aaMode", if (json.optBoolean("fxaa", false)) AA_FXAA else AA_OFF).coerceIn(AA_OFF, AA_SMAA),
            toon = json.optBoolean("toon", false),
            crtMode = json.optInt("crtMode", if (json.optBoolean("crt", false)) CRT_CLASSIC else CRT_OFF).coerceIn(CRT_OFF, CRT_GEOM),
            crtCurvature = json.optBoolean("crtCurvature", false),
            ntsc = json.optBoolean("ntsc", false),
        )
    }
}

data class Look(
    val name: String,
    val effects: ScreenEffects,
    val scalingMode: Int? = null,
    val desc: String,
    @StringRes val label: Int,
    @StringRes val descRes: Int,
)

object ScreenEffectLooks {
    private const val SCALING_NEAREST = 2
    private const val SCALING_FSR = 4

    val LOOKS: List<Look> = listOf(
        Look("Off", ScreenEffects.OFF, desc = "Nothing applied.", label = R.string.frame_gen_off, descRes = R.string.look_off_desc),
        Look("Game Clarity", ScreenEffects(brightness = 2, contrast = 12, saturation = 108, cas = true, casLevel = 55),
            desc = "Sharpening with a touch of contrast - the everyday one.", label = R.string.look_game_clarity, descRes = R.string.look_game_clarity_desc),
        Look("Vivid", ScreenEffects(brightness = 3, contrast = 10, gamma = 0.98f, saturation = 145, cas = true, casLevel = 30, deband = true),
            desc = "Colour pushed hard. Deband on so skies don't stripe.", label = R.string.look_vivid, descRes = R.string.look_vivid_desc),
        Look("Cinematic", ScreenEffects(brightness = -4, contrast = 22, gamma = 1.10f, saturation = 88, cas = true, casLevel = 20, aaMode = ScreenEffects.AA_FXAA, deband = true),
            desc = "Deeper contrast, cooler colour, edges smoothed.", label = R.string.look_cinematic, descRes = R.string.look_cinematic_desc),
        Look("Competitive", ScreenEffects(brightness = 16, contrast = 18, gamma = 0.92f, saturation = 82, cas = true, casLevel = 75),
            desc = "Shadows lifted and heavy sharpening - spot people first.", label = R.string.look_competitive, descRes = R.string.look_competitive_desc),
        Look("Adaptive Sharpen", ScreenEffects(cas = true, casLevel = 85),
            desc = "Sharpening only, colour untouched.", label = R.string.look_adaptive_sharpen, descRes = R.string.look_adaptive_sharpen_desc),
        Look("Filmic", ScreenEffects(brightness = -2, contrast = 16, gamma = 1.14f, saturation = 92, cas = true, casLevel = 15, aaMode = ScreenEffects.AA_FXAA, deband = true),
            desc = "Film-like curve, slightly muted.", label = R.string.look_filmic, descRes = R.string.look_filmic_desc),
        Look("Arcade", ScreenEffects(brightness = 6, contrast = 20, gamma = 0.95f, saturation = 170, cas = true, casLevel = 45, deband = true),
            desc = "Loud and punchy.", label = R.string.look_arcade, descRes = R.string.look_arcade_desc),
        Look("Retro CRT", ScreenEffects(brightness = 6, contrast = 14, gamma = 1.05f, saturation = 115, crtMode = ScreenEffects.CRT_CLASSIC, ntsc = true),
            desc = "The CRT tube and analogue signal passes together.", label = R.string.look_retro_crt, descRes = R.string.look_retro_crt_desc),
        Look("Upscale Sharp", ScreenEffects(contrast = 6, saturation = 104, cas = true, casLevel = 70), scalingMode = SCALING_FSR,
            desc = "For running below panel resolution.", label = R.string.look_upscale_sharp, descRes = R.string.look_upscale_sharp_desc),
        Look("Pixel Clean", ScreenEffects(contrast = 8, deband = true), scalingMode = SCALING_NEAREST,
            desc = "Crisp pixels for 2D and old titles.", label = R.string.look_pixel_clean, descRes = R.string.look_pixel_clean_desc),
        Look("Anime Edge", ScreenEffects(brightness = 2, contrast = 10, saturation = 125, cas = true, casLevel = 50, toon = true, deband = true),
            desc = "Toon outlines plus sharpening.", label = R.string.look_anime_edge, descRes = R.string.look_anime_edge_desc),
    )

    fun match(e: ScreenEffects, upscaler: Int): Look? = LOOKS.firstOrNull { l ->
        val t = l.effects
        t.brightness == e.brightness && t.contrast == e.contrast && abs(t.gamma - e.gamma) < 0.005f &&
            t.saturation == e.saturation && t.effectiveCas == e.effectiveCas &&
            t.aaMode == e.aaMode && t.crtMode == e.crtMode && (!t.crt || t.crtCurvature == e.crtCurvature) && t.toon == e.toon && t.ntsc == e.ntsc && t.deband == e.deband &&
            (l.scalingMode == null || l.scalingMode == upscaler)
    }
}
