package com.droiddeck.launcher.input

import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.hardware.input.InputManager
import android.os.Looper
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import java.io.File
import java.time.Duration
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.InputDeviceBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [JoyConPadTest.RecordingWriter::class])
class RedMagicAirTriggersTest {
    private val events = mutableListOf<String>()
    private val router = InputRouter(object : InputOutput {
        override fun key(code: Int, down: Boolean) { events += "key:$code:$down" }
        override fun button(code: Int, down: Boolean) { events += "button:$code:$down" }
        override fun pointer(dx: Float, dy: Float) {}
        override fun scroll(steps: Int) {}
        override fun command(command: InputCommand) { events += command.name }
        override fun command(command: InputCommand, role: InputRole) { events += "${command.name}:$role" }
        override fun requestMotion() {}
    })
    private val context = RuntimeEnvironment.getApplication()
    private val bridge = PadBridge(File(context.cacheDir, "air-trigger-input"))
    private val input = AirTriggerInput(bridge)
    private val lt = InputSurfaceElement(InputControl.LT, .1f, .1f, .1f, .1f)
    private val rt = InputSurfaceElement(InputControl.RT, .8f, .1f, .1f, .1f)
    private val jump = InputSurfaceElement(InputControl.A, .8f, .8f, .1f, .1f, id = "custom:jump", name = "Jump")
    private val stick = InputSurfaceElement(InputControl.LS, .1f, .7f, .2f, .2f)
    private val layout = SavedInputLayout("pad", "Pad", listOf(lt, rt, jump, stick))

    @Before fun setup() { bridge.setInputRouter(router); DeckControls.setRouter(router) }
    @After fun close() { input.close(); bridge.stop(); DeckControls.setRouter(null); DeckControls.releaseAll() }

