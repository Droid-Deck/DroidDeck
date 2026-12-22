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
            // Some RedMagic firmware merges the trigger sensors into another built-in input device (unnamed or named, e.g. goodix_fp).
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !device.isVirtual && !device.isExternal &&
                device.supportsSource(InputDevice.SOURCE_KEYBOARD) &&
                device.hasKeys(LEFT.keyCode, RIGHT.keyCode).all { it }
        }

        internal fun of(keyCode: Int, device: InputDevice?): AirTrigger? =
            entries.firstOrNull { it.keyCode == keyCode }?.takeIf { isTriggerDevice(device) }
    }
}

/** Game Space's single tap holds the button while the trigger is touched; its long press latches it until the next touch. */
enum class AirTriggerAction { TAP, LATCH, RAPID }

/** Game Space's rapid fire counts for its low, normal and high click frequency. */
enum class RapidFireRate(val clicksPerSecond: Int) { LOW(2), NORMAL(5), HIGH(10) }

/** Game Space's touch atmosphere lamp cases, by their name in RedMagic's shoulder light settings. */
enum class AirTriggerLed(val effect: String, val fallback: String) {
    OFF("close", "02000000"), STEADY("steady", "02101000"), PULSE("pulse", "02102000")
}

data class AirTriggerSetup(
    val element: InputSurfaceElement,
    val action: AirTriggerAction = AirTriggerAction.TAP,
    val rate: RapidFireRate = RapidFireRate.NORMAL,
) {
    /** Long press and rapid fire decide when the button is let go, so they press a toggle button as a plain one. */
    internal val target get() = if (action != AirTriggerAction.TAP && (element.toggle || element.turbo)) element.copy(toggle = false, turbo = false) else element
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
    private const val VIBRATION = "vibration"
    private const val SCREEN_LIGHT = "screen-light"
    private const val LED = "led"
    internal const val OWNED = "distribute-owned"

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean(ENABLED, false)
    fun setEnabled(context: Context, on: Boolean) = prefs(context).edit().putBoolean(ENABLED, on).apply()
    fun button(context: Context, layoutId: String, trigger: AirTrigger): String? = prefs(context).getString(key(layoutId, trigger), null)
    fun setButton(context: Context, layoutId: String, trigger: AirTrigger, elementId: String) =
        prefs(context).edit().putString(key(layoutId, trigger), elementId).apply()
    fun action(context: Context, layoutId: String, trigger: AirTrigger) = read(context, key(layoutId, trigger, "action"), AirTriggerAction.TAP)
    fun setAction(context: Context, layoutId: String, trigger: AirTrigger, action: AirTriggerAction) =
        prefs(context).edit().putString(key(layoutId, trigger, "action"), action.name).apply()
    fun rate(context: Context, layoutId: String, trigger: AirTrigger) = read(context, key(layoutId, trigger, "rate"), RapidFireRate.NORMAL)
    fun setRate(context: Context, layoutId: String, trigger: AirTrigger, rate: RapidFireRate) =
        prefs(context).edit().putString(key(layoutId, trigger, "rate"), rate.name).apply()
    fun vibration(context: Context) = prefs(context).getBoolean(VIBRATION, false)
    fun setVibration(context: Context, on: Boolean) = prefs(context).edit().putBoolean(VIBRATION, on).apply()
    fun screenLight(context: Context) = prefs(context).getBoolean(SCREEN_LIGHT, false)
    fun setScreenLight(context: Context, on: Boolean) = prefs(context).edit().putBoolean(SCREEN_LIGHT, on).apply()
    fun led(context: Context) = read(context, LED, AirTriggerLed.STEADY)
    fun setLed(context: Context, led: AirTriggerLed) = prefs(context).edit().putString(LED, led.name).apply()

    private inline fun <reified E : Enum<E>> read(context: Context, key: String, default: E): E =
        prefs(context).getString(key, null)?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default

    /** Gives a game's new copy of a layout the trigger mappings of the layout it was copied from. */
    fun copyLayout(context: Context, from: String, to: String) {
        val all = prefs(context).all
        val copies = all.filterKeys { it.endsWith(".$from") }.mapKeys { (key, _) -> key.removeSuffix(".$from") + ".$to" }
            .filterKeys { it !in all }
        if (copies.isEmpty()) return
        prefs(context).edit().apply { copies.forEach { (key, value) -> if (value is String) putString(key, value) } }.apply()
    }

    private fun key(layoutId: String, trigger: AirTrigger, setting: String? = null) =
        listOfNotNull(trigger.name.lowercase(), setting).joinToString("-") + ".$layoutId"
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
        lights.setEffect(shoulderEffect(Settings.Global.getString(app.contentResolver, SHOULDER_SETTINGS), AirTriggerPrefs.led(app)))
        // Entering the scene turns the lights off; the release actions show the idle light picked in RedMagic's lighting settings.
        AirTrigger.entries.forEach { lights.request(it.releaseLight) }
    }

    /** The code RedMagic's shoulder light settings give the effect, such as "02101000" for steady. */
    internal fun shoulderEffect(settings: String?, led: AirTriggerLed): String = settings
        ?.let { runCatching { JSONObject(it).optJSONObject("shoulder_effects")?.optString(led.effect) }.getOrNull() }
        ?.takeIf { it.length == 8 } ?: led.fallback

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
    private val touched: (AirTrigger, Boolean) -> Unit = { _, _ -> },
    private val handler: Handler = Handler(Looper.getMainLooper()),
) {
    private val sources = EnumMap<AirTrigger, InputSurfaceSource>(AirTrigger::class.java)
    private val setups = EnumMap<AirTrigger, AirTriggerSetup>(AirTrigger::class.java)
    private val held = EnumSet.noneOf(AirTrigger::class.java)
    private val pressed = EnumSet.noneOf(AirTrigger::class.java)
    private val heldOnScreen = EnumMap<AirTrigger, String>(AirTrigger::class.java)
    private val timers = EnumMap<AirTrigger, Runnable>(AirTrigger::class.java)

    fun configure(setups: Map<AirTrigger, AirTriggerSetup>) {
        for (trigger in AirTrigger.entries) {
            val setup = setups[trigger]
            if (this.setups[trigger] == setup) continue
            stop(trigger)
            if (sources[trigger]?.element != setup?.target) {
                pressed.remove(trigger)
                heldOnScreen.remove(trigger)?.let { onScreen(it, trigger, false, true) }
                sources.remove(trigger)?.close()
                if (setup != null) sources[trigger] = InputSurfaceSource(pad, InputRole.PRIMARY, setup.target)
            } else if (trigger in pressed) unpress(trigger, cancelled = true)
            if (setup != null) this.setups[trigger] = setup else this.setups.remove(trigger)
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
            KeyEvent.ACTION_DOWN -> if (source != null && enabled && repeatCount == 0 && held.add(trigger)) {
                touched(trigger, true)
                val setup = setups[trigger]
                if (setup?.action == AirTriggerAction.LATCH && trigger in pressed) unpress(trigger, cancelled = false)
                else if (trigger !in pressed) {
                    press(trigger, source)
                    if (setup?.action == AirTriggerAction.RAPID) rapid(trigger, 500L / setup.rate.clicksPerSecond)
                }
            }
            KeyEvent.ACTION_UP -> if (held.remove(trigger)) {
                touched(trigger, false)
                if (setups[trigger]?.action != AirTriggerAction.LATCH) {
                    stop(trigger)
                    if (trigger in pressed) unpress(trigger, cancelled = false)
                }
                return true
            }
        }
        return source != null
    }

    private fun rapid(trigger: AirTrigger, halfPeriod: Long) {
        val tick = object : Runnable {
            override fun run() {
                if (trigger in pressed) unpress(trigger, cancelled = false) else sources[trigger]?.let { press(trigger, it) }
                handler.postDelayed(this, halfPeriod)
            }
        }
        timers[trigger] = tick
        handler.postDelayed(tick, halfPeriod)
    }

    private fun stop(trigger: AirTrigger) {
        timers.remove(trigger)?.let(handler::removeCallbacks)
    }

    private fun press(trigger: AirTrigger, source: InputSurfaceSource) {
        pressed += trigger
        if (source.element == setups[trigger]?.element && onScreen(source.element.id, trigger, true, false)) {
            heldOnScreen[trigger] = source.element.id
            // The router counts held keys, so a toggle latched while its button was hidden is released before the button takes over.
            if (source.latched) source.release()
        } else source.update(1f)
    }

    private fun unpress(trigger: AirTrigger, cancelled: Boolean) {
        pressed -= trigger
        heldOnScreen.remove(trigger)?.let { onScreen(it, trigger, false, cancelled) }
            ?: sources[trigger]?.let { if (cancelled) it.cancel() else it.update(0f) }
    }

    fun release() {
        AirTrigger.entries.forEach(::stop)
        held.toList().forEach { held.remove(it); touched(it, false) }
        pressed.toList().forEach { unpress(it, cancelled = true) }
        sources.values.forEach { it.release() }
    }

    fun close() {
        release()
        sources.values.forEach { it.close() }
        sources.clear()
        setups.clear()
    }
}
