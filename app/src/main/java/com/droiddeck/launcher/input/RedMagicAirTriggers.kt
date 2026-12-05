package com.droiddeck.launcher.input

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import java.util.EnumMap
import java.util.EnumSet
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

enum class AirTrigger(val keyCode: Int, val control: InputControl, val pressLight: Int, val releaseLight: Int) {
    LEFT(KeyEvent.KEYCODE_F7, InputControl.LT, 106, 107), RIGHT(KeyEvent.KEYCODE_F8, InputControl.RT, 108, 109);

    companion object {
        private const val DEVICE_PREFIX = "nubia_tgk"

        internal fun isTriggerDevice(device: InputDevice?): Boolean {
            if (device == null) return false
            if (device.name.startsWith(DEVICE_PREFIX)) return true
            // Some RedMagic firmware merges the trigger sensors with an unnamed built-in keyboard.
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                device.name.isEmpty() && !device.isVirtual && !device.isExternal &&
                device.supportsSource(InputDevice.SOURCE_KEYBOARD) &&
                device.hasKeys(LEFT.keyCode, RIGHT.keyCode).all { it }
        }

        internal fun of(keyCode: Int, device: InputDevice?): AirTrigger? =
            entries.firstOrNull { it.keyCode == keyCode }?.takeIf { isTriggerDevice(device) }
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
    private const val SHOULDER_LIGHT_ON = 110
    private const val SHOULDER_LIGHT_OFF = 111
    private const val SHOULDER_SETTINGS = "lighting_shoulder_config_json"
    private val REAPPLY_MS = longArrayOf(1_000, 5_000)
    internal var worker: Executor = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { Thread(it, "air-triggers") }
    internal var lights: TriggerLights = ColorfulLights
    private val main = Handler(Looper.getMainLooper())
    private var reapply: Runnable? = null

    @Suppress("DEPRECATION")
    fun supported(context: Context) = context.packageManager.resolveContentProvider(AUTHORITY, 0) != null &&
        InputDevice.getDeviceIds().any { AirTrigger.isTriggerDevice(InputDevice.getDevice(it)) }

    /** Call on the main thread. */
    fun open(context: Context) {
        val app = context.applicationContext
        cancelReapply()
        worker.execute { apply(app) }
        // Game Space runs its own trigger setup for the app that comes to the front, which switches the trigger keys and lights off again.
        val again = Runnable { worker.execute { apply(app) } }
        reapply = again
        REAPPLY_MS.forEach { main.postDelayed(again, it) }
    }

    private fun apply(app: Context) {
        val prefs = AirTriggerPrefs.prefs(app)
        if (!prefs.getBoolean(AirTriggerPrefs.OWNED, false) && Settings.Global.getInt(app.contentResolver, OPEN, 0) != 1)
            prefs.edit().putBoolean(AirTriggerPrefs.OWNED, true).commit()
        call(app, OPEN)
        if (!prefs.getBoolean(AirTriggerPrefs.OWNED, false)) return
        lights.request(SHOULDER_LIGHT_ON)
        // The light service drops every trigger light until an effect is set, which Game Space only does from its own view.
        shoulderEffect(Settings.Global.getString(app.contentResolver, SHOULDER_SETTINGS))?.let(lights::setEffect)
        // Entering the scene turns the lights off; the release actions show the idle light picked in RedMagic's lighting settings.
        AirTrigger.entries.forEach { lights.request(it.releaseLight) }
    }

    /** The trigger light effect the user picked in RedMagic's lighting settings, such as "02101000" for steady. */
    internal fun shoulderEffect(settings: String?): String? = settings
        ?.let { runCatching { JSONObject(it).optString("selection") }.getOrNull() }
        ?.takeIf { it.length == 8 }

    /** Closes only what this app opened, so a distribute another app turned on stays on. Call on the main thread. */
    fun restore(context: Context) {
        val app = context.applicationContext
        cancelReapply()
        worker.execute {
            val prefs = AirTriggerPrefs.prefs(app)
            if (!prefs.getBoolean(AirTriggerPrefs.OWNED, false)) return@execute
            lights.request(SHOULDER_LIGHT_OFF)
            if (call(app, CLOSE)) prefs.edit().remove(AirTriggerPrefs.OWNED).commit()
        }
    }

    fun light(code: Int) = worker.execute { lights.request(code) }

    private fun cancelReapply() {
        reapply?.let(main::removeCallbacks)
        reapply = null
    }

    private fun call(context: Context, method: String) = runCatching { context.contentResolver.call(URI, method, null, null) != null }
        .onFailure { Log.w(TAG, "$method failed", it) }.getOrDefault(false)
}

internal interface TriggerLights {
    fun request(action: Int)
    fun setEffect(effect: String)
}

private object ColorfulLights : TriggerLights {
    private const val TAG = "AirTriggers"
    private const val SERVICE = "ColorfulLightService"
    private const val INTERFACE = "com.zte.hardware.IColorfulLightManager"
    // IColorfulLightManager transaction codes; its ColorfulLightManager wrapper is a blocked hidden API.
    private const val REQUEST_LIGHT = IBinder.FIRST_CALL_TRANSACTION
    private const val SET_SHOULDER_EFFECT = IBinder.FIRST_CALL_TRANSACTION + 2
    private val binder: IBinder? by lazy {
        runCatching { Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, SERVICE) as IBinder? }
            .getOrNull()?.takeIf { runCatching { it.interfaceDescriptor }.getOrNull() == INTERFACE }
    }

