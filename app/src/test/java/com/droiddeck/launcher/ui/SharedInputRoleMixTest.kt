package com.droiddeck.launcher.ui

import android.content.Context
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.InputStockLayouts
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SharedInputRoleMixTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun rolePickerOffersOnlyBindingsAcceptedByTheLibrary() {
        val library = InputLibraries.read(context)
        for (role in InputRole.entries) {
            val offered = quickRoleChoices(library, role).map { it.first }.toSet()
            assertTrue(offered.isNotEmpty())
            assertEquals(library.bindings.filter { binding ->
                runCatching { library.selectPart(false, role, binding.id).validate() }.isSuccess
            }.map { it.id }.toSet(), offered)
        }
    }

    @Test fun sharedMixAndSaveLeavePinnedGameAndOtherRolesAlone() {
        val original = InputLibraries.read(context).withGameProfile("pinned", "Pinned", "game")
        val trackpad = quickRoleChoices(original, InputRole.SECONDARY).single { it.first == InputStockLayouts.TRACKPAD }.first
        val mixed = original.selectPart(false, InputRole.SECONDARY, trackpad).validate()
        assertEquals(trackpad, mixed.activePart(false, InputRole.SECONDARY, "follows-default").bindings)
        for (role in InputRole.entries) {
            assertEquals(original.activePart(false, role, "pinned"), mixed.activePart(false, role, "pinned"))
            if (role != InputRole.SECONDARY) assertEquals(original.activePart(false, role), mixed.activePart(false, role))
        }
        val saved = mixed.saveSelection(false, "Combined controls", "combined-controls").validate()
        assertEquals(original.games, saved.games)
        assertEquals(original.selection(true), saved.selection(true))
        assertTrue(saved.selection(false).parts.isEmpty())
        for (role in InputRole.entries) {
            assertEquals(original.activePart(false, role, "pinned"), saved.activePart(false, role, "pinned"))
            val before = mixed.preset(mixed.activePart(false, role).bindings)
            val after = saved.preset(saved.activePart(false, role, "follows-default").bindings)
            assertEquals(before.elements, after.elements)
            assertEquals(before.clicks, after.clicks)
        }
        assertEquals(saved, InputLibraries.decode(InputLibraries.encode(saved)))
    }

    @Test fun mixedStatusIdNeverShadowsARealProfile() {
        val library = InputLibraries.read(context).duplicateProfile("game", "Mixed import", "mixed")
        assertNotEquals("mixed", quickMixedChoiceId(library))
        assertFalse(library.profiles.any { it.id == quickMixedChoiceId(library) })
    }
    @Test fun gameOwnedPartsCannotBecomeSharedChoices() {
        val library = InputLibraries.read(context)
            .withGamePart(false, "game:private", "Private", InputRole.PHYSICAL, bindingsId = "private-physical")
        assertFalse(quickRoleChoices(library, InputRole.PHYSICAL).any { it.first == "private-physical" })
        assertTrue(runCatching { library.selectPart(false, InputRole.PHYSICAL, "private-physical") }.isFailure)
        assertTrue(runCatching { library.chooseBindings("game", InputRole.PHYSICAL, "private-physical") }.isFailure)
    }
}
