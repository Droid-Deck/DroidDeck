package com.droiddeck.launcher.input

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WinlatorLayoutsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val profile = """
        {"id":3,"name":"Shooter","cursorSpeed":1,"elements":[
          {"type":"D_PAD","shape":"CIRCLE","bindings":["KEY_W","KEY_D","KEY_S","KEY_A"],"scale":1,"x":0.1,"y":0.7,"toggleSwitch":false,"text":"","iconId":0},
          {"type":"BUTTON","shape":"CIRCLE","bindings":["MOUSE_LEFT_BUTTON","NONE","NONE","NONE"],"scale":1,"x":0.85,"y":0.75,"toggleSwitch":false,"text":"","iconId":0},
          {"type":"BUTTON","shape":"RECT","bindings":["KEY_SPACE","NONE","NONE","NONE"],"scale":1.2,"x":0.9,"y":0.5,"toggleSwitch":true,"text":"Jump","iconId":0},
          {"type":"BUTTON","shape":"ROUND_RECT","bindings":["GAMEPAD_BUTTON_L2","NONE","NONE","NONE"],"scale":1,"x":0.1,"y":0.1,"toggleSwitch":false,"text":"","iconId":0},
          {"type":"STICK","shape":"CIRCLE","bindings":["GAMEPAD_RIGHT_THUMB_UP","GAMEPAD_RIGHT_THUMB_RIGHT","GAMEPAD_RIGHT_THUMB_DOWN","GAMEPAD_RIGHT_THUMB_LEFT"],"scale":1,"x":0.7,"y":0.7,"toggleSwitch":false,"text":"","iconId":0},
          {"type":"TRACKPAD","shape":"CIRCLE","bindings":["MOUSE_MOVE_UP","MOUSE_MOVE_RIGHT","MOUSE_MOVE_DOWN","MOUSE_MOVE_LEFT"],"scale":1,"x":0.5,"y":0.5,"toggleSwitch":false,"text":"","iconId":0},
          {"type":"RANGE_BUTTON","shape":"CIRCLE","bindings":["NONE","NONE","NONE","NONE"],"scale":0.85,"x":0.5,"y":0.07,"toggleSwitch":false,"text":"","iconId":0,"range":"FROM_F1_TO_F12"},
          {"type":"BUTTON","shape":"CIRCLE","bindings":["NONE","NONE","NONE","NONE"],"scale":1,"x":0.3,"y":0.3,"toggleSwitch":false,"text":"","iconId":0}
        ]}
    """.trimIndent()

    @Test fun recognisesWinlatorFilesOnly() {
        assertTrue(WinlatorLayouts.isIcp(profile))
        assertFalse(WinlatorLayouts.isIcp("""{"version":1,"keys":[]}"""))
        assertFalse(WinlatorLayouts.isIcp("not json"))
    }

    @Test fun tinyCircleScaleKeepsACircleOnScreen() {
        val raw = """{"elements":[{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":1e-43,"x":0.5,"y":0.5}]}"""
        val (layout, _) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 2400, 1080, id = "l", bindingsId = "b")!!
        val e = layout.elements.single()
        assertEquals(e.width * 2400, e.height * 1080, 1f)
    }

    @Test fun subnormalCircleScalesKeepACircleOnScreen() {
        listOf("1e-310", "1e-320").forEach { scale ->
            val raw = """{"elements":[{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":$scale,"x":0.5,"y":0.5}]}"""
            val (layout, _) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 2400, 1080, id = "l", bindingsId = "b")!!
            val e = layout.elements.single()
            assertTrue(e.width < .5f && e.height < .5f)
            assertEquals(e.width * 2400, e.height * 1080, 1f)
        }
    }

    @Test fun hugeScalesAndAspectsStillGiveFiniteGeometry() {
        val raw = """{"elements":[{"type":"BUTTON","shape":"RECT","bindings":["KEY_A"],"scale":1e38,"aspect":1e38,"x":0.5,"y":0.5},
            {"type":"BUTTON","shape":"RECT","bindings":["KEY_B"],"scale":1,"x":0.2,"y":0.2}]}"""
        val (layout, _) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 2400, 1080, id = "l", bindingsId = "b")!!
        assertEquals(2, layout.elements.size)
        layout.elements.forEach { assertTrue(it.width.isFinite() && it.height.isFinite() && it.x.isFinite() && it.y.isFinite()) }
    }

    @Test fun oversizedControlsShrinkUniformlyAndFittingWideAspectsStay() {
        val raw = """{"elements":[{"type":"BUTTON","shape":"RECT","bindings":["KEY_A"],"scale":13,"x":0.5,"y":0.5},
            {"type":"BUTTON","shape":"RECT","bindings":["KEY_B"],"scale":0.1,"aspect":40,"x":0.5,"y":0.5}]}"""
        val (layout, _) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 2400, 1080, id = "l", bindingsId = "b")!!
        val big = layout.elements[0]
        assertEquals(1f, big.height, .001f)
        assertEquals(2f, big.width * 2400f / (big.height * 1080f), .01f)
        val wide = layout.elements[1]
        assertEquals(40f, wide.width * 2400f / (wide.height * 1080f), .5f)
    }

    @Test fun aLayoutImportedInPortraitMatchesTheLandscapeImport() {
        val landscape = WinlatorLayouts.import(profile, "x", InputLayoutScreen.MAIN, 2400, 1080, id = "l", bindingsId = "b")!!
        val portrait = WinlatorLayouts.import(profile, "x", InputLayoutScreen.MAIN, 1080, 2400, id = "l", bindingsId = "b")!!
        assertEquals(2400f / 1080f, portrait.first.aspect, .001f)
        assertEquals(landscape.first.elements.map { it.copy(id = "") }, portrait.first.elements.map { it.copy(id = "") })
        val exported = InputLayoutFile.export(landscape.first, landscape.second, 1000, 600)!!
        assertEquals(exported, InputLayoutFile.export(landscape.first, landscape.second, 600, 1000))
        val back = InputLayoutFile.import(context, exported, "x", InputLayoutScreen.MAIN, InputSurfaceStyle(), 600, 1000, 2f)!!
        assertTrue(back.first.aspect > 1f)
    }

    @Test fun aPortraitOnlyLayoutKeepsItsFrameThroughExportAndImport() {
        // A 100 px circle on a 600×1000 portrait screen.
        val circle = InputSurfaceElement(InputControl.A, .4f, .5f, 100f / 600f, 100f / 1000f, "jump", InputElementKind.BUTTON, "Jump",
            buttonShape = InputButtonShape.CIRCLE)
        val tall = SavedInputLayout("l", "Tall", listOf(circle), screen = InputLayoutScreen.MAIN, aspect = .6f)
        val preset = SavedInputBindings("b", "Tall", false, "l", elements = mapOf("jump" to InputAction.Keys(listOf(57))))
        val exported = InputLayoutFile.export(tall, preset, 1000, 600)!!
        assertEquals(exported, InputLayoutFile.export(tall, preset, 600, 1000))
        val back = InputLayoutFile.import(context, exported, "x", InputLayoutScreen.MAIN, InputSurfaceStyle(), 1000, 600, 1f)!!.first
        assertEquals(.6f, back.aspect, .001f)
        val again = back.elements.single()
        assertEquals(circle.height, again.height, circle.height * .1f)
        assertEquals(circle.x + circle.width / 2, again.x + again.width / 2, .01f)
    }

    @Test fun convertsEachKindOfControl() {
        val (layout, bindings) = WinlatorLayouts.import(profile, "fallback", InputLayoutScreen.MAIN, 2400, 1080)!!
        assertEquals("Shooter", layout.name)
        assertEquals(18, layout.elements.size)
        assertTrue(layout.elements.all { it.x in 0f..1f && it.y in 0f..1f && it.x + it.width <= 1.001f && it.y + it.height <= 1.001f })
        fun action(name: String) = bindings.elements.getValue(layout.elements.first { it.name == name }.id)

        val dpad = layout.elements.single { it.kind == InputElementKind.DPAD }
        assertEquals(InputAction.Directions(17, 32, 31, 30), bindings.elements[dpad.id])
        assertEquals(InputAction.MouseButton(272), action("Left"))
        val jump = layout.elements.single { it.name == "Jump" }
        assertTrue(jump.toggle)
        assertEquals(InputButtonShape.RECTANGLE, jump.buttonShape)
        assertEquals(InputAction.Keys(listOf(57)), bindings.elements[jump.id])
        val trigger = layout.elements.single { it.kind == InputElementKind.TRIGGER }
        assertEquals(InputAction.Native(InputControl.LT), bindings.elements[trigger.id])
        val stick = layout.elements.single { it.kind == InputElementKind.STICK }
        assertEquals(InputAction.Native(InputControl.RS), bindings.elements[stick.id])
        val pad = layout.elements.single { it.kind == InputElementKind.TRACKPAD }
        assertEquals(InputAction.Pointer(), bindings.elements[pad.id])
        assertEquals((1..12).map { "F$it" }, layout.elements.filter { it.name.matches(Regex("F[0-9]+")) }.map { it.name })
        assertEquals(InputAction.Keys(listOf(59)), action("F1"))

        val dpadWide = dpad.width * 2400
        val dpadTall = dpad.height * 1080
        assertEquals(dpadWide, dpadTall, 2f)
    }

    @Test fun theImportedLayoutJoinsTheLibrary() {
        val (layout, bindings) = WinlatorLayouts.import(profile, "fallback", InputLayoutScreen.MAIN, 2400, 1080)!!
        val library = InputLibraries.read(context)
        val updated = library.withLayout(layout).withPreset(bindings).chooseLayout(InputProfile.GAME, InputRole.PRIMARY, layout.id).validate()
        assertEquals(layout.id, updated.activeLayout(false, InputRole.PRIMARY)?.id)
        assertEquals(updated, InputLibraries.decode(InputLibraries.encode(updated)))
    }

    @Test fun readsTheCommunityIndex() {
        assertEquals(listOf("Bioshock.icp", "Dark Souls 2.icp"),
            WinlatorLayouts.parseIndex("Bioshock.icp\n\nDark Souls 2.icp\r\nREADME.md\n../evil.icp\nBioshock.icp\n"))
        assertEquals("https://raw.githubusercontent.com/brunodev85/winlator/main/input_controls/Dark%20Souls%202.icp",
            WinlatorLayouts.fileUrl("Dark Souls 2.icp"))
    }

    @Test fun multiKeyButtonsBecomeChordsAndOldModifierNamesWork() {
        val raw = """{"cursorSpeed":1,"elements":[
          {"type":"BUTTON","shape":"RECT","bindings":["KEY_CTRL_L","KEY_C","NONE","NONE"],"scale":1,"x":0.5,"y":0.5,"text":""},
          {"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_SHIFT","NONE","NONE","NONE"],"scale":1,"x":0.2,"y":0.5,"text":""},
          {"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_ALT","KEY_CTRL","NONE","NONE"],"scale":1,"x":0.8,"y":0.5,"text":""}]}"""
        val (layout, bindings) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 1920, 1080)!!
        val actions = layout.elements.map { bindings.elements.getValue(it.id) }
        assertEquals(listOf(InputAction.Keys(listOf(29, 46)), InputAction.Keys(listOf(42)), InputAction.Keys(listOf(56, 29))), actions)
        assertEquals("Ctrl l+C", layout.elements[0].name)
    }

    @Test fun keyOnlyFilesLikeDroidDecksOwnExportsKeepTheirImporter() {
        assertTrue(WinlatorLayouts.needsConversion(profile))
        val keysOnly = """{"id":0,"name":"Mine","cursorSpeed":1.5,"elements":[
          {"type":"BUTTON","shape":"CIRCLE","customColor":0,"bindings":["KEY_SPACE"],"scale":1,"x":0.5,"y":0.5,"swipeable":false},
          {"type":"D_PAD","shape":"CIRCLE","bindings":["KEY_W","KEY_D","KEY_S","KEY_A"],"scale":1,"x":0.2,"y":0.5}]}"""
        assertFalse(WinlatorLayouts.needsConversion(keysOnly))
        assertTrue(WinlatorLayouts.needsConversion("""{"cursorSpeed":1,"elements":[{"type":"TRACKPAD","bindings":["MOUSE_MOVE_UP"]}]}"""))
        val aliases = """{"cursorSpeed":1,"elements":[{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_SHIFT","NONE"],"scale":1,"x":0.5,"y":0.5}]}"""
        assertTrue(WinlatorLayouts.needsConversion(aliases))
        val (layout, bindings) = WinlatorLayouts.import(aliases, "x", InputLayoutScreen.MAIN, 1920, 1080)!!
        assertEquals(InputAction.Keys(listOf(42)), bindings.elements[layout.elements.single().id])
    }

    @Test fun droidDecksOwnExportStaysOnItsOwnImporter() {
        val element = InputSurfaceElement(InputControl.A, .4f, .4f, .1f, .1f, "jump", InputElementKind.BUTTON, "Jump", buttonShape = InputButtonShape.CIRCLE)
        val layout = SavedInputLayout("l", "Mine", listOf(element), screen = InputLayoutScreen.MAIN, aspect = 1000f / 600f)
        val preset = SavedInputBindings("b", "Mine", false, "l", elements = mapOf("jump" to InputAction.Keys(listOf(57))))
        val exported = InputLayoutFile.export(layout, preset, 1000, 600)!!
        assertFalse(WinlatorLayouts.needsConversion(exported))
        val (back, actions) = InputLayoutFile.import(context, exported, "Mine", InputLayoutScreen.MAIN, InputSurfaceStyle(), 1000, 600, 1f)!!
        val imported = back.elements.single()
        assertEquals(InputAction.Keys(listOf(57)), actions.elements[imported.id])
    }

    @Test fun aRangeKeepsEveryKeySeparateAndOnScreenAtAnyScaleOrPlace() {
        for ((scale, y, orientation, range) in listOf(
            listOf(1, .95, 0, "FROM_F1_TO_F12"), listOf(.5, .5, 0, "FROM_F1_TO_F12"), listOf(5, .5, 0, "FROM_F1_TO_F12"),
            listOf(5, .9, 1, "FROM_A_TO_Z"), listOf(.3, .02, 1, "FROM_0_TO_9"))) {
            val raw = """{"cursorSpeed":1,"elements":[{"type":"RANGE_BUTTON","shape":"CIRCLE","bindings":["NONE","NONE","NONE","NONE"],
                "scale":$scale,"x":0.98,"y":$y,"orientation":$orientation,"range":"$range"}]}"""
            val (layout, _) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 2400, 1080)!!
            val case = "$scale $y $orientation $range"
            assertEquals(case, if (range == "FROM_A_TO_Z") 26 else if (range == "FROM_0_TO_9") 10 else 12, layout.elements.size)
            assertTrue(case, layout.elements.all { it.x >= 0f && it.y >= 0f && it.x + it.width <= 1.0001f && it.y + it.height <= 1.0001f })
            for (a in layout.elements) for (b in layout.elements) if (a !== b) {
                val overlap = a.x < b.x + b.width - 1e-4f && b.x < a.x + a.width - 1e-4f && a.y < b.y + b.height - 1e-4f && b.y < a.y + a.height - 1e-4f
                assertFalse("$case: ${a.name} overlaps ${b.name}", overlap)
            }
        }
    }

    @Test fun aFileNeedingMoreThan64ControlsFailsInsteadOfDroppingSome() {
        val buttons = (0 until 60).joinToString(",") { """{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":0.5,"x":0.5,"y":0.5}""" }
        val raw = """{"cursorSpeed":1,"elements":[$buttons,{"type":"RANGE_BUTTON","bindings":["NONE","NONE","NONE","NONE"],"scale":1,"x":0.5,"y":0.1,"range":"FROM_F1_TO_F12"}]}"""
        assertNull(WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 1920, 1080))
    }

    @Test fun keyOnlyFilesOver64ControlsKeepTheFirst64UsableControls() {
        val buttons = (0 until 65).joinToString(",") { """{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":0.5,"x":0.5,"y":0.5}""" }
        val raw = """{"cursorSpeed":1,"elements":[$buttons]}"""
        assertFalse(WinlatorLayouts.needsConversion(raw))
        assertEquals(64, InputLayoutFile.import(context, raw, "x", InputLayoutScreen.MAIN,
            InputSurfaceStyle(), 1920, 1080, 2f)!!.first.elements.size)
    }

    @Test fun controlsAfterManyEmptyEntriesStillCount() {
        val empty = (0 until 127).joinToString(",") { """{"type":"BUTTON","bindings":["NONE"],"x":0.5,"y":0.5}""" }
        val bound = (0 until 64).joinToString(",") { """{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_B"],"scale":0.5,"x":0.5,"y":0.5}""" }
        val raw = """{"cursorSpeed":1,"elements":[{"type":"BUTTON","bindings":["KEY_A"],"x":0.5,"y":0.5},$empty,$bound]}"""
        assertNull(WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 1920, 1080))
        val fits = """{"cursorSpeed":1,"elements":[$empty,{"type":"BUTTON","bindings":["KEY_A"],"x":0.5,"y":0.5}]}"""
        assertEquals(1, WinlatorLayouts.import(fits, "x", InputLayoutScreen.MAIN, 1920, 1080)!!.first.elements.size)
    }

    @Test fun aRangeAfter128EntriesIsNotDroppedSilently() {
        val bound = (0 until 64).joinToString(",") { """{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":0.5,"x":0.5,"y":0.5}""" }
        val empty = (0 until 64).joinToString(",") { """{"type":"BUTTON","bindings":["NONE"],"x":0.5,"y":0.5}""" }
        val range = """{"type":"RANGE_BUTTON","bindings":["NONE","NONE","NONE","NONE"],"scale":1,"x":0.5,"y":0.1,"range":"FROM_F1_TO_F12"}"""
        assertNull(WinlatorLayouts.import("""{"cursorSpeed":1,"elements":[$bound,$empty,$range]}""", "x", InputLayoutScreen.MAIN, 1920, 1080))
        val fewer = (0 until 40).joinToString(",") { """{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":0.5,"x":0.5,"y":0.5}""" }
        val (layout, _) = WinlatorLayouts.import("""{"cursorSpeed":1,"elements":[$fewer,$empty,$range]}""", "x", InputLayoutScreen.MAIN, 1920, 1080)!!
        assertEquals(52, layout.elements.size)
    }

    @Test fun aFileWithoutCursorSpeedOver64ControlsAlsoKeepsTheFirst64() {
        val buttons = (0 until 65).joinToString(",") { """{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":0.5,"x":0.5,"y":0.5}""" }
        val raw = """{"name":"Many","elements":[$buttons]}"""
        assertFalse(WinlatorLayouts.isIcp(raw))
        assertEquals(64, InputLayoutFile.import(context, raw, "Many", InputLayoutScreen.MAIN, InputSurfaceStyle(), 1920, 1080, 2f)!!.first.elements.size)
        val sixtyFour = """{"name":"Fits","elements":[${(0 until 64).joinToString(",") { """{"type":"BUTTON","bindings":["KEY_A"],"x":0.5,"y":0.5}""" }}]}"""
        assertEquals(64, InputLayoutFile.import(context, sixtyFour, "Fits", InputLayoutScreen.MAIN, InputSurfaceStyle(), 1920, 1080, 2f)!!.first.elements.size)
    }

    @Test fun aKeyboardTrackpadKeepsItsKeys() {
        val raw = """{"cursorSpeed":1,"elements":[{"type":"TRACKPAD","shape":"CIRCLE","bindings":["KEY_W","KEY_D","KEY_S","KEY_A"],"scale":1,"x":0.5,"y":0.5}]}"""
        val (layout, bindings) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 1920, 1080)!!
        assertEquals(InputAction.Directions(17, 32, 31, 30), bindings.elements[layout.elements.single().id])
    }

    @Test fun tinyControlsKeepTheirProportionsAtTheMinimumSize() {
        val raw = """{"cursorSpeed":1,"elements":[{"type":"BUTTON","shape":"CIRCLE","bindings":["KEY_A"],"scale":0.02,"x":0.5,"y":0.5},{"type":"BUTTON","shape":"RECT","aspect":100,"bindings":["KEY_A"],"scale":0.01,"x":0.5,"y":0.5}]}"""
        val (layout, _) = WinlatorLayouts.import(raw, "x", InputLayoutScreen.MAIN, 2400, 1080)!!
        val (circle, bar) = layout.elements
        assertEquals(circle.width * 2400, circle.height * 1080, 0.01f)
        assertTrue(circle.width >= .002f && circle.height >= .002f)
        assertEquals(100f, bar.width * 2400 / (bar.height * 1080), 0.5f)
    }

    @Test fun rejectsAFileWithNothingToPlace() {
        assertNull(WinlatorLayouts.import("""{"cursorSpeed":1,"elements":[]}""", "x", InputLayoutScreen.MAIN, 100, 100))
    }
}
