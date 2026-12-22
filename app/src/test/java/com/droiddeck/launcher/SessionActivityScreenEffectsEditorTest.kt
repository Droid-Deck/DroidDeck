package com.droiddeck.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A game entry in the effects editor can stand for the running session's profile (an added game's other id), so what
 * it stands for can change while the editor is open. These check the session activity's source, since the editor is
 * Compose state there: every editor reloads when that profile changes, and an effects edit made on the controls of the
 * profile it stood for before is dropped.
 */
class SessionActivityScreenEffectsEditorTest {
    private val code = File("src/main/java/com/droiddeck/launcher/SessionActivity.kt").readText()

    private fun body(signature: String): String {
        val start = code.indexOf(signature)
        assertTrue("$signature is missing from SessionActivity.kt", start >= 0)
        var depth = 0
        var opened = false
        for (i in code.indexOf('{', start) until code.length) {
            when (code[i]) {
                '{' -> { depth++; opened = true }
                '}' -> if (--depth == 0 && opened) return code.substring(start, i + 1)
            }
        }
        return code.substring(start)
    }

    private fun count(text: String) = Regex(Regex.escape(text)).findAll(code).count()

    @Test fun everyEffectsEditorIsKeyedByTheProfileItsEntryStandsFor() {
        assertTrue(
            "the editor's profile must be resolved the way its saves are",
            Regex("""private fun screenEffectsEditorProfileId\(target: String\?\): String\? =\s*""" +
                """target\?\.let\(::screenEffectsProfileIdForTarget\)""").containsMatchIn(code),
        )
        assertEquals(3, count("val effectsEditorProfileId = screenEffectsEditorProfileId(effectsEditorTarget)"))
        assertEquals(3, count("LaunchedEffect(effectsEditorTarget, effectsEditorProfileId)"))
        assertFalse(
            "no editor may be keyed by the session's profile for Auto alone",
            code.contains("activeEffectsProfileId.takeIf"),
        )
    }

    @Test fun anEffectsEditMadeForTheProfileAnEntryStoodForBeforeIsDropped() {
        val edit = body("private fun editEffects(")
        val guard = edit.indexOf(
            "effectsEditorTarget != null &&\n" +
                "                screenEffectsProfileIdForTarget(editorTarget) != effectsEditorProfileId"
        )
        assertTrue("an entry's effects edit must check the profile its editor was made for", guard >= 0)
        val reload = edit.indexOf("syncScreenEffectsTarget(editorTarget)", guard)
        val save = edit.indexOf("SessionPrefs.setScreenEffects(this@SessionActivity, profileId, e)")
        assertTrue("a stale entry edit reloads the controls", reload > guard)
        assertTrue("and is checked before the entry's save", save > reload)
    }

    @Test fun theMenuNamesAKeptSelectionByTheEntryItIsListedUnder() {
        val menu = body("private fun SessionMenu(")
        assertTrue(
            "the menu's options are read once",
            menu.contains("val effectsTargets = screenEffectsTargetOptions()") &&
                menu.contains("screenEffectsTargets = effectsTargets,"),
        )
        assertTrue(
            "the menu's selection is the listed entry for the kept target",
            Regex("""screenEffectsTarget = SessionPrefs\.listedScreenEffectsTarget\(\s*screenEffectsTarget,\s*""" +
                """effectsTargets\.map \{ it\.first \}\),""").containsMatchIn(menu),
        )
        assertFalse("not the raw target", menu.contains("screenEffectsTarget = screenEffectsTarget,"))
        // What the controls edit, delete and apply live still follows the kept target itself.
        assertTrue(menu.contains("screenEffectsProfileIdForTarget(screenEffectsTarget)"))
        assertTrue(menu.contains("screenEffectsUpscalerTargetAppliesToLiveOutput(screenEffectsTarget)"))
        assertTrue(menu.contains("screenEffectsTargetAppliesToLiveOutput(screenEffectsTarget)"))
    }
}
