package com.droiddeck.launcher.session

import com.droiddeck.launcher.artifact.RepositorySources
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ComponentsBionicFexTest {
    private val bionicTool = "DroidDeck-Bionic-12.8-r24"
    private val ownTool = "DroidDeck-Proton-11-12.8"

    private fun proton(dir: String, valve: Boolean = false) =
        ComponentsManager.Proton(dir, dir, File("/steam/compatibilitytools.d/$dir"), "/p/$dir", "$dir-1", valve)

    private fun item(file: String, release: String) = ComponentsManager.CatalogItem(file, "fex", release, "", 1, "", repository = ComponentsManager.catalogRepository(release))

    @Test fun onlyBionicNamedPackagesFitDroidDeckBionic() {
        assertTrue(ComponentsManager.bionicFex("FEXCore-2611.1-bionic.wcp"))
        assertTrue(ComponentsManager.bionicFex("FEXCore-2611.1-PPA-BIONIC.WCP"))
        assertFalse(ComponentsManager.bionicFex("FEXCore-2611.1-linux.wcp"))
        assertFalse(ComponentsManager.bionicFex("DD-FEXCore-2611+51-nightly.wcp"))
        assertFalse(ComponentsManager.bionicFex("bionic-FEXCore-2611.wcp"))
        assertTrue(ComponentsManager.bionicTool(bionicTool))
        assertFalse(ComponentsManager.bionicTool(ownTool))
        assertFalse(ComponentsManager.bionicTool("GE-Proton10-25"))
        assertFalse(ComponentsManager.bionicTool(null))
        assertTrue(ComponentsManager.fexFits(bionicTool, "FEXCore-2611-bionic.wcp"))
        assertFalse(ComponentsManager.fexFits(bionicTool, "FEXCore-2611-linux.wcp"))
        assertFalse(ComponentsManager.fexFits(bionicTool, "DD-FEXCore-2611+51-nightly.wcp"))
        assertTrue(ComponentsManager.fexFits(ownTool, "DD-FEXCore-2611+51-nightly.wcp"))
        assertTrue(ComponentsManager.fexFits(ownTool, "FEXCore-2611-linux.wcp"))
        assertFalse(ComponentsManager.fexFits(ownTool, "FEXCore-2611-bionic.wcp"))
        assertFalse(ComponentsManager.fexFits(null, "FEXCore-2611-bionic.wcp"))
    }

    @Test fun aTwinSwapsTheLinuxAndBionicEnding() {
        assertEquals("FEXCore-2611.1-bionic.wcp", ComponentsManager.fexTwin("FEXCore-2611.1-linux.wcp"))
        assertEquals("FEXCore-2611.1-linux.wcp", ComponentsManager.fexTwin("FEXCore-2611.1-bionic.wcp"))
        assertEquals("FEXCore-2611-PPA-bionic.wcp", ComponentsManager.fexTwin("FEXCore-2611-PPA-linux.wcp"))
        assertNull(ComponentsManager.fexTwin("DD-FEXCore-2611+51-nightly.wcp"))
        assertNull(ComponentsManager.fexTwin("my-fex.wcp"))
    }

    @Test fun aLaunchTakesTheChoiceOrItsStoredTwinForEachFlavor() {
        val stored = setOf("FEXCore-2611.1-linux.wcp", "FEXCore-2611.1-bionic.wcp", "FEXCore-2610-linux.wcp")
        val has: (String) -> Boolean = { it in stored }
        assertEquals("FEXCore-2611.1-bionic.wcp", ComponentsManager.launchFex(bionicTool, "FEXCore-2611.1-linux.wcp", has))
        assertEquals("FEXCore-2611.1-bionic.wcp", ComponentsManager.launchFex(bionicTool, "FEXCore-2611.1-bionic.wcp", has))
        assertEquals("FEXCore-2611.1-linux.wcp", ComponentsManager.launchFex(ownTool, "FEXCore-2611.1-bionic.wcp", has))
        assertEquals("FEXCore-2610-linux.wcp", ComponentsManager.launchFex(ownTool, "FEXCore-2610-linux.wcp", has))
        assertEquals("DD-FEXCore-2611+51-nightly.wcp", ComponentsManager.launchFex(ownTool, "DD-FEXCore-2611+51-nightly.wcp", has))
        assertNull(ComponentsManager.launchFex(bionicTool, "FEXCore-2610-linux.wcp", has))
        assertNull(ComponentsManager.launchFex(bionicTool, "DD-FEXCore-2611+51-nightly.wcp", has))
    }

    @Test fun fexListsShowTheProtonsFlavorAndTheCurrentChoice() {
        val files = listOf("FEXCore-2611.1-linux.wcp", "FEXCore-2611.1-bionic.wcp", "DD-FEXCore-2611+51-nightly.wcp", "FEXCore-2610-bionic.wcp")
        assertEquals(listOf("FEXCore-2611.1-bionic.wcp", "FEXCore-2610-bionic.wcp"), ComponentsManager.forTool("fex", bionicTool, files) { it })
        assertEquals(listOf("FEXCore-2611.1-linux.wcp", "DD-FEXCore-2611+51-nightly.wcp"), ComponentsManager.forTool("fex", ownTool, files) { it })
        assertEquals(listOf("FEXCore-2611.1-linux.wcp", "DD-FEXCore-2611+51-nightly.wcp"), ComponentsManager.forTool("fex", null, files) { it })
        assertEquals(listOf("FEXCore-2611.1-linux.wcp", "FEXCore-2611.1-bionic.wcp", "FEXCore-2610-bionic.wcp"),
            ComponentsManager.forTool("fex", bionicTool, files, selected = "FEXCore-2611.1-linux.wcp") { it })
        assertEquals(files, ComponentsManager.forTool("dxvk", bionicTool, files) { it })
    }

    @Test fun bionicStableAssetsAreFex() {
        assertEquals("fex", ComponentsManager.assetComp(ComponentsManager.DD_BIONIC, "FEXCore-2611.1-bionic.wcp"))
        assertEquals("fex", ComponentsManager.assetComp(ComponentsManager.DD_BIONIC, "FEXCore-2610-PPA-bionic.wcp"))
        assertEquals("fex", ComponentsManager.assetComp("FexCore-Linux", "FEXCore-2611.1-linux.wcp"))
    }

    @Test fun originalXboxFexIsListedButNeverAnAutomaticUpdate() {
        assertEquals("fex", ComponentsManager.assetComp(ComponentsManager.DD_XBOX, "FEXCore-2611.1-xbox-bionic.wcp"))
        fun item(file: String, release: String) = ComponentsManager.CatalogItem(file, "fex", release, "", 1L, "sha256:00")
        val items = listOf(item("FEXCore-2611.1-bionic.wcp", ComponentsManager.DD_BIONIC),
            item("FEXCore-2611.1-xbox-bionic.wcp", ComponentsManager.DD_XBOX), item("FEXCore-2611.1-PPA-bionic.wcp", ComponentsManager.DD_BIONIC))
        val line = ComponentUpdates.fexLine(proton(bionicTool))
        assertEquals("FEXCore-2611.1-bionic.wcp", ComponentUpdates.pick(items, line, emptySet())?.file)
        assertTrue(ComponentsManager.bionicFex("FEXCore-2611.1-xbox-bionic.wcp"))
    }

    @Test fun aGameFexChoiceKeepsItsTwinInUseWhileTheOtherFlavorIsInstalled() {
        val state = JSONObject().put("profiles", JSONObject().put("42", JSONObject().put("fex", "FEXCore-2611.1-linux.wcp")))
        assertEquals(setOf("FEXCore-2611.1-linux.wcp"), ComponentsManager.packagesInUse(state, listOf(proton(ownTool))))
        assertEquals(setOf("FEXCore-2611.1-linux.wcp", "FEXCore-2611.1-bionic.wcp"),
            ComponentsManager.packagesInUse(state, listOf(proton(ownTool), proton(bionicTool))))
    }

    @Test fun aTwinAGameChoiceStillNeedsCannotBeDeletedAsUnused() {
        val state = JSONObject().put("profiles", JSONObject().put("42", JSONObject().put("fex", "FEXCore-2611.1-linux.wcp")))
        assertEquals(bionicTool, ComponentsManager.twinUser(state, listOf(ownTool, bionicTool), "FEXCore-2611.1-bionic.wcp"))
        assertNull(ComponentsManager.twinUser(state, listOf(ownTool), "FEXCore-2611.1-bionic.wcp"))
        assertNull(ComponentsManager.twinUser(state, listOf(ownTool, bionicTool), "FEXCore-2610-bionic.wcp"))
        assertNull(ComponentsManager.twinUser(JSONObject(), listOf(bionicTool), "FEXCore-2611.1-bionic.wcp"))
    }

    @Test fun launchAndDeletionUseTheInstalledOfficialTwinWithoutFetchingTheCatalog() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.filesDir, "components/packages").apply { mkdirs() }
        val linux = "FEXCore-2611.1-linux.wcp"
        val bionic = "FEXCore-2611.1-bionic.wcp"
        fun stored(name: String, tag: String, repository: String, key: Char): File {
            val source = RepositorySources.source(repository)
            val file = File(dir, "${key.toString().repeat(64)}-${source.id}.wcp").apply { writeText(name) }
            File(dir, "${file.name}.source.json").writeText(JSONObject().put("schema", 1).put("name", name)
                .put("tag", tag).put("scope", ComponentsManager.sourceScope("fex")).put("size", file.length())
                .put("sourceId", source.id).put("repository", repository).toString())
            return file
        }
        val bionicFile = stored(bionic, ComponentsManager.DD_BIONIC, ComponentsManager.catalogRepository(ComponentsManager.DD_BIONIC), 'c')
        val wrong = stored(linux, "FexCore-Linux", "owner/custom", 'a')
        val former = stored(linux, "FexCore-Linux", "the412banner/nightlies", 'd')
        val official = stored(linux, "FexCore-Linux", ComponentsManager.catalogRepository("FexCore-Linux"), 'b')
        val legacy = File(dir, linux).apply { writeText("old download") }
        ComponentsManager.saveSources(context, "fex", ComponentsManager.sources(context, "fex").map { it.copy(hidden = true) })
        val state = JSONObject().put("profiles", JSONObject().put("42", JSONObject().put("fex", bionicFile.name)))
        val protons = listOf(proton(bionicTool), proton(ownTool))
        val lookup = ComponentsManager.storedTwinLookup(context)
        val name: (String) -> String = { ComponentsManager.storedReleaseName(context, it) }

        assertEquals(bionicFile.name, ComponentsManager.launchStoredFex(context, bionicTool, bionicFile.name))
        assertEquals(official.name, ComponentsManager.launchStoredFex(context, ownTool, bionicFile.name))
        assertEquals(setOf(bionicFile.name, official.name), ComponentsManager.packagesInUse(state, protons, lookup, name))
        assertEquals(ownTool, ComponentsManager.twinUser(state, listOf(bionicTool, ownTool), official.name, lookup, name))
        assertNull(ComponentsManager.twinUser(state, listOf(bionicTool, ownTool), wrong.name, lookup, name))
        assertTrue(official.delete())
        assertEquals(former.name, ComponentsManager.launchStoredFex(context, ownTool, bionicFile.name))
        assertEquals(setOf(bionicFile.name, former.name),
            ComponentsManager.packagesInUse(state, protons, ComponentsManager.storedTwinLookup(context), name))
        assertTrue(former.delete())
        assertEquals(legacy.name, ComponentsManager.launchStoredFex(context, ownTool, bionicFile.name))
        File(dir, "${former.name}.source.json").copyTo(File(dir, "${legacy.name}.source.json"))
        legacy.writeText(linux)
        assertEquals(legacy.name, ComponentsManager.launchStoredFex(context, ownTool, bionicFile.name))
        assertTrue(legacy.delete())
        assertNull(ComponentsManager.launchStoredFex(context, ownTool, bionicFile.name))
    }

    @Test fun droidDeckBionicFollowsTheNewestBionicFexAndNothingElse() {
        val bionic = proton(bionicTool)
        val own = proton(ownTool)
        assertTrue(ComponentUpdates.autoFollows(bionic, "fex"))
        assertFalse(ComponentUpdates.autoFollows(bionic, "dxvk"))
        assertFalse(ComponentUpdates.autoFollows(bionic, "vkd3d"))
        assertFalse(ComponentUpdates.autoFollows(proton(bionicTool, valve = true), "fex"))
        assertFalse(ComponentUpdates.follows(bionic))
        assertTrue(ComponentUpdates.autoFollows(own, "dxvk"))
        assertFalse(ComponentUpdates.autoFollows(proton("GE-Proton10-25"), "fex"))
        assertEquals("fex-bionic", ComponentUpdates.fexLine(bionic).key)
        assertEquals("fex", ComponentUpdates.fexLine(own).key)
        assertEquals("fex", ComponentUpdates.line("fex", false).key)

        val catalog = listOf(
            item("DD-FEXCore-2611+51-nightly.wcp", ComponentsManager.DD_NIGHTLY),
            item("DD-FEXCore-2611+52-bionic.wcp", ComponentsManager.DD_NIGHTLY),
            item("FEXCore-2611.1-linux.wcp", "FexCore-Linux"),
            item("FEXCore-2610-bionic.wcp", ComponentsManager.DD_BIONIC),
            item("FEXCore-2611-PPA-bionic.wcp", ComponentsManager.DD_BIONIC),
            item("FEXCore-2611.1-bionic.wcp", ComponentsManager.DD_BIONIC),
        )
        assertEquals("FEXCore-2611.1-bionic.wcp", ComponentUpdates.pick(catalog, ComponentUpdates.fexLine(bionic), emptySet())?.file)
        assertNull(ComponentUpdates.pick(catalog, ComponentUpdates.fexLine(bionic), setOf("FEXCore-2611.1-bionic.wcp")))
        assertEquals("DD-FEXCore-2611+51-nightly.wcp", ComponentUpdates.pick(catalog, ComponentUpdates.fexLine(own), emptySet())?.file)
    }

    @Test fun pruningTheBionicLineKeepsBionicPackagesTheUserDownloaded() {
        val line = ComponentUpdates.fexLine(proton(bionicTool))
        val current = "FEXCore-2611.1-bionic.wcp"
        val stored = listOf("FEXCore-2610-bionic.wcp", "FEXCore-2611-PPA-bionic.wcp", current, "FEXCore-2610-linux.wcp")
        assertEquals(listOf("FEXCore-2610-bionic.wcp"),
            ComponentUpdates.stale(line, setOf("FEXCore-2610-bionic.wcp", current), stored, setOf(current), current))
    }

    @Test fun aBionicProtonsOwnFexChoiceIsNotHandedBack() {
        val bionic = proton(bionicTool)
        val choices = mapOf(bionic.id to mapOf(
            "fex" to ComponentsManager.Choice("FEXCore-2611.1-bionic.wcp", false, bionic.version),
            "dxvk" to ComponentsManager.Choice("DD-dxvk-3.1.1+190-nightly.wcp", false, bionic.version),
        ))
        assertEquals(listOf(bionic to "dxvk"),
            ComponentUpdates.strays(listOf(bionic), choices, setOf("FEXCore-2611.1-bionic.wcp", "DD-dxvk-3.1.1+190-nightly.wcp")))
    }
}
