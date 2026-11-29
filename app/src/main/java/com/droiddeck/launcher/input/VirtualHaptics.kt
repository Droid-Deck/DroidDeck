package com.droiddeck.launcher.input

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import kotlin.math.roundToInt

object VirtualHaptics {
    data class Spec(val amp: Int, val ms: Int)

    private const val MIN_MS = 2
    private const val MAX_MS = 40
    const val AMP_STEP = 10
    const val MS_STEP = 2

    val PRESET_OFF = Spec(0, 6)
    val PRESET_LIGHT = Spec(40, 6)
    val PRESET_CRISP = Spec(60, 8)
    val PRESET_HEAVY = Spec(220, 6)

    // User-tuned reference defaults (MIX Flip 2 LRA verified)
    private val defaultByControl: Map<InputControl, Spec> = mapOf(
        InputControl.LT to Spec(220, 6),
        InputControl.LB to Spec(220, 6),
        InputControl.RB to Spec(220, 6),
        InputControl.RT to Spec(220, 6),
        InputControl.A to Spec(60, 8),
        InputControl.B to Spec(60, 8),
        InputControl.X to Spec(60, 8),
        InputControl.Y to Spec(60, 8),
        InputControl.UP to Spec(60, 8),
        InputControl.DOWN to Spec(60, 8),
        InputControl.LEFT to Spec(60, 8),
        InputControl.RIGHT to Spec(60, 8),
        InputControl.LS to Spec(0, 6),
        InputControl.L3 to Spec(170, 6),
        InputControl.RS to Spec(0, 6),
        InputControl.R3 to Spec(170, 6),
        InputControl.L4 to Spec(60, 8),
        InputControl.L5 to Spec(60, 8),
        InputControl.R4 to Spec(60, 8),
        InputControl.R5 to Spec(60, 8),
        InputControl.LEFT_PAD to Spec(0, 6),
        InputControl.LEFT_CLICK to Spec(60, 8),
        InputControl.RIGHT_PAD to Spec(0, 6),
        InputControl.RIGHT_CLICK to Spec(60, 8),
        InputControl.SELECT to Spec(30, 8),
        InputControl.START to Spec(30, 8),
        InputControl.GUIDE to Spec(30, 8),
        InputControl.QAM to Spec(30, 8),
    )

    private val KEYBOARD_DEFAULT = Spec(90, 8)
    private val FALLBACK_DEFAULT = Spec(60, 8)

    fun defaultFor(element: InputSurfaceElement, click: Boolean = false): Spec {
        if (element.id == "builtin:keyboard") return KEYBOARD_DEFAULT
        if (click) {
            return when (element.control) {
                InputControl.LS -> defaultByControl[InputControl.L3] ?: FALLBACK_DEFAULT
                InputControl.RS -> defaultByControl[InputControl.R3] ?: FALLBACK_DEFAULT
                InputControl.LEFT_PAD -> defaultByControl[InputControl.LEFT_CLICK] ?: FALLBACK_DEFAULT
                InputControl.RIGHT_PAD -> defaultByControl[InputControl.RIGHT_CLICK] ?: FALLBACK_DEFAULT
                else -> defaultByControl[element.control] ?: FALLBACK_DEFAULT
            }
        }
        if (element.kind == InputElementKind.DPAD) return defaultByControl[InputControl.UP] ?: FALLBACK_DEFAULT
        return defaultByControl[element.control] ?: FALLBACK_DEFAULT
    }

    fun effectiveSpec(element: InputSurfaceElement, click: Boolean = false): Spec {
        val base = defaultFor(element, click)
        // For click-capable controls (sticks & trackpads), touch stays at its non-click default (silent)
        // while saved overrides apply to click / committed-gesture feedback.
        if (element.hasClick && !click) return base
        val amp = (element.hapticAmplitude ?: base.amp).coerceIn(0, 255)
        val ms = (element.hapticDurationMs ?: base.ms).coerceIn(MIN_MS, MAX_MS)
        return Spec(amp, ms)
    }

    fun heavier(spec: Spec): Spec {
        val nextAmp = if (spec.amp == 0) 30 else (spec.amp + AMP_STEP).coerceAtMost(255)
        val nextMs = (spec.ms + MS_STEP).coerceAtMost(MAX_MS)
        return Spec(nextAmp, nextMs)
    }

    fun lighter(spec: Spec): Spec {
        val nextAmp = (spec.amp - AMP_STEP).coerceAtLeast(0)
        val nextMs = (spec.ms - MS_STEP).coerceAtLeast(MIN_MS)
        return Spec(nextAmp, nextMs)
    }

    fun mapRumble(strength16: Int, minAmp: Int, maxAmp: Int): Int {
        if (strength16 <= 0 || maxAmp <= 0) return 0
        val lo = minAmp.coerceIn(0, 255)
        val hi = maxAmp.coerceIn(lo, 255)
        if (hi <= 0) return 0
        val x = (strength16 / 65535f).coerceIn(0f, 1f)
        return (lo + x * (hi - lo)).roundToInt().coerceIn(1, 255)
    }

    fun play(
        context: Context,
        view: View?,
        amp: Int,
        ms: Int,
        fallbackType: Int = HapticFeedbackConstants.VIRTUAL_KEY,
        preferPrimitive: Boolean = true,
    ) {
        if (amp <= 0) return
        val vibrator = vibrator(context)
        if (vibrator == null || !vibrator.hasVibrator()) {
            view?.performHapticFeedback(fallbackType)
            return
        }
        val clampedAmp = amp.coerceIn(1, 255)
        val clampedMs = ms.toLong().coerceIn(1L, 50L)
        val usePrimitive = preferPrimitive && Build.VERSION.SDK_INT >= 30 && supportsPrimitiveTick(vibrator)
        val effect = when {
            usePrimitive ->
                VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, clampedAmp / 255f)
                    .compose()
            vibrator.hasAmplitudeControl() ->
                VibrationEffect.createOneShot(clampedMs, clampedAmp)
            Build.VERSION.SDK_INT >= 30 && supportsPrimitiveTick(vibrator) ->
                VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, clampedAmp / 255f)
                    .compose()
            Build.VERSION.SDK_INT >= 29 ->
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            else -> {
                view?.performHapticFeedback(fallbackType)
                return
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect)
        }
    }

    fun playForElement(
        context: Context,
        view: View?,
        element: InputSurfaceElement?,
        click: Boolean = false,
        fallbackType: Int = HapticFeedbackConstants.VIRTUAL_KEY,
    ) {
        if (!ControllerPrefs.virtualHapticsEnabled(context)) return
        val spec = if (element != null) effectiveSpec(element, click) else FALLBACK_DEFAULT
        // Honor custom duration via duration-aware OneShot when the user explicitly overrides duration.
        val preferPrimitive = element?.hapticDurationMs == null
        play(context, view, spec.amp, spec.ms, fallbackType, preferPrimitive = preferPrimitive)
    }

    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)

    private fun supportsPrimitiveTick(vibrator: Vibrator): Boolean =
        Build.VERSION.SDK_INT >= 30 &&
            runCatching { vibrator.arePrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK).firstOrNull() == true }
                .getOrDefault(false)
}
