package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.input.SteamTouchConfig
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

    @Test fun keepsAutosaveEntryWithEmptyTemplate() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"autosave\" \"1\"\n\t\t\"template\" \"empty.vdf\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun keepsWorkshopEntryWithEmptyTemplate() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"workshop\" \"1764689049\"\n\t\t\"template\" \"empty.vdf\"\n\t}\n}\n"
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

    @Test fun removesOnlyEmptyEntryWithNestedBlocks() {
        val text = "\"controller_config\"\n{\n\t\"1\"\n\t{\n\t\t\"template\" \"empty.vdf\"\n\t\t\"x\"\n\t\t{\n\t\t\t\"a\" \"b\"\n\t\t}\n\t}\n\t\"2\"\n\t{\n\t\t\"template\" \"real.vdf\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1")
        assertFalse(out.contains("\"1\""))
        assertTrue(out.contains("\"2\"") && out.contains("real.vdf"))
        assertEquals(out.count { it == '{' }, out.count { it == '}' })
    }

    @Test fun keepsFollowingEntryWhenEmptyTemplateHasCommentedBrace() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"template\" \"empty.vdf\"\n\t\t// {\n\t}\n\t\"413150\"\n\t{\n\t\t\"template\" \"controller_xbox360_gamepad_joystick.vdf\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertFalse(out.contains("\"1942280\""))
        assertTrue(out.contains("\"413150\""))
        assertTrue(out.contains("controller_xbox360_gamepad_joystick.vdf"))
        assertEquals(out.count { it == '{' }, out.count { it == '}' })
    }

    @Test fun keepsFollowingEntryWhenEmptyTemplateHasQuotedBrace() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"template\" \"empty.vdf\"\n\t\t\"note\" \"{\"\n\t}\n\t\"413150\"\n\t{\n\t\t\"template\" \"controller_xbox360_gamepad_joystick.vdf\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertFalse(out.contains("\"1942280\""))
        assertTrue(out.contains("\"413150\""))
        assertTrue(out.contains("controller_xbox360_gamepad_joystick.vdf"))
        assertEquals(out.count { it == '{' }, out.count { it == '}' })
    }

    @Test fun keepsAutosaveAfterNestedBlock() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"template\" \"empty.vdf\"\n\t\t\"group\"\n\t\t{\n\t\t\t\"id\" \"1\"\n\t\t}\n\t\t\"autosave\" \"1\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun keepsWorkshopAfterNestedBlock() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"template\" \"empty.vdf\"\n\t\t\"group\"\n\t\t{\n\t\t\t\"id\" \"1\"\n\t\t}\n\t\t\"workshop\" \"1764689049\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun keepsAutosaveAfterQuotedBraceValue() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"template\" \"empty.vdf\"\n\t\t\"note\" \"{\"\n\t\t\"autosave\" \"1\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun keepsWorkshopAfterQuotedBraceValue() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"template\" \"empty.vdf\"\n\t\t\"note\" \"}\"\n\t\t\"workshop\" \"1764689049\"\n\t}\n}\n"
        val out = SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280")
        assertEquals(text, out)
    }

    @Test fun conditionalAnnotationDoesNotHideAutosave() {
        val text = "\"controller_config\"\n{\n\t\"1942280\"\n\t{\n\t\t\"template\" \"empty.vdf\" [\$LINUX]\n\t\t\"autosave\" \"1\"\n\t}\n}\n"
        assertEquals(text, SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280"))
    }

    @Test fun unchangedTextIsReturnedSame() {
        val text = configset("1942280" to "\"template\" \"real.vdf\"")
        assertEquals(text, SteamInputOverride.withoutEmptyTemplateEntry(text, "1942280"))
    }

    @Test fun clearsGamepadConfigsetFilesOnly() {
        val d = java.nio.file.Files.createTempDirectory("ovr").toFile()
        val empty = configset("1942280" to "\"template\" \"empty.vdf\"")
        val touch = File(d, SteamTouchConfig.CONFIGSET).apply { writeText(empty) }
        val pad = File(d, "configset_controller_xbox360.vdf").apply { writeText(empty) }
        d.listFiles()?.filter(SteamInputOverride::isGamepadConfigSet)?.forEach {
            it.writeText(SteamInputOverride.withoutEmptyTemplateEntry(it.readText(), "1942280"))
        }
        assertEquals(empty, touch.readText())
        assertFalse(pad.readText().contains("1942280"))
        d.listFiles()?.forEach { it.delete() }
        d.delete()
    }
}
