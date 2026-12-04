package com.droiddeck.launcher.input

import android.content.Context
import com.droiddeck.launcher.session.SessionPrefs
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

    @Test fun theOldPerLayoutOpacityFoldsIntoTheGlobalOneOnce() {
        val base = library()
        val main = base.activeLayout(false, InputRole.PRIMARY)!!
        val faded = base.copy(layouts = base.layouts.map { if (it.id == main.id) it.copy(style = it.style.copy(opacity = 50)) else it })
        ControllerPrefs.setOnScreenOpacity(context, 80)
        val folded = InputLibraries.singleOpacity(context, faded)
        assertTrue(folded.layouts.all { it.style.opacity == 100 })
        assertEquals(40, ControllerPrefs.onScreenOpacity(context))
        InputLibraries.singleOpacity(context, faded)
        assertEquals(40, ControllerPrefs.onScreenOpacity(context))
    }

    @Test fun steamTouchIsOptIn() {
        assertEquals(SessionPrefs.OSC_AUTO, SessionPrefs.oscMode(context, steamSession = true))
        assertEquals(SessionPrefs.OSC_AUTO, SessionPrefs.oscMode(context, steamSession = false))
        SessionPrefs.setOscMode(context, SessionPrefs.OSC_STEAM_TOUCH)
        assertEquals(SessionPrefs.OSC_STEAM_TOUCH, SessionPrefs.oscMode(context, steamSession = true))
    }
}
