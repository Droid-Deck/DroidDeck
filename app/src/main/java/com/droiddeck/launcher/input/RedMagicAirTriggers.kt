package com.droiddeck.launcher.input

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import java.util.EnumMap
import java.util.EnumSet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

enum class AirTrigger(val keyCode: Int, val control: InputControl) {
    LEFT(KeyEvent.KEYCODE_F7, InputControl.LT), RIGHT(KeyEvent.KEYCODE_F8, InputControl.RT);

    companion object {
        // InputReader merges both trigger nodes into one device named after the left one.
        private const val DEVICE_PREFIX = "nubia_tgk"

        fun isTriggerDevice(name: String?) = name?.startsWith(DEVICE_PREFIX) == true
        fun of(keyCode: Int, deviceName: String?): AirTrigger? =
            if (isTriggerDevice(deviceName)) entries.firstOrNull { it.keyCode == keyCode } else null
    }
}

object AirTriggerButtons {
    fun options(layout: SavedInputLayout?): List<InputSurfaceElement> {
        val placed = layout?.let { (it.elements + it.rotated).distinctBy { element -> element.id } }.orEmpty()
            .filter { it.kind == InputElementKind.BUTTON || it.kind == InputElementKind.TRIGGER }
        return placed + AirTrigger.entries.filter { trigger -> placed.none { it.control == trigger.control } }
            .map { InputSurfaceElement(it.control, 0f, 0f, 0f, 0f) }
    }

    fun resolve(layout: SavedInputLayout?, trigger: AirTrigger, chosen: String?): InputSurfaceElement {
        val options = options(layout)
        return chosen?.let { id -> options.firstOrNull { it.id == id } } ?: options.first { it.control == trigger.control }
    }
}

object AirTriggerPrefs {
    private const val FILE = "redmagic-air-triggers"
    private const val ENABLED = "enabled"
    internal const val OWNED = "distribute-owned"

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean(ENABLED, false)
    fun setEnabled(context: Context, on: Boolean) = prefs(context).edit().putBoolean(ENABLED, on).apply()
    fun button(context: Context, layoutId: String, trigger: AirTrigger): String? = prefs(context).getString(key(layoutId, trigger), null)
    fun setButton(context: Context, layoutId: String, trigger: AirTrigger, elementId: String) =
        prefs(context).edit().putString(key(layoutId, trigger), elementId).apply()

    private fun key(layoutId: String, trigger: AirTrigger) = "${trigger.name.lowercase()}.$layoutId"
}

/** Game Space's exported provider switches the triggers to plain F7/F8 keys without its panel, and needs no permission. */
object RedMagicAirTriggers {
    private const val TAG = "AirTriggers"
    private const val AUTHORITY = "cn.nubia.tgk.data.TgkDataProvider"
    private val URI = Uri.parse("content://$AUTHORITY")
    private const val OPEN = "openTouchGameKeyDistribute"
    private const val CLOSE = "closeTouchGameKeyDistribute"
    private val worker = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { Thread(it, "air-triggers") }

    @Suppress("DEPRECATION")
    fun supported(context: Context) = context.packageManager.resolveContentProvider(AUTHORITY, 0) != null &&
        InputDevice.getDeviceIds().any { AirTrigger.isTriggerDevice(InputDevice.getDevice(it)?.name) }

    fun open(context: Context) {
        val app = context.applicationContext
        worker.execute {
            val prefs = AirTriggerPrefs.prefs(app)
            if (!prefs.getBoolean(AirTriggerPrefs.OWNED, false) && Settings.Global.getInt(app.contentResolver, OPEN, 0) != 1)
                prefs.edit().putBoolean(AirTriggerPrefs.OWNED, true).commit()
            call(app, OPEN)
        }
    }

    /** Closes only what this app opened, so a distribute another app turned on stays on. */
    fun restore(context: Context) {
        val app = context.applicationContext
        worker.execute {
            val prefs = AirTriggerPrefs.prefs(app)
            if (prefs.getBoolean(AirTriggerPrefs.OWNED, false) && call(app, CLOSE)) prefs.edit().remove(AirTriggerPrefs.OWNED).commit()
        }
    }

    private fun call(context: Context, method: String) = runCatching { context.contentResolver.call(URI, method, null, null) != null }
        .onFailure { Log.w(TAG, "$method failed", it) }.getOrDefault(false)
}

class AirTriggerInput(private val pad: PadBridge) {
    private val sources = EnumMap<AirTrigger, InputSurfaceSource>(AirTrigger::class.java)
    private val held = EnumSet.noneOf(AirTrigger::class.java)

    fun configure(elements: Map<AirTrigger, InputSurfaceElement>) {
        for (trigger in AirTrigger.entries) {
            val element = elements[trigger]
            if (sources[trigger]?.element == element) continue
            sources.remove(trigger)?.close()
            if (element != null) sources[trigger] = InputSurfaceSource(pad, InputRole.PRIMARY, element)
        }
    }

    fun onKey(event: KeyEvent, enabled: () -> Boolean): Boolean {
        if (AirTrigger.entries.none { it.keyCode == event.keyCode }) return false
        val trigger = AirTrigger.of(event.keyCode, event.device?.name) ?: return false
        return onKey(trigger, event.action, event.repeatCount, event.action == KeyEvent.ACTION_DOWN && enabled())
    }

    fun onKey(trigger: AirTrigger, action: Int, repeatCount: Int, enabled: Boolean): Boolean {
        val source = sources[trigger]
        when (action) {
            KeyEvent.ACTION_DOWN -> if (source != null && enabled && repeatCount == 0 && held.add(trigger)) source.update(1f)
            KeyEvent.ACTION_UP -> if (held.remove(trigger)) { source?.update(0f); return true }
        }
        return source != null
    }

    fun release() {
        held.clear()
        sources.values.forEach { it.release() }
    }

    fun close() {
        held.clear()
        sources.values.forEach { it.close() }
        sources.clear()
    }
}
