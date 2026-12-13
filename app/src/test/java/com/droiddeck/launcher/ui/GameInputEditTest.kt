package com.droiddeck.launcher.ui

import com.droiddeck.launcher.input.InputAction
import com.droiddeck.launcher.input.InputControl
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GameInputEditTest {
    @Test
    fun readingInheritedControlsDoesNotWriteAGameOverride() {
        val library = InputLibraries.read(RuntimeEnvironment.getApplication())
        val editor = GameInputEdit(false, "game:preview", "Preview", InputRole.PRIMARY)

        assertEquals(library.activePart(false, InputRole.PRIMARY), editor.part(library))
        assertFalse(library.games.containsKey("game:preview"))
        assertFalse(InputLibraries.read(RuntimeEnvironment.getApplication()).games.containsKey("game:preview"))
    }

    @Test
    fun firstRealEditForksOnlyItsGameAndRole() {
        val library = InputLibraries.read(RuntimeEnvironment.getApplication())
        val editor = GameInputEdit(false, "game:edit", "Edit", InputRole.PHYSICAL)
        val original = library.activePart(false, InputRole.PHYSICAL)
        val updated = editor.apply(library) { editable, part ->
            val preset = editable.preset(part.bindings)
            editable.withPreset(preset.copy(controls = preset.controls + (InputControl.A to InputAction.Native(InputControl.B))))
        }

        val gamePart = editor.part(updated)
        assertNotEquals(original.bindings, gamePart.bindings)
        assertEquals(InputAction.Native(InputControl.B), updated.preset(gamePart.bindings).controls[InputControl.A])
        assertEquals(original, updated.activePart(false, InputRole.PHYSICAL, "game:other"))
        assertEquals(library.activePart(false, InputRole.PRIMARY), updated.activePart(false, InputRole.PRIMARY, "game:edit"))
        assertEquals(library.preset(original.bindings), updated.preset(original.bindings))
    }
    @Test
    fun resettingToSharedMixDropsOnlyTheRedundantGameCopy() {
        val library = InputLibraries.read(RuntimeEnvironment.getApplication())
        val editor = GameInputEdit(false, "game:mixed", "Mixed", InputRole.PHYSICAL)
        val stock = library.preset(library.activePart(false, InputRole.PHYSICAL).bindings)
        val sharedAction = InputAction.Keys(listOf(18))
        val mixedPreset = stock.copy(id = "mixed-physical", name = "Mixed physical",
            controls = stock.controls + (InputControl.A to sharedAction))
        val mixed = library.withPreset(mixedPreset).selectPart(false, InputRole.PHYSICAL, mixedPreset.id)
        assertEquals(mixedPreset.id, editor.inheritedPart(mixed).bindings)

        val other = InputAction.Native(InputControl.X)
        val custom = editor.setPhysicalAction(mixed, InputControl.A, other).validate()
        assertEquals(mixedPreset.id, editor.inheritedPart(custom).bindings)
        val reset = editor.setPhysicalAction(custom, InputControl.A, sharedAction).validate()
        assertEquals(mixed, reset)
        assertEquals(mixed, editor.setPhysicalAction(mixed, InputControl.A, sharedAction))

        val more = editor.setPhysicalAction(custom, InputControl.B, other)
        val partial = editor.setPhysicalAction(more, InputControl.A, sharedAction).validate()
        assertEquals(other, partial.preset(editor.part(partial).bindings).controls[InputControl.B])
    }

}
