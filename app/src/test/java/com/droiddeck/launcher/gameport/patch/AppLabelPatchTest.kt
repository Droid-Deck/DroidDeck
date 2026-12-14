// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/test/kotlin/app/gameport/core/patch/AppLabelPatchTest.kt
package com.droiddeck.launcher.gameport.patch

import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.elem
import com.droiddeck.launcher.gameport.patch.json.elemEach
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.patches.AppLabelPatch
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppLabelPatchTest {
    private val attrLabel = 16842753

    private fun label(value: String) = ManifestAttr("label", attrLabel, "STRING", value)

    private fun manifest(applicationLabel: String?, vararg nodes: JSONObject): JSONObject {
        val attributes = listOfNotNull(applicationLabel?.let(::label)).toTypedArray()
        return JSONObject().put("node_type", "element").put("name", "manifest").put(
            "nodes",
            JSONArray().put(element("application", *attributes, children = nodes.toList())),
        ).let { JSONObject().put("nodes", JSONArray().put(it)) }
    }

    private fun application(root: JSONObject): JSONObject =
        root.elem<JSONArray>("nodes").elemEach<JSONObject> { named("manifest") }.single()
            .elem<JSONArray>("nodes").elemEach<JSONObject> { named("application") }.single()

    private fun labelOf(node: JSONObject): String? =
        node.elem<JSONArray>("attributes").elemEach<JSONObject> { named("label") }.firstOrNull()?.opt("data")?.toString()

    private fun children(root: JSONObject, name: String): List<JSONObject> =
        application(root).elem<JSONArray>("nodes").elemEach<JSONObject> { named(name) }.reversed()

    @Test
    fun `the game gets its Steam name on the application`() {
        val root = manifest("Ancient_Dungeon")
        AppLabelPatch.patchManifest(root, "Ancient Dungeon VR")
        assertEquals("Ancient Dungeon VR", labelOf(application(root)))
    }

    @Test
    fun `an activity or an alias with a label of its own takes the application's`() {
        val root = manifest(
            "Technical",
            element("activity", ManifestAttr("name", ATTR_NAME, "STRING", "com.example.Main"), label("Technical Activity")),
            element("activity-alias", ManifestAttr("name", ATTR_NAME, "STRING", "com.example.Alias"), label("Technical Alias")),
        )
        AppLabelPatch.patchManifest(root, "Steam Name")
        assertNull(labelOf(children(root, "activity").single()))
        assertNull(labelOf(children(root, "activity-alias").single()))
        assertEquals("Steam Name", labelOf(application(root)))
    }

    @Test
    fun `what else an activity says is kept`() {
        val root = manifest(null, element("activity", ManifestAttr("name", ATTR_NAME, "STRING", "com.example.Main"), label("Technical")))
        AppLabelPatch.patchManifest(root, "Steam Name")
        val activity = children(root, "activity").single()
        assertEquals("com.example.Main", activity.elem<JSONArray>("attributes").elemEach<JSONObject> { named("name") }.single().opt("data"))
    }

    @Test
    fun `patching again leaves one label`() {
        val root = manifest("Technical", element("activity", label("Technical")))
        AppLabelPatch.patchManifest(root, "Steam Name")
        AppLabelPatch.patchManifest(root, "Steam Name")
        assertEquals(1, application(root).elem<JSONArray>("attributes").elemEach<JSONObject> { named("label") }.size)
    }

    private fun context(disguise: Boolean, family: String?) =
        PatchContext(steamAppId = 1, steamId = 2, personaName = "test", deviceFamily = family, storeDisguise = disguise, owner = "com.droiddeck.launcher")

    @Test
    fun `the disguise adds GamePort to the label, on a Pico and a Quest only`() {
        assertEquals("Ancient Dungeon VR · GamePort", AppLabelPatch.displayName("Ancient Dungeon VR", context(disguise = true, family = "pico")))
        // The flag off (the default everywhere but the debug receiver): the plain Steam name.
        assertEquals("Ancient Dungeon VR", AppLabelPatch.displayName("Ancient Dungeon VR", context(disguise = false, family = "pico")))
        // A Quest blocks games the same way from a version of its system on: the installer asks for the disguise there, and the name takes it.
        assertEquals("Ancient Dungeon VR · GamePort", AppLabelPatch.displayName("Ancient Dungeon VR", context(disguise = true, family = "meta")))
        // Another headset, or none: the plain name.
        assertEquals("Ancient Dungeon VR", AppLabelPatch.displayName("Ancient Dungeon VR", context(disguise = true, family = "openxr")))
    }

    @Test
    fun `the disguise builds from the Steam name, so patching again never stacks the suffix`() {
        val disguised = context(disguise = true, family = "pico")
        val once = AppLabelPatch.displayName("Steam Name", disguised)
        // A repatch starts from the clean Steam name again, not from the label already in the APK.
        val twice = AppLabelPatch.displayName("Steam Name", disguised)
        assertEquals("Steam Name · GamePort", once)
        assertEquals(once, twice)
    }
}