    override fun request(action: Int) = transact(REQUEST_LIGHT) { writeInt(action) }
    override fun setEffect(effect: String) = transact(SET_SHOULDER_EFFECT) { writeString(effect) }

    private fun transact(code: Int, write: Parcel.() -> Unit) {
        val binder = binder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(INTERFACE)
            data.write()
            binder.transact(code, data, reply, 0)
            reply.readException()
        } catch (e: Exception) {
            Log.w(TAG, "light call $code failed", e)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}

/** Presses the chosen button on screen when it is shown, so it animates and keeps one toggle state; otherwise uses a source of its own. */
class AirTriggerInput(
    private val pad: PadBridge,
    private val onScreen: (elementId: String, trigger: AirTrigger, held: Boolean, cancelled: Boolean) -> Boolean = { _, _, _, _ -> false },
    private val light: (Int) -> Unit = {},
) {
    private val sources = EnumMap<AirTrigger, InputSurfaceSource>(AirTrigger::class.java)
    private val held = EnumSet.noneOf(AirTrigger::class.java)
    private val heldOnScreen = EnumMap<AirTrigger, String>(AirTrigger::class.java)

    fun configure(elements: Map<AirTrigger, InputSurfaceElement>) {
        for (trigger in AirTrigger.entries) {
            val element = elements[trigger]
            if (sources[trigger]?.element == element) continue
            heldOnScreen.remove(trigger)?.let { onScreen(it, trigger, false, true) }
            sources.remove(trigger)?.close()
            if (element != null) sources[trigger] = InputSurfaceSource(pad, InputRole.PRIMARY, element)
        }
    }

    fun onKey(event: KeyEvent, enabled: () -> Boolean): Boolean {
        if (event.keyCode != AirTrigger.LEFT.keyCode && event.keyCode != AirTrigger.RIGHT.keyCode) return false
        val trigger = AirTrigger.of(event.keyCode, event.device) ?: return false
        return onKey(trigger, event.action, event.repeatCount, event.action == KeyEvent.ACTION_DOWN && enabled())
    }

    fun onKey(trigger: AirTrigger, action: Int, repeatCount: Int, enabled: Boolean): Boolean {
        val source = sources[trigger]
        when (action) {
            KeyEvent.ACTION_DOWN -> if (source != null && enabled && repeatCount == 0 && held.add(trigger)) press(trigger, source)
            KeyEvent.ACTION_UP -> if (held.remove(trigger)) { unpress(trigger, cancelled = false); return true }
        }
        return source != null
    }

    private fun press(trigger: AirTrigger, source: InputSurfaceSource) {
        if (onScreen(source.element.id, trigger, true, false)) {
            heldOnScreen[trigger] = source.element.id
            // The router counts held keys, so a toggle latched while its button was hidden is released before the button takes over.
            if (source.latched) source.release()
        } else source.update(1f)
        light(trigger.pressLight)
    }

    private fun unpress(trigger: AirTrigger, cancelled: Boolean) {
        heldOnScreen.remove(trigger)?.let { onScreen(it, trigger, false, cancelled) }
            ?: sources[trigger]?.let { if (cancelled) it.cancel() else it.update(0f) }
        light(trigger.releaseLight)
    }

    fun release() {
        held.toList().forEach { held.remove(it); unpress(it, cancelled = true) }
        sources.values.forEach { it.release() }
    }

    fun close() {
        release()
        sources.values.forEach { it.close() }
        sources.clear()
    }
}
