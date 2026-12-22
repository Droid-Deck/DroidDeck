package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.nativeCanvas
import com.droiddeck.launcher.input.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.droiddeck.launcher.R
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun InputElementProperties(element: InputSurfaceElement, action: InputAction? = null, onChange: (InputSurfaceElement) -> Unit) {
    val current by rememberUpdatedState(element)
    val change by rememberUpdatedState(onChange)
    OutlinedTextField(element.name, { onChange(element.copy(name = it.take(80))) }, label = { Text(stringResource(R.string.input_name)) },
        singleLine = true, modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp))
    if (element.kind == InputElementKind.BUTTON || element.kind == InputElementKind.TRIGGER) {
        val host = rememberMenuHost()
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) scope.launch {
                withContext(Dispatchers.IO) { InputButtonImages.import(context.applicationContext, uri) }?.let { change(current.copy(icon = 0, image = it)) }
            }
        }
        ToggleRow(host, "element-toggle", stringResource(R.string.input_toggle_button), stringResource(R.string.input_toggle_button_hint), element.toggle) { onChange(element.copy(toggle = it)) }
        ToggleRow(host, "element-turbo", stringResource(R.string.input_turbo_button), stringResource(R.string.input_turbo_button_hint), element.turbo) { onChange(element.copy(turbo = it)) }
        ChoiceRow(host, "element-shape", stringResource(R.string.input_button_shape), null,
            InputButtonShape.entries.map { it to stringResource(when (it) { InputButtonShape.ROUNDED -> R.string.input_shape_rounded; InputButtonShape.PILL -> R.string.input_shape_pill; InputButtonShape.CIRCLE -> R.string.input_shape_circle; InputButtonShape.RECTANGLE -> R.string.input_shape_rectangle }) },
            element.buttonShape) { onChange(element.copy(buttonShape = it)) }
        val open = host.open == "element-icon"
        SettingsRow(stringResource(R.string.input_button_symbol), null, highlighted = open) {
            Box {
                ValueChip(if (element.image.isNotEmpty()) stringResource(R.string.input_imported_image) else if (element.icon == 0) stringResource(R.string.input_button_text) else InputButtonIcons.label(context, element.icon), open) { host.open = if (open) null else "element-icon" }
                AnchoredMenu(open, onDismiss = { host.open = null }, title = stringResource(R.string.input_button_symbol)) { firstItemFocus ->
                    MenuItem(stringResource(R.string.input_button_text), element.icon == 0 && element.image.isEmpty(), focusRequester = firstItemFocus) { onChange(element.copy(icon = 0, image = "")); host.open = null }
                    MenuItem(stringResource(R.string.screen_key_image), element.image.isNotEmpty()) { host.open = null; pickImage.launch("image/*") }
                    for (code in InputButtonIcons.codes) MenuItem(InputButtonIcons.label(context, code), element.icon == code && element.image.isEmpty(), leading = {
                        val color = MaterialTheme.colorScheme.onSurface
                        val symbol = remember(context, code) { InputButtonIcons.drawable(context, code) }
                        val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
                        Canvas(Modifier.size(22.dp)) {
                            paint.color = android.graphics.Color.argb((color.alpha * 255).toInt(), (color.red * 255).toInt(), (color.green * 255).toInt(), (color.blue * 255).toInt())
                            InputButtonIcons.draw(drawContext.canvas.nativeCanvas, code, size.width / 2, size.height / 2, size.minDimension, paint, symbol)
                        }
                    }) { onChange(element.copy(icon = code, image = "")); host.open = null }
                }
            }
        }
    }
    if (element.kind == InputElementKind.TRACKPAD) {
        ToggleRow(rememberMenuHost(), "element-mouse-gestures", stringResource(R.string.input_mouse_gestures), stringResource(R.string.input_mouse_gestures_hint), element.mouseGestures) { onChange(element.copy(mouseGestures = it)) }
    }
    if (element.kind == InputElementKind.STICK) {
        val host = rememberMenuHost()
        ChoiceRow(host, "element-stick-shape", stringResource(R.string.input_stick_shape), null,
            InputStickShape.entries.map { it to stringResource(when (it) { InputStickShape.STICK -> R.string.input_stick_shape_stick; InputStickShape.DPAD -> R.string.input_stick_shape_dpad }) },
            element.stickShape) { onChange(element.copy(stickShape = it)) }
        if (element.stickShape == InputStickShape.STICK) {
            val adaptive = element.adaptiveCapture ?: element.adaptiveStick
            ToggleRow(host, "element-floating", stringResource(R.string.input_floating_stick), null, element.floating) {
                onChange(element.copy(floating = it, hideWhenIdle = element.hideStickAtRest, adaptiveCapture = adaptive))
            }
            if (element.floating) {
                ToggleRow(host, "element-adaptive-capture", stringResource(R.string.input_adaptive_capture), null, element.adaptiveStick) {
                    onChange(element.copy(hideWhenIdle = element.hideStickAtRest, adaptiveCapture = it))
                }
            }
            ToggleRow(host, "element-hide-idle", stringResource(R.string.input_hide_idle), null, element.hideStickAtRest) {
                onChange(element.copy(hideWhenIdle = it, adaptiveCapture = adaptive))
            }
        }
    }
    if (element.kind == InputElementKind.BUTTON || element.kind == InputElementKind.TRIGGER) {
        ChoiceRow(rememberMenuHost(), "element-button-style", stringResource(R.string.input_button_style), null,
            listOf(InputButtonStyle.SOLID to stringResource(R.string.input_button_style_solid), InputButtonStyle.OUTLINE to stringResource(R.string.input_button_style_outline)),
            element.buttonStyle) { onChange(element.copy(buttonStyle = it)) }
    }
    if (element.kind == InputElementKind.DPAD || element.kind == InputElementKind.STICK && element.stickShape == InputStickShape.DPAD) {
        val host = rememberMenuHost()
        ChoiceRow(host, "element-dpad-style", stringResource(R.string.input_dpad_style), null,
            listOf(InputDpadStyle.CROSS to stringResource(R.string.input_dpad_style_cross), InputDpadStyle.BUTTONS to stringResource(R.string.input_dpad_style_buttons)),
            element.dpadStyle) { onChange(element.copy(dpadStyle = it)) }
        ChoiceRow(host, "element-dpad-ways", stringResource(R.string.input_dpad_ways), null,
            listOf(InputDpadWays.FOUR to stringResource(R.string.input_dpad_4way), InputDpadWays.EIGHT to stringResource(R.string.input_dpad_8way)),
            element.dpadWays) { onChange(element.copy(dpadWays = it)) }
    }
    val host = rememberMenuHost()
    if ((element.kind == InputElementKind.BUTTON || element.kind == InputElementKind.TRIGGER) && element.icon == 0 && element.image.isEmpty() ||
        element.kind == InputElementKind.STICK && element.id.startsWith("legacy:") ||
        (element.kind == InputElementKind.STICK || element.kind == InputElementKind.DPAD) && (action as? InputAction.Directions)
            ?.let { listOf(it.up, it.right, it.down, it.left).plus(if (element.kind == InputElementKind.STICK) it.diagonals.orEmpty() else emptyList()).any { code -> code != 0 } } == true)
        ToggleRow(host, "element-label", stringResource(R.string.input_show_label), null, element.showLabel) { onChange(element.copy(showLabel = it)) }
    SliderRow(stringResource(R.string.ctrl_opacity), null, (element.opacity * 100).roundToInt().coerceIn(20, 100), 20..100, step = 5,
        format = { "$it%" }, modifier = Modifier.testTag("setting-element-opacity")) { onChange(element.copy(opacity = it / 100f)) }

    val hapticContext = LocalContext.current
    val editClick = element.hasClick
    val effectiveHaptic = VirtualHaptics.effectiveSpec(element, click = editClick)
    val defaultHaptic = VirtualHaptics.defaultFor(element, click = editClick)
    fun applyHaptic(amp: Int, ms: Int, preferPrimitive: Boolean = false) {
        val clampedAmp = amp.coerceIn(0, 255)
        val clampedMs = ms.coerceIn(2, 40)
        onChange(element.copy(hapticAmplitude = clampedAmp, hapticDurationMs = clampedMs))
        if (clampedAmp > 0) VirtualHaptics.play(hapticContext, null, clampedAmp, clampedMs, preferPrimitive = preferPrimitive)
    }
    Spacer(Modifier.height(8.dp))
    Text(stringResource(R.string.input_haptics_title, defaultHaptic.amp, defaultHaptic.ms),
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    val offLabel = stringResource(R.string.input_haptics_off)
    SliderRow(stringResource(R.string.input_haptics_strength),
        stringResource(R.string.input_haptics_strength_hint),
        effectiveHaptic.amp, 0..255, step = VirtualHaptics.AMP_STEP,
        format = { if (it == 0) offLabel else "$it" },
        modifier = Modifier.testTag("setting-element-haptic-amp")) { amp ->
        applyHaptic(amp, effectiveHaptic.ms)
    }
    SliderRow(stringResource(R.string.input_haptics_duration), null,
        effectiveHaptic.ms, 2..40, step = VirtualHaptics.MS_STEP,
        format = { "${it}ms" },
        modifier = Modifier.testTag("setting-element-haptic-ms")) { ms ->
        applyHaptic(effectiveHaptic.amp, ms)
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SecondaryButton(offLabel) { applyHaptic(VirtualHaptics.PRESET_OFF.amp, VirtualHaptics.PRESET_OFF.ms) }
        SecondaryButton(stringResource(R.string.input_haptics_light)) { applyHaptic(VirtualHaptics.PRESET_LIGHT.amp, VirtualHaptics.PRESET_LIGHT.ms) }
        SecondaryButton(stringResource(R.string.input_haptics_crisp)) { applyHaptic(VirtualHaptics.PRESET_CRISP.amp, VirtualHaptics.PRESET_CRISP.ms) }
        SecondaryButton(stringResource(R.string.input_haptics_heavy)) { applyHaptic(VirtualHaptics.PRESET_HEAVY.amp, VirtualHaptics.PRESET_HEAVY.ms) }
    }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SecondaryButton(stringResource(R.string.input_haptics_lighter)) {
            val next = VirtualHaptics.lighter(effectiveHaptic)
            applyHaptic(next.amp, next.ms)
        }
        SecondaryButton(stringResource(R.string.input_haptics_heavier)) {
            val next = VirtualHaptics.heavier(effectiveHaptic)
            applyHaptic(next.amp, next.ms)
        }
        SecondaryButton(stringResource(R.string.input_haptics_reset)) {
            onChange(element.copy(hapticAmplitude = null, hapticDurationMs = null))
            if (defaultHaptic.amp > 0) VirtualHaptics.play(hapticContext, null, defaultHaptic.amp, defaultHaptic.ms)
        }
    }
}
