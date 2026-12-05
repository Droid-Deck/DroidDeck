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
}
