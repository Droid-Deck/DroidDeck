package com.droiddeck.launcher.frontend

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamInputOverrideTest {
    private fun configset(vararg entries: Pair<String, String>) =
        "\"controller_config\"\n{\n" + entries.joinToString("") { (app, line) ->
            "\t\"$app\"\n\t{\n\t\t$line\n\t}\n"
        } + "}\n"

    @Test fun removesEmptyTemplateOverrideForApp() {
        val text = configset("1942280" to "\"template\"\t\t\"empty.vdf\"", "413150" to "\"template\"\t\t\"controller_xbox360_gamepad_joystick.vdf\"")
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertFalse(out.contains("\"1942280\""))
        assertTrue(out.contains("\"413150\""))
    }

    @Test fun removesGenericEmptyTemplateOverride() {
        val text = configset("1942280" to "\"template\"\t\t\"controller_generic_empty.vdf\"")
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertFalse(out.contains("\"1942280\""))
    }

    @Test fun keepsRealTemplateOverride() {
        val text = configset("1942280" to "\"template\"\t\t\"controller_xbox360_gamepad_joystick.vdf\"")
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun keepsAutosaveEntry() {
        val text = configset("1942280" to "\"autosave\"\t\t\"1\"")
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun keepsWorkshopEntry() {
        val text = configset("1942280" to "\"workshop\"\t\t\"1764689049\"")
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun doesNotTouchOtherApps() {
        val text = configset("999" to "\"template\"\t\t\"empty.vdf\"")
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun recognizesGamepadConfigSets() {
        assertTrue(SteamInputOverride.isGamepadConfigSetName("configset_controller_xbox360.vdf"))
        assertTrue(SteamInputOverride.isGamepadConfigSetName("configset_controller_generic.vdf"))
        assertFalse(SteamInputOverride.isGamepadConfigSetName("configset_controller_mobile_touch.vdf"))
        assertFalse(SteamInputOverride.isGamepadConfigSetName("configset_MT-DROIDDECK0001.vdf"))
    }
}
