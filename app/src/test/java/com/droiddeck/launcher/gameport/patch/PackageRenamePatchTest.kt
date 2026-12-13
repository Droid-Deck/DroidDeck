// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/test/kotlin/app/gameport/core/patch/PackageRenamePatchTest.kt
package com.droiddeck.launcher.gameport.patch

import com.droiddeck.launcher.gameport.patch.json.ATTR_AUTHORITIES
import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.elem
import com.droiddeck.launcher.gameport.patch.json.elemEach
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.patches.PackageRenamePatch
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageRenamePatchTest {
    private val original = "com.cmgames.unloop"
    private val renamed = "com.gameport.g2672470"

    /** An attribute as the manifest JSON holds one: the package name is a plain one, the framework's carry their id and namespace. */
    private fun plain(name: String, value: String) = JSONObject().put("name", name).put("value_type", "STRING").put("data", value)

    private fun manifest(packageName: String, vararg children: JSONObject) = JSONObject().put(
        "nodes",
        JSONArray().put(
            JSONObject().put("node_type", "element").put("name", "manifest")
                .put("attributes", JSONArray().put(plain("package", packageName)).put(JSONObject().put("name", "versionCode").put("value_type", "DEC").put("data", 7)))
                .put("nodes", JSONArray().also { nodes -> children.forEach { nodes.put(it) } }),
        ),
    )

    /** A manifest shaped like the ones GamePort patches: a permission the package names, providers, and names written both ways. */
    private fun gameManifest() = manifest(
        original,
        element("permission", ManifestAttr("name", ATTR_NAME, "STRING", "$original.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")),
        element("uses-permission", ManifestAttr("name", ATTR_NAME, "STRING", "$original.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")),
        element("uses-permission", ManifestAttr("name", ATTR_NAME, "STRING", "android.permission.INTERNET")),
        element(
            "application",
            ManifestAttr("name", ATTR_NAME, "STRING", ".UnloopApp"),
            children = listOf(
                element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", "$original.someKey"), ManifestAttr("value", 16842788, "STRING", "x")),
                element("provider", ManifestAttr("name", ATTR_NAME, "STRING", "com.google.android.gms.games.provider.PlayGamesInitProvider"), ManifestAttr("authorities", ATTR_AUTHORITIES, "STRING", "$original.playgamesinitprovider")),
                element("activity", ManifestAttr("name", ATTR_NAME, "STRING", "$original.DownloaderActivity")),
                element("activity", ManifestAttr("name", ATTR_NAME, "STRING", "com.epicgames.unreal.GameActivity")),
                element("activity-alias", ManifestAttr("name", ATTR_NAME, "STRING", ".Alias"), ManifestAttr("targetActivity", 16842770, "STRING", ".GameActivity")),
            ),
        ),
    )

    private fun JSONObject.nodes() = elem<JSONArray>("nodes").elemEach<JSONObject>()
    private fun JSONObject.tag() = elem<String>("name")
    private fun JSONObject.attrs() = elem<JSONArray>("attributes").elemEach<JSONObject>()
    private fun JSONObject.attr(name: String) = attrs().firstOrNull { it.elem<String>("name") == name }?.elem<String>("data")
    private fun JSONObject.all(tag: String): List<JSONObject> = (if (tag() == tag) listOf(this) else emptyList()) + nodes().flatMap { it.all(tag) }
    private fun JSONObject.root() = all("manifest").first()
    private fun JSONObject.values(name: String) = all("meta-data").mapNotNull { it.attr(name) } + all("provider").mapNotNull { it.attr(name) } + all("activity").mapNotNull { it.attr(name) } + all("activity-alias").mapNotNull { it.attr(name) } + all("application").mapNotNull { it.attr(name) } + all("permission").mapNotNull { it.attr(name) } + all("uses-permission").mapNotNull { it.attr(name) }

    @Test
    fun `the package attribute takes the new name and the old one is written down`() {
        val json = gameManifest()
        PackageRenamePatch.patchManifest(json, original, renamed)
        assertEquals(renamed, json.root().attr("package"))
        assertEquals(listOf(original), json.all("meta-data").mapNotNull { it.attr("value") }.filter { it == original })
    }

    @Test
    fun `the names the package carries follow it`() {
        val json = gameManifest()
        PackageRenamePatch.patchManifest(json, original, renamed)
        assertEquals(listOf("$renamed.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION", "$renamed.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"), json.values("name").filter { it.contains("DYNAMIC_RECEIVER") })
        assertEquals(listOf("$renamed.playgamesinitprovider"), json.all("provider").mapNotNull { it.attr("authorities") })
    }

    @Test
    fun `every authority of a list follows the package`() {
        val json = manifest(original, element("application", children = listOf(element("provider", ManifestAttr("name", ATTR_NAME, "STRING", "a.B"), ManifestAttr("authorities", ATTR_AUTHORITIES, "STRING", "$original.one;$original.two;other.three")))))
        PackageRenamePatch.patchManifest(json, original, renamed)
        assertEquals(listOf("$renamed.one;$renamed.two;other.three"), json.all("provider").mapNotNull { it.attr("authorities") })
    }

    @Test
    fun `a class name with no dot is written in full`() {
        val json = manifest(original, element("application", children = listOf(element("activity", ManifestAttr("name", ATTR_NAME, "STRING", "MainActivity")))))
        PackageRenamePatch.patchManifest(json, original, renamed)
        assertEquals(listOf("$original.MainActivity"), json.all("activity").mapNotNull { it.attr("name") })
    }

    @Test
    fun `a class name is never renamed, and a relative one is written in full`() {
        val json = gameManifest()
        PackageRenamePatch.patchManifest(json, original, renamed)
        val names = json.values("name")
        // A class of the game's dex keeps its own name: the components that use it would not find it otherwise.
        assertTrue(names.contains("$original.DownloaderActivity"))
        assertTrue(names.contains("com.google.android.gms.games.provider.PlayGamesInitProvider"))
        assertTrue(names.contains("com.epicgames.unreal.GameActivity"))
        // A relative name belongs to the package: it must keep pointing at the same class.
        assertTrue(names.contains("$original.UnloopApp"))
        assertTrue(names.contains("$original.Alias"))
        assertEquals(listOf("$original.GameActivity"), json.all("activity-alias").mapNotNull { it.attr("targetActivity") })
        // A metadata key is a name the game looks up itself, never one the package carries.
        assertTrue(names.contains("$original.someKey"))
        assertFalse(names.contains("$renamed.someKey"))
    }

    @Test
    fun `patching again does not stack the mark nor move the names twice`() {
        val json = gameManifest()
        repeat(3) { PackageRenamePatch.patchManifest(json, original, renamed) }
        assertEquals(1, json.all("meta-data").count { it.attr("name") == PackageRenamePatch.META_ORIGINAL })
        assertEquals(renamed, json.root().attr("package"))
        assertEquals(listOf("$renamed.playgamesinitprovider"), json.all("provider").mapNotNull { it.attr("authorities") })
    }

    @Test
    fun `nothing is done when the name the game already carries is the one it must have`() {
        assertFalse(PackageRenamePatch.wanted(context(renamed = null), original))
        assertFalse(PackageRenamePatch.wanted(context(renamed = original), original))
        assertTrue(PackageRenamePatch.wanted(context(renamed = renamed), original))
    }

    @Test
    fun `a game the player wants back under its own name is put back where its manifest says it came from`() {
        val json = gameManifest()
        PackageRenamePatch.patchManifest(json, original, renamed)
        val recorded = PackageRenamePatch.recordedOriginal(json)
        assertEquals(original, recorded)
        // Patching again with the choice turned off puts it back; the pass that only finds it already renamed leaves it alone.
        assertEquals(original, PackageRenamePatch.targetName(context(renamed = null, restore = true), renamed, recorded))
        assertEquals(renamed, PackageRenamePatch.targetName(context(renamed = null), renamed, recorded))
        assertEquals(renamed, PackageRenamePatch.targetName(context(renamed = renamed), renamed, recorded))
        // Nothing recorded (a game GamePort never renamed): there is no name to go back to.
        assertEquals(renamed, PackageRenamePatch.targetName(context(renamed = null, restore = true), renamed, null))
    }

    @Test
    fun `putting a game back under its own name keeps the name it came with, and moves every name back with it`() {
        val json = gameManifest()
        PackageRenamePatch.patchManifest(json, original, renamed)
        // Back under its own name: the package and the names it carries follow, and the name it came with is still the one first written down.
        PackageRenamePatch.patchManifest(json, renamed, original, PackageRenamePatch.recordedOriginal(json) ?: original)
        assertEquals(original, json.root().attr("package"))
        assertEquals(original, PackageRenamePatch.recordedOriginal(json))
        assertEquals(listOf("$original.playgamesinitprovider"), json.all("provider").mapNotNull { it.attr("authorities") })
        assertEquals(listOf("$original.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION", "$original.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"), json.values("name").filter { it.contains("DYNAMIC_RECEIVER") })
    }

    private fun context(renamed: String?, restore: Boolean = false) =
        PatchContext(steamAppId = 1, steamId = 0, personaName = "player", renamedPackage = renamed, restorePackageName = restore, owner = "com.droiddeck.launcher")

    @Test
    fun `the path to the expansion folder in a text catalog follows the new package name`() {
        val came = "com.NeatCorporation.BudgetCutsUltimate"
        val catalog = """{"m_InternalIds":["/sdcard/Android/obb/$came/mainmenu_all.bundle","/sdcard/Android/obb/$came/videos_all.bundle","{Runtime}/other.bundle"]}""".toByteArray()
        val changed = PackageRenamePatch.rewriteObbPaths(catalog, came, "com.gameport.g2221980")!!
        val text = String(changed)
        assertTrue(text.contains("/sdcard/Android/obb/com.gameport.g2221980/mainmenu_all.bundle"))
        assertTrue(text.contains("/sdcard/Android/obb/com.gameport.g2221980/videos_all.bundle"))
        assertTrue(text.contains("{Runtime}/other.bundle"))
        assertTrue(!text.contains(came))
    }

    @Test
    fun `a catalog with no path to the expansion folder under the old name is left alone`() {
        val catalog = """{"m_InternalIds":["{Runtime}/a.bundle"]}""".toByteArray()
        assertNull(PackageRenamePatch.rewriteObbPaths(catalog, "com.studio.game", "com.gameport.g1"))
    }

    @Test
    fun `putting the game back under its own name moves the path in a catalog back`() {
        val came = "com.NeatCorporation.BudgetCutsUltimate"
        val carried = "com.gameport.g2221980"
        val catalog = """{"m_InternalIds":["/sdcard/Android/obb/$carried/a.bundle"]}""".toByteArray()
        val back = PackageRenamePatch.rewriteObbPaths(catalog, setOf(came, carried), came)!!
        assertTrue(String(back).contains("/sdcard/Android/obb/$came/a.bundle"))
        assertTrue(!String(back).contains(carried))
    }

    @Test
    fun `a game renamed for the first time has its own name to move`() {
        assertEquals(setOf(original), PackageRenamePatch.staleNames(current = original, recorded = null, target = renamed))
    }

    @Test
    fun `a game renamed by an earlier GamePort and patched again under the same name still has the name it came with to move`() {
        // The case of a game installed before the compiled code was followed: its manifest already says the new name, its paths still say the old one.
        assertEquals(setOf(original), PackageRenamePatch.staleNames(current = renamed, recorded = original, target = renamed))
    }

    @Test
    fun `a game put back under its own name has the name of GamePort it carries to move`() {
        assertEquals(setOf(renamed), PackageRenamePatch.staleNames(current = renamed, recorded = original, target = original))
    }

    @Test
    fun `a game moved from one name of GamePort to another has both names to move`() {
        val other = "com.gameport.g42"
        assertEquals(setOf(original, renamed), PackageRenamePatch.staleNames(current = renamed, recorded = original, target = other))
    }

    @Test
    fun `a game that keeps its own name has nothing to move`() {
        assertTrue(PackageRenamePatch.staleNames(current = original, recorded = null, target = original).isEmpty())
        assertTrue(PackageRenamePatch.staleNames(current = original, recorded = original, target = original).isEmpty())
    }

    @Test
    fun `a catalog already under the wanted name is left alone`() {
        val carried = "com.gameport.g2221980"
        val catalog = """{"m_InternalIds":["/sdcard/Android/obb/$carried/a.bundle"]}""".toByteArray()
        assertNull(PackageRenamePatch.rewriteObbPaths(catalog, setOf("com.studio.game", carried), carried))
    }
}