    private fun bind(vararg actions: Pair<String, InputAction>) {
        bridge.setInputProfile(InputProfile("test", elements = mapOf(InputRole.PRIMARY to mapOf(*actions))))
    }
    private fun setups(vararg chosen: Pair<AirTrigger, InputSurfaceElement>) = chosen.associate { (trigger, element) -> trigger to AirTriggerSetup(element) }
    private fun down(trigger: AirTrigger, enabled: Boolean = true, repeat: Int = 0) = input.onKey(trigger, KeyEvent.ACTION_DOWN, repeat, enabled)
    private fun up(trigger: AirTrigger) = input.onKey(trigger, KeyEvent.ACTION_UP, 0, true)
    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun keyboard(
        id: Int,
        name: String,
        vararg keys: Int,
        external: Boolean = false,
        sources: Int = InputDevice.SOURCE_KEYBOARD,
    ): InputDevice {
        val device = InputDeviceBuilder.newBuilder().setId(id).setName(name).setDescriptor("keyboard-$id")
            .setExternal(external).setSources(sources)
            .setKeyCharacterMap(KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)).build()
        val manager = shadowOf(context.getSystemService(InputManager::class.java))
        manager.addInputDevice(device)
        manager.addInputDeviceKeys(id, keys)
        return device
    }

    private fun installTgkProvider() {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "cn.nubia.gamelauncher"
            providers = arrayOf(ProviderInfo().apply {
                authority = "cn.nubia.tgk.data.TgkDataProvider"
                packageName = "cn.nubia.gamelauncher"
                name = "cn.nubia.tgk.data.TgkDataProvider"
            })
        })
    }

    @Test fun aGameLayoutCopyKeepsTheTriggerMappingsOfItsSource() {
        AirTriggerPrefs.setButton(context, "shared", AirTrigger.LEFT, "jump")
        AirTriggerPrefs.setAction(context, "shared", AirTrigger.LEFT, AirTriggerAction.entries.last())
        AirTriggerPrefs.setButton(context, "copy", AirTrigger.RIGHT, "fire")
        AirTriggerPrefs.copyLayout(context, "shared", "copy")
        assertEquals("jump", AirTriggerPrefs.button(context, "copy", AirTrigger.LEFT))
        assertEquals(AirTriggerAction.entries.last(), AirTriggerPrefs.action(context, "copy", AirTrigger.LEFT))
        assertEquals("fire", AirTriggerPrefs.button(context, "copy", AirTrigger.RIGHT))
        assertEquals("jump", AirTriggerPrefs.button(context, "shared", AirTrigger.LEFT))
    }

    @Test fun onlyTheTriggerDeviceKeysAreAirTriggers() {
        val triggers = keyboard(10, "nubia_tgk_aw_sar0_ch0")
        val externalKeyboard = keyboard(11, "Keychron K2", KeyEvent.KEYCODE_F7, KeyEvent.KEYCODE_F8, external = true)
        assertEquals(AirTrigger.LEFT, AirTrigger.of(KeyEvent.KEYCODE_F7, triggers))
        assertEquals(AirTrigger.RIGHT, AirTrigger.of(KeyEvent.KEYCODE_F8, triggers))
        assertNull(AirTrigger.of(KeyEvent.KEYCODE_F7, externalKeyboard))
        assertNull(AirTrigger.of(KeyEvent.KEYCODE_F8, null))
        assertNull(AirTrigger.of(KeyEvent.KEYCODE_VOLUME_DOWN, triggers))
    }

    @Test fun theUnnamedInternalKeyboardCanContainBothTriggers() {
        val left = KeyEvent.KEYCODE_F7
        val right = KeyEvent.KEYCODE_F8
        val merged = keyboard(10, "", left, right, KeyEvent.KEYCODE_POWER)
        assertEquals(AirTrigger.LEFT, AirTrigger.of(left, merged))
        assertEquals(AirTrigger.RIGHT, AirTrigger.of(right, merged))
        assertNull(AirTrigger.of(left, keyboard(11, "", left, right, external = true)))
        assertNull(AirTrigger.of(left, keyboard(12, "", left)))
        assertNull(AirTrigger.of(left, keyboard(-1, "", left, right)))
    }

    @Test fun aNamedBuiltInMergedDeviceCanContainBothTriggers() {
        val left = KeyEvent.KEYCODE_F7
        val right = KeyEvent.KEYCODE_F8
        val goodix = keyboard(3, "goodix_fp", left, right, KeyEvent.KEYCODE_HOME)
        val gpio = keyboard(4, "gpio-keys", left, right, KeyEvent.KEYCODE_VOLUME_UP)
        assertEquals(AirTrigger.LEFT, AirTrigger.of(left, goodix))
        assertEquals(AirTrigger.RIGHT, AirTrigger.of(right, goodix))
        assertEquals(AirTrigger.LEFT, AirTrigger.of(left, gpio))
        assertNull(AirTrigger.of(KeyEvent.KEYCODE_HOME, goodix))
        assertNull(AirTrigger.of(left, keyboard(11, "Keychron K2", left, right, external = true)))
        assertNull(AirTrigger.of(left, keyboard(12, "goodix_fp", left)))
        assertNull(AirTrigger.of(left, keyboard(-1, "goodix_fp", left, right)))
        assertNull(AirTrigger.of(left, keyboard(13, "goodix_fp", left, right, sources = InputDevice.SOURCE_TOUCHSCREEN)))
    }

    @Test fun supportedRequiresGameSpaceProviderAndATriggerDevice() {
        val left = KeyEvent.KEYCODE_F7
        val right = KeyEvent.KEYCODE_F8
        keyboard(3, "goodix_fp", left, right)
        assertFalse(RedMagicAirTriggers.supported(context))
        installTgkProvider()
        assertTrue(RedMagicAirTriggers.supported(context))
    }

    @Test fun supportedRejectsExternalOrIncompleteNamedDevicesEvenWithProvider() {
        installTgkProvider()
        keyboard(11, "Keychron K2", KeyEvent.KEYCODE_F7, KeyEvent.KEYCODE_F8, external = true)
        keyboard(12, "goodix_fp", KeyEvent.KEYCODE_F7)
        keyboard(-1, "goodix_fp", KeyEvent.KEYCODE_F7, KeyEvent.KEYCODE_F8)
        assertFalse(RedMagicAirTriggers.supported(context))
    }

    @Test fun theTriggerLightUsesTheCodeRedMagicsSettingsGiveTheChosenEffect() {
        val settings = """{"version":1,"shoulder_effects":{"close":"02000000","steady":"02101009","pulse":"021"},"selection":"02101000"}"""
        assertEquals("02101009", RedMagicAirTriggers.shoulderEffect(settings, AirTriggerLed.STEADY))
        assertEquals("02000000", RedMagicAirTriggers.shoulderEffect(settings, AirTriggerLed.OFF))
        assertEquals("02102000", RedMagicAirTriggers.shoulderEffect(settings, AirTriggerLed.PULSE))
        assertEquals("02101000", RedMagicAirTriggers.shoulderEffect(null, AirTriggerLed.STEADY))
        assertEquals("02102000", RedMagicAirTriggers.shoulderEffect("not json", AirTriggerLed.PULSE))
    }

    @Test fun openingShowsTheIdleLightAndAppliesAgainAfterGameSpacesOwnSetup() {
        val calls = mutableListOf<String>()
        val worker = RedMagicAirTriggers.worker
        val lights = RedMagicAirTriggers.lights
        RedMagicAirTriggers.worker = Executor { it.run() }
        RedMagicAirTriggers.lights = object : TriggerLights {
            override fun request(action: Int) { calls += "$action" }
            override fun setEffect(effect: String) { calls += effect }
        }
        Settings.Global.putString(context.contentResolver, "lighting_shoulder_config_json", """{"shoulder_effects":{"pulse":"02102000"}}""")
        AirTriggerPrefs.setLed(context, AirTriggerLed.PULSE)
        try {
            val opened = listOf("110", "02102000", "107", "109")
            RedMagicAirTriggers.open(context)
            assertEquals(opened, calls)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(opened + opened, calls)
            RedMagicAirTriggers.restore(context)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertEquals(opened + opened + "111", calls)
        } finally {
            RedMagicAirTriggers.worker = worker
            RedMagicAirTriggers.lights = lights
        }
    }

    @Test fun triggersDefaultToTheLayoutTriggersAndFollowAChoiceThatStillExists() {
        assertEquals(lt, AirTriggerButtons.resolve(layout, AirTrigger.LEFT, null))
        assertEquals(rt, AirTriggerButtons.resolve(layout, AirTrigger.RIGHT, null))
        assertEquals(jump, AirTriggerButtons.resolve(layout, AirTrigger.LEFT, "custom:jump"))
        assertEquals(lt, AirTriggerButtons.resolve(layout, AirTrigger.LEFT, "custom:removed"))
        assertEquals(listOf(lt, rt, jump), AirTriggerButtons.options(layout))
    }

    @Test fun aLayoutWithoutTriggersStillOffersTheControllerTriggers() {
        val buttons = SavedInputLayout("buttons", "Buttons", listOf(jump))
        assertEquals(listOf("custom:jump", "legacy:lt", "legacy:rt"), AirTriggerButtons.options(buttons).map { it.id })
        assertEquals("legacy:rt", AirTriggerButtons.resolve(buttons, AirTrigger.RIGHT, null).id)
        assertEquals("legacy:lt", AirTriggerButtons.resolve(null, AirTrigger.LEFT, null).id)
    }

    @Test fun touchFeedbackStartsOffWithASteadyLight() {
        assertFalse(AirTriggerPrefs.vibration(context))
        assertFalse(AirTriggerPrefs.screenLight(context))
        assertEquals(AirTriggerLed.STEADY, AirTriggerPrefs.led(context))
        AirTriggerPrefs.setVibration(context, true)
        AirTriggerPrefs.setScreenLight(context, true)
        AirTriggerPrefs.setLed(context, AirTriggerLed.OFF)
        assertTrue(AirTriggerPrefs.vibration(context))
        assertTrue(AirTriggerPrefs.screenLight(context))
        assertEquals(AirTriggerLed.OFF, AirTriggerPrefs.led(context))
    }

    @Test fun actionsAndRatesAreSavedPerLayoutBesideTheButton() {
        assertEquals(AirTriggerAction.TAP, AirTriggerPrefs.action(context, "pad", AirTrigger.LEFT))
        assertEquals(RapidFireRate.NORMAL, AirTriggerPrefs.rate(context, "pad", AirTrigger.LEFT))
        AirTriggerPrefs.setButton(context, "pad", AirTrigger.LEFT, "custom:jump")
        AirTriggerPrefs.setAction(context, "pad", AirTrigger.LEFT, AirTriggerAction.RAPID)
        AirTriggerPrefs.setRate(context, "pad", AirTrigger.LEFT, RapidFireRate.HIGH)
        assertEquals("custom:jump", AirTriggerPrefs.button(context, "pad", AirTrigger.LEFT))
        assertEquals(AirTriggerAction.RAPID, AirTriggerPrefs.action(context, "pad", AirTrigger.LEFT))
        assertEquals(RapidFireRate.HIGH, AirTriggerPrefs.rate(context, "pad", AirTrigger.LEFT))
        assertEquals(AirTriggerAction.TAP, AirTriggerPrefs.action(context, "pad", AirTrigger.RIGHT))
        assertEquals(AirTriggerAction.TAP, AirTriggerPrefs.action(context, "other", AirTrigger.LEFT))
    }

    @Test fun aLongPressLatchesTheButtonUntilTheNextTouch() {
        val touches = mutableListOf<String>()
        val latch = AirTriggerInput(bridge, touched = { trigger, down -> touches += "$trigger:$down" })
        bind("legacy:lt" to InputAction.Keys(listOf(42)))
        latch.configure(mapOf(AirTrigger.LEFT to AirTriggerSetup(lt, AirTriggerAction.LATCH)))
        latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        assertTrue(latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true))
        idle(1_000)
        assertEquals(listOf("key:42:true"), events)
        latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        assertEquals(listOf("key:42:true", "key:42:false"), events)
        latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        latch.close()
        assertEquals(listOf("key:42:true", "key:42:false"), events)
        assertEquals(listOf("LEFT:true", "LEFT:false", "LEFT:true", "LEFT:false"), touches)
    }

    @Test fun aLongPressOnAToggleButtonLetsGoOnTheNextTouch() {
        val screen = mutableListOf<String>()
        val latch = AirTriggerInput(bridge, { id, _, held, _ -> screen += "$id:$held"; true })
        bind("custom:jump" to InputAction.Keys(listOf(57)))
        latch.configure(mapOf(AirTrigger.LEFT to AirTriggerSetup(jump.copy(toggle = true), AirTriggerAction.LATCH)))
        latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true); latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true); latch.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        latch.close()
        assertEquals(listOf("key:57:true", "key:57:false"), events)
        assertEquals(emptyList<String>(), screen)
    }

    @Test fun aSingleTapHoldsTheButtonWhileTheTriggerIsTouched() {
        bind("legacy:lt" to InputAction.Keys(listOf(42)))
        input.configure(mapOf(AirTrigger.LEFT to AirTriggerSetup(lt, AirTriggerAction.TAP)))
        down(AirTrigger.LEFT)
        idle(1_000)
        assertEquals(listOf("key:42:true"), events)
        up(AirTrigger.LEFT)
        assertEquals(listOf("key:42:true", "key:42:false"), events)
    }

    @Test fun rapidFireClicksAtTheChosenRateWhileHeld() {
        val rapid = AirTriggerInput(bridge)
        bind("legacy:lt" to InputAction.Keys(listOf(42)))
        rapid.configure(mapOf(AirTrigger.LEFT to AirTriggerSetup(lt, AirTriggerAction.RAPID, RapidFireRate.NORMAL)))
        rapid.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        idle(950)
        assertEquals(10, events.size)
        assertEquals("key:42:true", events.first())
        assertEquals(5, events.count { it == "key:42:true" })
        rapid.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        idle(1_000)
        rapid.close()
        assertEquals(10, events.size)
        assertEquals("key:42:false", events.last())
    }

    @Test fun liftingTheTriggerMidClickEndsRapidFireReleased() {
        val rapid = AirTriggerInput(bridge)
        bind("legacy:lt" to InputAction.Keys(listOf(42)))
        rapid.configure(mapOf(AirTrigger.LEFT to AirTriggerSetup(lt, AirTriggerAction.RAPID, RapidFireRate.HIGH)))
        rapid.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        idle(120)
        rapid.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        idle(500)
        rapid.close()
        assertEquals(listOf("key:42:true", "key:42:false", "key:42:true", "key:42:false"), events)
    }

    @Test fun rapidFireClicksAToggleButtonAsAPlainOneThatEndsReleased() {
        val screen = mutableListOf<String>()
        val rapid = AirTriggerInput(bridge, { id, _, held, _ -> screen += "$id:$held"; true })
        bind("custom:jump" to InputAction.Keys(listOf(57)))
        rapid.configure(mapOf(AirTrigger.LEFT to AirTriggerSetup(jump.copy(toggle = true), AirTriggerAction.RAPID)))
        rapid.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        idle(250)
        rapid.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        rapid.close()
        assertEquals(listOf("key:57:true", "key:57:false", "key:57:true", "key:57:false"), events)
        assertEquals(emptyList<String>(), screen)
    }

    @Test fun changingTheActionMidPressLetsGoOfTheButtonUntilTheNextTouch() {
        bind("legacy:lt" to InputAction.Keys(listOf(42)))
        input.configure(setups(AirTrigger.LEFT to lt))
        down(AirTrigger.LEFT)
        input.configure(mapOf(AirTrigger.LEFT to AirTriggerSetup(lt, AirTriggerAction.RAPID)))
        idle(500)
        assertTrue(up(AirTrigger.LEFT))
        assertEquals(listOf("key:42:true", "key:42:false"), events)
        down(AirTrigger.LEFT)
        idle(250)
        up(AirTrigger.LEFT)
        assertEquals(listOf("key:42:true", "key:42:false", "key:42:true", "key:42:false", "key:42:true", "key:42:false"), events)
    }

    @Test fun choicesAreSavedPerLayoutAndTheToggleStartsOff() {
        assertFalse(AirTriggerPrefs.enabled(context))
        AirTriggerPrefs.setEnabled(context, true)
        AirTriggerPrefs.setButton(context, "pad", AirTrigger.LEFT, "custom:jump")
        assertTrue(AirTriggerPrefs.enabled(context))
        assertEquals("custom:jump", AirTriggerPrefs.button(context, "pad", AirTrigger.LEFT))
        assertNull(AirTriggerPrefs.button(context, "pad", AirTrigger.RIGHT))
        assertNull(AirTriggerPrefs.button(context, "other", AirTrigger.LEFT))
    }

    @Test fun aTriggerPressesTheChosenLayoutButton() {
        bind("legacy:lt" to InputAction.Keys(listOf(42)), "custom:jump" to InputAction.Keys(listOf(57)))
        input.configure(setups(AirTrigger.LEFT to lt, AirTrigger.RIGHT to jump))
        assertTrue(down(AirTrigger.LEFT)); assertTrue(down(AirTrigger.RIGHT))
        assertTrue(up(AirTrigger.RIGHT)); assertTrue(up(AirTrigger.LEFT))
        assertEquals(listOf("key:42:true", "key:57:true", "key:57:false", "key:42:false"), events)
    }

    @Test fun keyRepeatsAndPressesWhileInputIsBlockedAreSwallowed() {
        bind("legacy:lt" to InputAction.Keys(listOf(42)))
        input.configure(setups(AirTrigger.LEFT to lt))
        assertTrue(down(AirTrigger.LEFT, enabled = false))
        assertTrue(up(AirTrigger.LEFT))
        assertTrue(down(AirTrigger.LEFT)); assertTrue(down(AirTrigger.LEFT, repeat = 1))
        assertTrue(up(AirTrigger.LEFT))
        assertEquals(listOf("key:42:true", "key:42:false"), events)
    }

    @Test fun switchingOffReleasesAHeldButtonAndLetsTheKeysThrough() {
        bind("legacy:lt" to InputAction.Keys(listOf(42)))
        input.configure(setups(AirTrigger.LEFT to lt))
        assertFalse(down(AirTrigger.RIGHT))
        down(AirTrigger.LEFT)
        input.configure(emptyMap())
        assertEquals(listOf("key:42:true", "key:42:false"), events)
        assertTrue(up(AirTrigger.LEFT))
        assertFalse(down(AirTrigger.LEFT))
        assertEquals(2, events.size)
    }

    @Test fun aButtonShownOnScreenTakesThePressAndTheTriggersLight() {
        val screen = mutableListOf<String>()
        val lights = mutableListOf<Int>()
        val onScreen = AirTriggerInput(bridge, { id, trigger, held, cancelled -> screen += "$id:$trigger:$held:$cancelled"; id == "custom:jump" },
            { trigger, down -> lights += if (down) trigger.pressLight else trigger.releaseLight })
        bind("legacy:lt" to InputAction.Keys(listOf(42)), "custom:jump" to InputAction.Keys(listOf(57)))
        onScreen.configure(setups(AirTrigger.LEFT to lt, AirTrigger.RIGHT to jump))
        onScreen.onKey(AirTrigger.RIGHT, KeyEvent.ACTION_DOWN, 0, true); onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        onScreen.onKey(AirTrigger.RIGHT, KeyEvent.ACTION_UP, 0, true); onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, false); onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        onScreen.close()
        assertEquals(listOf("custom:jump:RIGHT:true:false", "legacy:lt:LEFT:true:false", "custom:jump:RIGHT:false:false"), screen)
        assertEquals(listOf("key:42:true", "key:42:false"), events)
        assertEquals(listOf(108, 106, 109, 107), lights)
    }

    @Test fun switchingOffLetsGoOfTheOnScreenButton() {
        val screen = mutableListOf<String>()
        val onScreen = AirTriggerInput(bridge, { id, trigger, held, cancelled -> screen += "$id:$trigger:$held:$cancelled"; true })
        onScreen.configure(setups(AirTrigger.LEFT to jump))
        onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        onScreen.configure(emptyMap())
        assertTrue(onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true))
        assertEquals(listOf("custom:jump:LEFT:true:false", "custom:jump:LEFT:false:true"), screen)
    }

    @Test fun aForcedReleaseDoesNotRunACommandButtonButAKeyUpDoes() {
        bind("custom:jump" to InputAction.Command(InputCommand.KEYBOARD))
        input.configure(setups(AirTrigger.LEFT to jump))
        down(AirTrigger.LEFT)
        input.release()
        up(AirTrigger.LEFT)
        assertEquals(emptyList<String>(), events)
        down(AirTrigger.LEFT); up(AirTrigger.LEFT)
        assertEquals(listOf("KEYBOARD:PRIMARY"), events)
    }

    @Test fun aToggleLatchedWhileItsButtonWasHiddenIsHandedToTheShownButton() {
        var shown = false
        val screen = mutableListOf<String>()
        val onScreen = AirTriggerInput(bridge, { id, _, held, _ -> screen += "$id:$held"; shown })
        bind("custom:jump" to InputAction.Keys(listOf(57)))
        onScreen.configure(setups(AirTrigger.LEFT to jump.copy(toggle = true)))
        onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true); onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        assertEquals(listOf("key:57:true"), events)
        shown = true
        onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_DOWN, 0, true)
        assertEquals(listOf("key:57:true", "key:57:false"), events)
        onScreen.onKey(AirTrigger.LEFT, KeyEvent.ACTION_UP, 0, true)
        onScreen.close()
        assertEquals(listOf("custom:jump:true", "custom:jump:true", "custom:jump:false"), screen)
    }

    @Test fun choosingAnotherButtonMovesTheTriggerWithoutLeavingTheOldOneHeld() {
        bind("legacy:lt" to InputAction.Keys(listOf(42)), "custom:jump" to InputAction.Keys(listOf(57)))
        input.configure(setups(AirTrigger.LEFT to lt))
        down(AirTrigger.LEFT)
        input.configure(setups(AirTrigger.LEFT to jump))
        up(AirTrigger.LEFT)
        down(AirTrigger.LEFT); up(AirTrigger.LEFT)
        assertEquals(listOf("key:42:true", "key:42:false", "key:57:true", "key:57:false"), events)
    }
}
