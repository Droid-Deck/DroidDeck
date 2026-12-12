package com.droiddeck.launcher.input

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.ui.InputSurfaceView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class InputLibraryGamesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        for (name in listOf("input-profiles", "input-surfaces", "controller", "session")) context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun library() = InputLibraries.read(context)

    @Test fun aGamesDeadZoneIsSavedAndClearedOnItsOwn() {
        InputLibraries.update(context) { it.withGameDeadZone("620", "Portal 2", 5) }
        assertEquals(5, library().games.getValue("620").deadZone)
        assertNull(library().games["413150"])

        InputLibraries.update(context) { it.withGamePart(false, "620", "Portal 2", InputRole.PHYSICAL).resetGame("620", InputRole.PHYSICAL) }
        assertEquals(5, library().games.getValue("620").deadZone)

        InputLibraries.update(context) { it.withGameDeadZone("620", "Portal 2", null) }
        assertNull(library().games["620"])
    }

    @Test fun clearingAGameDropsItsDeadZone() {
        InputLibraries.update(context) { it.withGameDeadZone("620", "Portal 2", 20).resetGame("620") }
        assertNull(library().games["620"])
    }

    @Test fun aGameCopyChangesOnlyThatGame() {
        val base = library()
        val forked = base.withGamePart(false, "620", "Portal 2", InputRole.PHYSICAL)
        val part = forked.activePart(false, InputRole.PHYSICAL, "620")
        assertNotEquals(base.activePart(false, InputRole.PHYSICAL).bindings, part.bindings)
        assertEquals(0, forked.gameChanges(false, "620"))

        val changed = forked.withPreset(forked.preset(part.bindings).let { it.copy(controls = it.controls + (InputControl.A to InputAction.Keys(listOf(18)))) })
        assertEquals(InputAction.Keys(listOf(18)), changed.compileActive(false, game = "620").action(InputRole.PHYSICAL, InputControl.A))
        assertEquals(InputAction.Native(), changed.compileActive(false).action(InputRole.PHYSICAL, InputControl.A))
        assertEquals(InputAction.Native(), changed.compileActive(false, game = "413150").action(InputRole.PHYSICAL, InputControl.A))
        assertEquals(1, changed.gameChanges(false, "620"))
        assertEquals(1, changed.gameChanges(false, "620", InputRole.PHYSICAL))
        assertEquals(0, changed.gameChanges(false, "620", InputRole.PRIMARY))
        changed.validate()
        assertEquals(changed, InputLibraries.decode(InputLibraries.encode(changed)))

        val reset = changed.resetGame("620")
        assertTrue(reset.games.isEmpty())
        assertEquals(base.bindings.map { it.id }.toSet(), reset.bindings.map { it.id }.toSet())
    }

    @Test fun aGameCopyOfTheMainScreenLayoutKeepsItsGamepadOrigin() {
        val base = library()
        val layout = base.activeLayout(false, InputRole.PRIMARY)!!
        val forked = base.withGamePart(false, "620", "Portal 2", InputRole.PRIMARY)
        val copy = forked.activeLayout(false, InputRole.PRIMARY, "620")!!
        if (layout.editable) {
            assertNotEquals(layout.id, copy.id)
            assertEquals(layout.origin ?: layout.id, copy.origin)
            assertEquals(layout.elements, copy.elements)
            val moved = forked.withLayout(copy.copy(elements = copy.elements.map { it.copy(x = (it.x + .01f).coerceAtMost(.9f)) }))
            assertTrue(moved.gameChanges(false, "620") > 0)
            assertEquals(layout, moved.activeLayout(false, InputRole.PRIMARY))
            val back = moved.resetGame("620", InputRole.PRIMARY)
            assertEquals(base.layouts.map { it.id }.toSet(), back.layouts.map { it.id }.toSet())
        } else assertEquals(layout.id, copy.id)
        forked.validate()
    }

    @Test fun aGameCanPinAProfileUntilTheProfileIsDeleted() {
        val base = library().duplicateProfile(InputProfile.GAME, "Racing", "racing")
        val pinned = base.withGameProfile("1293830", "Forza Horizon 4", "racing")
        assertEquals("racing", pinned.activeId(false, "1293830"))
        assertEquals(InputProfile.GAME, pinned.activeId(false))
        assertEquals(pinned.profile("racing").binding(InputRole.PHYSICAL), pinned.activePart(false, InputRole.PHYSICAL, "1293830").bindings)
        pinned.validate()
        assertEquals(pinned, InputLibraries.decode(InputLibraries.encode(pinned)))

        val gone = pinned.removeProfile("racing")
        assertFalse(gone.games.containsKey("1293830"))
        assertEquals(InputProfile.GAME, gone.activeId(false, "1293830"))
        assertTrue(pinned.withGameProfile("1293830", "Forza Horizon 4", null).games.isEmpty())
    }

    @Test fun aGamesOwnPartWinsOverItsPinnedProfile() {
        val base = library().duplicateProfile(InputProfile.GAME, "Racing", "racing")
        val both = base.withGameProfile("620", "Portal 2", "racing").withGamePart(false, "620", "Portal 2", InputRole.PHYSICAL)
        val own = both.games.getValue("620").parts.getValue(InputRole.PHYSICAL)
        assertEquals(own, both.activePart(false, InputRole.PHYSICAL, "620"))
        assertEquals(both.profile("racing").parts.getValue(InputRole.PRIMARY), both.activePart(false, InputRole.PRIMARY, "620"))
        val cleared = both.resetGame("620", InputRole.PHYSICAL)
        assertEquals("racing", cleared.games.getValue("620").profile)
        assertTrue(cleared.games.getValue("620").parts.isEmpty())
    }

    @Test fun changesAreCountedAgainstTheGamesPinnedProfile() {
        val base = library().duplicateProfile(InputProfile.GAME, "Racing", "racing")
        val racing = base.profile("racing").binding(InputRole.PHYSICAL)
        val pinned = base.withPreset(base.preset(racing).let { it.copy(controls = it.controls + (InputControl.A to InputAction.Keys(listOf(18)))) })
            .withGameProfile("620", "Portal 2", "racing")
        val forked = pinned.withGamePart(false, "620", "Portal 2", InputRole.PHYSICAL)
        assertEquals(0, forked.gameChanges(false, "620"))
        val own = forked.activePart(false, InputRole.PHYSICAL, "620").bindings
        val native = forked.withPreset(forked.preset(own).let { it.copy(controls = it.controls + (InputControl.A to InputAction.Native())) })
        assertEquals(1, native.gameChanges(false, "620"))
    }

    @Test fun hidingAQuickButtonInAGamesLayoutCountsAsAChange() {
        val forked = library().withGamePart(false, "620", "Portal 2", InputRole.PRIMARY)
        val layout = forked.activeLayout(false, InputRole.PRIMARY, "620")!!
        if (!layout.editable) return
        val hidden = forked.withLayout(layout.withQuickButton(InputCommand.KEYBOARD, false))
        assertEquals(1, hidden.gameChanges(false, "620", InputRole.PRIMARY))
    }

    @Test fun scaleAndOtherOrientationEditsInAGamesLayoutCount() {
        val forked = library().withGamePart(false, "620", "Portal 2", InputRole.PRIMARY)
        val layout = forked.activeLayout(false, InputRole.PRIMARY, "620")!!
        if (!layout.editable) return
        assertEquals(1, forked.withLayout(layout.copy(scale = layout.scale * 1.1f)).gameChanges(false, "620", InputRole.PRIMARY))
        val rotated = layout.copy(rotated = layout.elements.take(1), rotatedAspect = .5f)
        assertEquals(1, forked.withLayout(rotated).gameChanges(false, "620", InputRole.PRIMARY))
    }

    @Test fun aGamesCopiesCantBeDeletedFromUnderIt() {
        val forked = library().withGamePart(false, "620", "Portal 2", InputRole.PHYSICAL)
        val id = forked.activePart(false, InputRole.PHYSICAL, "620").bindings
        assertTrue(forked.selectedBindings(id))
        assertTrue(runCatching { forked.removeBindings(id) }.isFailure)
    }

    @Test fun v14PreservesCustomPortraitAndBottomScreenOpacitySeparatelyFromGlobalOpacity() {
        val button = InputSurfaceElement(InputControl.A, .1f, .1f, .2f, .2f, opacity = .5f)
        val portrait = SavedInputLayout("portrait", "Portrait custom", listOf(button), screen = InputLayoutScreen.MAIN,
            style = InputSurfaceStyle(opacity = 50), rotated = listOf(button.copy(y = .6f)), rotatedAspect = .6f)
        val bottom = SavedInputLayout("bottom", "Bottom custom", listOf(button), screen = InputLayoutScreen.SECONDARY,
            style = InputSurfaceStyle(opacity = 75))
        val customized = library().withLayout(portrait).withLayout(bottom)
            .chooseLayout(InputProfile.GAME, InputRole.PRIMARY, portrait.id)
            .chooseLayout(InputProfile.GAME, InputRole.SECONDARY, bottom.id)
        val old = JSONObject(InputLibraries.encode(customized)).apply { put("version", 14); remove("games") }
        val prefs = context.getSharedPreferences("input-profiles", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("library", old.toString()).commit())
        ControllerPrefs.setOnScreenOpacity(context, 80)

        val migrated = library()
        assertEquals(portrait, migrated.activeLayout(false, InputRole.PRIMARY))
        assertEquals(bottom, migrated.activeLayout(false, InputRole.SECONDARY))
        assertEquals(80, ControllerPrefs.onScreenOpacity(context))
        assertEquals(18, JSONObject(prefs.getString("library", null)!!).getInt("version"))

        ControllerPrefs.setOnScreenOpacity(context, 25)
        assertEquals(portrait, library().activeLayout(false, InputRole.PRIMARY))
        assertEquals(bottom, library().activeLayout(false, InputRole.SECONDARY))
        assertEquals(25, ControllerPrefs.onScreenOpacity(context))
    }

    @Test fun aGameOwnedLayoutKeepsInheritedOpacityButStaysOutOfSharedChoices() {
        val shared = SavedInputLayout("shared_custom", "Shared custom", style = InputSurfaceStyle(opacity = 50))
        val base = library().withLayout(shared).chooseLayout(InputProfile.GAME, InputRole.PRIMARY, shared.id)
        val forked = base.withGamePart(false, "620", "Portal 2", InputRole.PRIMARY)
        val own = forked.activeLayout(false, InputRole.PRIMARY, "620")!!
        assertEquals(50, own.style.opacity)
        assertNotEquals(shared.id, own.id)
        assertFalse(forked.sharedLayouts(InputRole.PRIMARY).any { it.id == own.id })
        assertTrue(forked.sharedLayouts(InputRole.PRIMARY).any { it.id == shared.id })
        assertTrue(runCatching { forked.useLayout(InputProfile.GAME, InputRole.PRIMARY, own.id, shared = true) }.isFailure)
        assertTrue(runCatching { forked.chooseLayout(InputProfile.GAME, InputRole.PRIMARY, own.id) }.isFailure)
        val changed = forked.withLayout(own.copy(style = own.style.copy(opacity = 65)))
        InputLibraries.update(context) { changed }

        assertEquals(65, library().activeLayout(false, InputRole.PRIMARY, "620")!!.style.opacity)
        assertEquals(50, library().activeLayout(false, InputRole.PRIMARY)!!.style.opacity)
        assertEquals(1, library().gameChanges(false, "620", InputRole.PRIMARY))
    }

    @Test fun renderedControlsMultiplyLayoutAndElementOpacityIndependentlyOfGlobalOpacity() {
        val button = InputSurfaceElement(InputControl.A, .1f, .1f, .2f, .2f, opacity = .5f)
        ControllerPrefs.setOnScreenOpacity(context, 80)
        val content = InputSurfaceView(context, customLayout = listOf(button), surfaceStyle = InputSurfaceStyle(opacity = 75))
        // The live session applies global opacity on the parent; hiding/previewing a layout doesn't change that preference.
        val parent = FrameLayout(context).apply {
            alpha = ControllerPrefs.onScreenOpacity(context) / 100f
            addView(content)
        }
        val rendered = content.findViewWithTag<View>(button)
        assertEquals(.375f, rendered.alpha, .001f)
        assertEquals(.3f, parent.alpha * rendered.alpha, .001f)

        content.updateStyle(InputSurfaceStyle(opacity = 40))
        assertEquals(.2f, rendered.alpha, .001f)
        assertEquals(.16f, parent.alpha * rendered.alpha, .001f)
        assertEquals(80, ControllerPrefs.onScreenOpacity(context))
    }

    @Test fun steamTouchIsOptIn() {
        assertEquals(SessionPrefs.OSC_AUTO, SessionPrefs.oscMode(context, steamSession = true))
        assertEquals(SessionPrefs.OSC_AUTO, SessionPrefs.oscMode(context, steamSession = false))
        SessionPrefs.setOscMode(context, SessionPrefs.OSC_STEAM_TOUCH)
        assertEquals(SessionPrefs.OSC_STEAM_TOUCH, SessionPrefs.oscMode(context, steamSession = true))
    }
}
