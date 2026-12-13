// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/test/kotlin/app/gameport/core/patch/AllFilesAccessPatchTest.kt
package com.droiddeck.launcher.gameport.patch

import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ATTR_VALUE
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.elem
import com.droiddeck.launcher.gameport.patch.json.elemEach
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.json.nameAttribute
import com.droiddeck.launcher.gameport.patch.patches.AllFilesAccessPatch
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AllFilesAccessPatchTest {
    private fun permission(name: String) = element("uses-permission", ManifestAttr("name", ATTR_NAME, "STRING", name))

    private fun metaData(name: String, value: String) =
        element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", name), ManifestAttr("value", ATTR_VALUE, "STRING", value))

    private fun manifest(permissions: List<JSONObject>, metas: List<JSONObject>): JSONObject =
        JSONObject().put(
            "nodes",
            JSONArray().put(
                JSONObject().put("node_type", "element").put("name", "manifest").put(
                    "nodes",
                    JSONArray().also { nodes ->
                        permissions.forEach { nodes.put(it) }
                        nodes.put(element("application", children = metas))
                    },
                ),
            ),
        )

    private fun root(manifest: JSONObject) = manifest.elem<JSONArray>("nodes").elemEach<JSONObject> { named("manifest") }.single()

    private fun permissionsOf(manifest: JSONObject): List<String?> =
        root(manifest).elem<JSONArray>("nodes").elemEach<JSONObject> { named("uses-permission") }.map { it.nameAttribute() }

    private fun metaOf(manifest: JSONObject): List<String?> =
        root(manifest).elem<JSONArray>("nodes").elemEach<JSONObject> { named("application") }.single()
            .elem<JSONArray>("nodes").elemEach<JSONObject> { named("meta-data") }.map { it.nameAttribute() }

    private fun context(allFiles: Boolean) = PatchContext(steamAppId = 1, steamId = 2, personaName = "test", allFilesAccess = allFiles, owner = "com.droiddeck.launcher")

    @Test
    fun `it is wanted only when the player chose it for the game`() {
        assertTrue(AllFilesAccessPatch.wanted(context(allFiles = true)))
        assertFalse(AllFilesAccessPatch.wanted(context(allFiles = false)))
        assertFalse(AllFilesAccessPatch.wanted(PatchContext(steamAppId = 1, steamId = 2, personaName = "test", owner = "com.droiddeck.launcher")))
    }

    @Test
    fun `the permission and its mark are added to a game that does not declare it`() {
        val file = manifest(listOf(permission("android.permission.INTERNET")), listOf(metaData("other", "x")))
        AllFilesAccessPatch.patchManifest(file, add = true)
        // The order of the permissions and of the metadata means nothing in a manifest: only what is there counts.
        assertEquals(setOf("android.permission.INTERNET", AllFilesAccessPatch.PERMISSION), permissionsOf(file).toSet())
        assertEquals(setOf("other", AllFilesAccessPatch.MARK), metaOf(file).toSet())
    }

    @Test
    fun `patching again never adds the permission twice`() {
        val file = manifest(listOf(permission("android.permission.INTERNET")), emptyList())
        repeat(3) { AllFilesAccessPatch.patchManifest(file, add = true) }
        assertEquals(1, permissionsOf(file).count { it == AllFilesAccessPatch.PERMISSION })
        assertEquals(1, metaOf(file).count { it == AllFilesAccessPatch.MARK })
    }

    @Test
    fun `a game that declares the permission itself is left as it is, with no mark`() {
        val file = manifest(listOf(permission(AllFilesAccessPatch.PERMISSION)), emptyList())
        AllFilesAccessPatch.patchManifest(file, add = true)
        assertEquals(listOf(AllFilesAccessPatch.PERMISSION), permissionsOf(file))
        assertEquals(emptyList<String?>(), metaOf(file))
    }

    @Test
    fun `turning the choice off takes away what GamePort added`() {
        val file = manifest(listOf(permission("android.permission.INTERNET")), listOf(metaData("other", "x")))
        AllFilesAccessPatch.patchManifest(file, add = true)
        AllFilesAccessPatch.patchManifest(file, add = false)
        assertEquals(listOf("android.permission.INTERNET"), permissionsOf(file))
        assertEquals(listOf("other"), metaOf(file))
    }

    @Test
    fun `turning the choice off never takes away a permission the game came with`() {
        val file = manifest(listOf(permission(AllFilesAccessPatch.PERMISSION)), listOf(metaData("other", "x")))
        AllFilesAccessPatch.patchManifest(file, add = false)
        assertEquals(listOf(AllFilesAccessPatch.PERMISSION), permissionsOf(file))
        assertEquals(listOf("other"), metaOf(file))
    }

    @Test
    fun `a game with nothing added and the choice off is not touched`() {
        val file = manifest(listOf(permission("android.permission.INTERNET")), emptyList())
        AllFilesAccessPatch.patchManifest(file, add = false)
        assertEquals(listOf("android.permission.INTERNET"), permissionsOf(file))
    }
}
