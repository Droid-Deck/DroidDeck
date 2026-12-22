package com.droiddeck.launcher.input

import android.content.Context
import android.hardware.input.InputManager
import android.os.Build
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.io.File
import java.util.Locale
import org.json.JSONObject

class GuestLayout private constructor(
    val deviceId: Int,
    private val descriptor: String?,
    val symbols: String,
    private val positions: Map<Int, Int>,
    private val typed: Map<Int, Int>,
    private val guestSettings: File? = null,
) {
    fun withGuestSettings(file: File?) = GuestLayout(deviceId, descriptor, symbols, positions, typed, file)

    @Volatile private var readStamp = -1L
    @Volatile private var guestPicked = false

    private fun guestPicksLayout(): Boolean {
        val file = guestSettings ?: return false
        val stamp = file.lastModified() * 31 + file.length()
        if (stamp != readStamp) {
            guestPicked = runCatching { picksLayout(file.readLines()) }.getOrDefault(false)
            readStamp = stamp
        }
        return guestPicked
    }

    fun fromLayoutKeyboard(event: KeyEvent): Boolean =
        event.deviceId == deviceId || (descriptor != null && event.device?.descriptor == descriptor)

    fun position(keyCode: Int): Int = positions[keyCode] ?: -1

    fun writeTo(runtimeDir: File) {
        File(runtimeDir, "xkb/symbols/$NAME").apply { parentFile?.mkdirs() }.writeText(symbols)
    }

    fun typing(ch: Int): Pair<Int, Int>? = typed[ch]?.let { (it shr 2) to (it and 3) }

    fun save(): String = JSONObject()
        .put("deviceId", deviceId)
        .putOpt("descriptor", descriptor)
        .put("symbols", symbols)
        .put("positions", JSONObject(positions.mapKeys { it.key.toString() }))
        .put("typed", JSONObject(typed.mapKeys { it.key.toString() }))
        .toString()

    sealed interface Typed {
        class Text(val ch: Int) : Typed
        class Key(val evdev: Int, val toggles: List<Pair<Int, Boolean>>) : Typed
    }

    fun typeLabel(code: Int, modifiers: Set<Int>): Typed? {
        val key = PC_KEYS[code]?.takeIf { it.label.length == 1 && it.label[0].code in 0x21..0x7e } ?: return null
        if (guestPicksLayout()) return null
        val shifts = modifiers.filter { it == KEY_LEFTSHIFT || it == KEY_RIGHTSHIFT }
        val shortcut = modifiers.size > shifts.size
        val label = if (shifts.isEmpty() || shortcut) key.label else key.shifted ?: key.label.uppercase(Locale.ROOT)
        val ch = label[0].code
        val (evdev, level) = typing(ch) ?: return if (shortcut) null else Typed.Text(ch)
        val toggles = toggles(level, shifts, KEY_RIGHTALT in modifiers)
        return Typed.Key(evdev, if (shortcut) toggles.filter { it.second } else toggles)
    }

    private fun toggles(level: Int, shifts: List<Int>, ralt: Boolean): List<Pair<Int, Boolean>> = buildList {
        if (level and 1 == 0) shifts.forEach { add(it to false) } else if (shifts.isEmpty()) add(KEY_LEFTSHIFT to true)
        if (level and 2 == 0) { if (ralt) add(KEY_RIGHTALT to false) } else if (!ralt) add(KEY_RIGHTALT to true)
    }

    companion object {
        const val NAME = "droiddeck"
        private const val GUEST_SETTINGS = "root/.config/kxkbrc"

        fun guestSettings(root: File) = File(root, GUEST_SETTINGS)

        fun picksLayout(lines: List<String>): Boolean {
            val layout = lines.map { it.trim() }.dropWhile { it != "[Layout]" }.drop(1).takeWhile { !it.startsWith("[") }
                .filter { '=' in it }.associate { it.substringBefore('=').substringBefore('[').trim() to it.substringAfter('=').trim() }
            val first = layout["LayoutList"].orEmpty().substringBefore(',').trim()
            return layout["Use"].toBoolean() && first.isNotEmpty() && first != NAME
        }

        private fun typesOnUs(ch: Int): Boolean =
            EvdevKeys.keycodeForChar(EvdevKeys.unshiftedChar(ch).takeIf { it != 0 } ?: ch) > 0

        @Volatile var active: GuestLayout? = null

        private class Location(val keyCode: Int, val evdev: Int, val name: String)

        private val LOCATIONS: List<Location> = buildList {
            add(Location(KeyEvent.KEYCODE_GRAVE, 41, "TLDE"))
            val digits = listOf(KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_5,
                KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_0,
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_EQUALS)
            digits.forEachIndexed { i, k -> add(Location(k, 2 + i, "AE%02d".format(Locale.ROOT, i + 1))) }
            val top = "QWERTYUIOP".map { letter(it) } + listOf(KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_RIGHT_BRACKET)
            top.forEachIndexed { i, k -> add(Location(k, 16 + i, "AD%02d".format(Locale.ROOT, i + 1))) }
            val home = "ASDFGHJKL".map { letter(it) } + listOf(KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE)
            home.forEachIndexed { i, k -> add(Location(k, 30 + i, "AC%02d".format(Locale.ROOT, i + 1))) }
            add(Location(KeyEvent.KEYCODE_BACKSLASH, 43, "BKSL"))
            val bottom = "ZXCVBNM".map { letter(it) } + listOf(KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SLASH)
            bottom.forEachIndexed { i, k -> add(Location(k, 44 + i, "AB%02d".format(Locale.ROOT, i + 1))) }
            add(Location(KeyEvent.KEYCODE_RO, 89, "AB11"))
            add(Location(KeyEvent.KEYCODE_YEN, 124, "AE13"))
        }

        private const val LSGT_EVDEV = 86
        private const val KEY_LEFTSHIFT = 42
        private const val KEY_RIGHTSHIFT = 54
        private const val KEY_RIGHTALT = 100

        private val LEVELS = intArrayOf(
            0,
            KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON,
            KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON,
            KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON,
        )

        private val DEAD_KEYS = mapOf(
            0x2cb to "dead_grave", 0x60 to "dead_grave", 0xb4 to "dead_acute", 0x2c6 to "dead_circumflex",
            0x5e to "dead_circumflex", 0x2dc to "dead_tilde", 0x7e to "dead_tilde", 0xaf to "dead_macron",
            0x2d8 to "dead_breve", 0x2d9 to "dead_abovedot", 0xa8 to "dead_diaeresis", 0x2da to "dead_abovering",
            0x2dd to "dead_doubleacute", 0x2c7 to "dead_caron", 0xb8 to "dead_cedilla", 0x2db to "dead_ogonek",
        )

        private fun letter(c: Char) = KeyEvent.KEYCODE_A + (c - 'A')

        fun build(
            deviceId: Int,
            descriptor: String?,
            keyCodeAt: (Int) -> Int,
            unsetCharOf: (Int, Int) -> Int = { _, _ -> 0 },
            charOf: (Int, Int) -> Int,
        ): GuestLayout? {
            val positions = LinkedHashMap<Int, Int>()
            val typed = LinkedHashMap<Int, Int>()
            val keys = ArrayList<Pair<String, IntArray>>()
            var standard = true
            var level3 = false
            fun place(keyCode: Int, evdev: Int, name: String): IntArray? {
                val chars = IntArray(4) { charOf(keyCode, LEVELS[it]) }
                if (chars[0] == 0) return null
                positions.putIfAbsent(keyCode, evdev)
                keys += name to chars
                chars.forEachIndexed { level, ch ->
                    if (ch != 0 && ch and KeyCharacterMap.COMBINING_ACCENT == 0) typed.putIfAbsent(ch, (evdev shl 2) or level)
                }
                if (chars[2] != 0 || chars[3] != 0) level3 = true
                return chars
            }
            for (location in LOCATIONS) {
                val keyCode = keyCodeAt(location.keyCode).takeIf { it > 0 } ?: continue
                val chars = place(keyCode, location.evdev, location.name) ?: continue
                if (keyCode != location.keyCode || !usChars(location.keyCode, chars, unsetCharOf)) standard = false
            }
            val extra = when {
                KeyEvent.KEYCODE_BACKSLASH !in positions -> KeyEvent.KEYCODE_BACKSLASH
                charOf(KeyEvent.KEYCODE_PLUS, 0).let { it != 0 && it != '+'.code } -> KeyEvent.KEYCODE_PLUS
                else -> 0
            }
            if (extra != 0) place(extra, LSGT_EVDEV, "LSGT")
            if (standard || keys.isEmpty()) return null
            val latin = keys.any { (_, chars) -> chars[0] in 'a'.code..'z'.code }
            return GuestLayout(deviceId, descriptor, symbols(keys, level3, latin), positions, typed)
        }

        private fun usChars(keyCode: Int, chars: IntArray, unsetCharOf: (Int, Int) -> Int): Boolean {
            if ((2..3).any { chars[it] != 0 && chars[it] != unsetCharOf(keyCode, LEVELS[it]) }) return false
            if (EvdevKeys.keycodeForChar(chars[0]) != keyCode) return false
            return EvdevKeys.unshiftedChar(chars[1]) == chars[0]
        }

        private fun keysym(ch: Int): String {
            if (ch == 0) return "NoSymbol"
            if (ch and KeyCharacterMap.COMBINING_ACCENT != 0) {
                return DEAD_KEYS[ch and KeyCharacterMap.COMBINING_ACCENT_MASK] ?: "NoSymbol"
            }
            val latin1 = ch in 0x20..0x7e || ch in 0xa0..0xff
            return "0x%x".format(if (latin1) ch else 0x1000000 + ch)
        }

        private fun symbols(keys: List<Pair<String, IntArray>>, level3: Boolean, latin: Boolean): String = buildString {
            append("default partial alphanumeric_keys\n")
            append("xkb_symbols \"basic\" {\n")
            append("    include \"us(basic)\"\n")
            append("    name[Group1] = \"DroidDeck\";\n")
            for ((name, chars) in keys) {
                val used = if (level3) 4 else 2
                val syms = (0 until used).map { keysym(chars[it]) }.dropLastWhile { it == "NoSymbol" }
                if (syms.isEmpty()) continue
                append("    key <").append(name).append("> { [ ").append(syms.joinToString(", ")).append(" ] };\n")
            }
            if (level3) append("    include \"level3(ralt_switch)\"\n")
            if (!latin) append("    include \"us(basic):2\"\n")
            append("};\n")
        }

        fun forKeyboard(device: InputDevice): GuestLayout? {
            val kcm = device.keyCharacterMap
            val keyCodeAt: (Int) -> Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { k -> device.getKeyCodeForKeyLocation(k) } else { k -> k }
            val unset = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
            return build(device.id, device.descriptor, keyCodeAt, unset::get) { keyCode, meta -> kcm.get(keyCode, meta) }
        }

        fun physicalKeyboard(context: Context): InputDevice? {
            val input = context.getSystemService(InputManager::class.java) ?: return null
            return input.inputDeviceIds.asSequence().mapNotNull { input.getInputDevice(it) }.firstOrNull { device ->
                !device.isVirtual && device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
                    device.supportsSource(InputDevice.SOURCE_KEYBOARD)
            }
        }

        fun forSession(context: Context, environment: List<String>, guestSettings: File? = null): GuestLayout? = runCatching {
            if (environment.any { it.startsWith("XKB_") }) null
            else physicalKeyboard(context)?.let(::forKeyboard)?.withGuestSettings(guestSettings)
        }.getOrNull()

        fun publish(layout: GuestLayout?, runtimeDir: File): GuestLayout? =
            layout?.takeIf { runCatching { it.writeTo(runtimeDir) }.isSuccess }.also { active = it }

        fun load(saved: String): GuestLayout {
            val json = JSONObject(saved)
            fun codes(name: String) = json.getJSONObject(name).let { o -> o.keys().asSequence().associate { it.toInt() to o.getInt(it) } }
            return GuestLayout(json.getInt("deviceId"), json.optString("descriptor").ifEmpty { null }, json.getString("symbols"),
                codes("positions"), codes("typed"))
        }

        fun restore(saved: String?, runtimeDir: File): GuestLayout? =
            saved?.let { runCatching { load(it) }.getOrNull() }.also { layout ->
                active = layout
                runCatching { layout?.writeTo(runtimeDir) }
            }

        internal fun caseFlipped(ch: Int): Int = when {
            Character.isLowerCase(ch) -> Character.toUpperCase(ch)
            Character.isUpperCase(ch) -> Character.toLowerCase(ch)
            else -> ch
        }

        private fun virtual(press: Long) = (press shr 32) <= 0

        fun sendTyped(layout: GuestLayout, event: KeyEvent, sendKey: (code: Int, down: Boolean) -> Unit): Boolean {
            val id = event.deviceId.toLong() shl 32 or event.keyCode.toLong()
            if (event.action != KeyEvent.ACTION_DOWN) {
                val (evdev, shared) = synchronized(layout.held) {
                    layout.held.remove(id)?.let { evdev -> evdev to layout.held.any { (other, code) -> code == evdev && virtual(other) == virtual(id) } }
                } ?: return false
                if (!shared) sendKey(evdev, false)
                return true
            }
            if (event.repeatCount == 0) synchronized(layout.held) {
                layout.held.remove(id)
                layout.heldText.remove(id)
            }
            val press = layout.pressFor(event) ?: return false
            synchronized(layout.held) { layout.held[id] = press.evdev }
            press.toggles.forEach { (code, down) -> sendKey(code, down) }
            sendKey(press.evdev, true)
            press.toggles.asReversed().forEach { (code, down) -> sendKey(code, !down) }
            return true
        }
    }

    private class Press(val evdev: Int, val toggles: List<Pair<Int, Boolean>>)

    private val held = HashMap<Long, Int>()

    private val heldText = HashSet<Long>()

    fun clearHeld() = synchronized(held) {
        held.clear()
        heldText.clear()
    }

    internal fun typingText(event: KeyEvent): Boolean =
        synchronized(held) { event.deviceId.toLong() shl 32 or event.keyCode.toLong() in heldText }

    fun untypable(event: KeyEvent): Int {
        if (fromLayoutKeyboard(event)) return 0
        val id = event.deviceId.toLong() shl 32 or event.keyCode.toLong()
        if (event.action == KeyEvent.ACTION_UP) return if (synchronized(held) { heldText.remove(id) }) 1 else 0
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) synchronized(held) { heldText.remove(id) }
        val meta = event.metaState
        if (meta and (KeyEvent.META_CTRL_ON or KeyEvent.META_META_ON or KeyEvent.META_ALT_LEFT_ON) != 0) return 0
        val typedAs = typedChar(event)
        if (typedAs <= ' '.code || typedAs == 0x7f || typedAs and KeyCharacterMap.COMBINING_ACCENT != 0) return 0
        if (if (guestPicksLayout()) typesOnUs(typedAs) else typedAs in typed) return 0
        val ch = if (event.deviceId > 0 && meta and KeyEvent.META_CAPS_LOCK_ON != 0) caseFlipped(typedAs) else typedAs
        if (event.action == KeyEvent.ACTION_DOWN) synchronized(held) { heldText.add(id) }
        return ch
    }

    private fun typedChar(event: KeyEvent): Int {
        val meta = event.metaState
        val physical = event.deviceId > 0
        val ralt = physical && meta and KeyEvent.META_ALT_RIGHT_ON != 0
        val lookup = (meta and KeyEvent.META_SHIFT_MASK) or
            (if (physical) 0 else meta and KeyEvent.META_CAPS_LOCK_ON) or
            (if (ralt) KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON else 0)
        return event.getUnicodeChar(lookup)
    }

    private fun pressFor(event: KeyEvent): Press? {
        if (fromLayoutKeyboard(event)) return position(event.keyCode).takeIf { it > 0 }?.let { Press(it, emptyList()) }
        if (guestPicksLayout()) return null
        val meta = event.metaState
        val physical = event.deviceId > 0
        val ralt = physical && meta and KeyEvent.META_ALT_RIGHT_ON != 0
        val ch = typedChar(event)
        if (ch <= 0 || ch and KeyCharacterMap.COMBINING_ACCENT != 0) return null
        val (evdev, level) = typing(ch) ?: return null
        val shifts = if (!physical) emptyList() else listOfNotNull(
            KEY_LEFTSHIFT.takeIf { meta and KeyEvent.META_SHIFT_LEFT_ON != 0 },
            KEY_RIGHTSHIFT.takeIf { meta and KeyEvent.META_SHIFT_RIGHT_ON != 0 },
        )
        return Press(evdev, toggles(level, shifts, ralt))
    }
}
