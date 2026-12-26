package com.droiddeck.launcher.session

import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ProtonExtrasTest {
    @get:Rule val temp = TemporaryFolder()

    private fun tool(id: String) = ProtonExtras.tools.single { it.id == id }

    private fun asset(name: String, digest: String? = null) = JSONObject()
        .put("name", name)
        .put("browser_download_url", "https://github.com/o/r/releases/download/t/$name")
        .put("size", 625_775_670L)
        .apply { if (digest != null) put("digest", digest) }

    private fun release(tag: String, vararg assets: JSONObject, prerelease: Boolean = false, draft: Boolean = false) = JSONObject()
        .put("tag_name", tag).put("prerelease", prerelease).put("draft", draft).put("published_at", "2026-11-12T00:00:00Z")
        .put("assets", JSONArray().apply { assets.forEach { put(it) } })

    private fun droiddeckRelease(ver: String, prerelease: Boolean = false) = release(
        "DroidDeck-Proton-$ver",
        asset("DroidDeck-Proton-$ver-aarch64.build-info.json"),
        asset("DroidDeck-Proton-$ver-aarch64.sha512sum"),
        asset("DroidDeck-Proton-$ver-aarch64.tar.gz"),
        prerelease = prerelease,
    )

    private fun installTool(parent: File, name: String) = File(parent, name).apply {
        mkdirs()
        File(this, "toolmanifest.vdf").writeText("\"manifest\" { \"commandline\" \"/proton %verb%\" }")
        File(this, "compatibilitytool.vdf").writeText("\"from_oslist\" \"windows\"")
        File(this, "proton").apply { writeText(""); setExecutable(true) }
    }

    private fun recordInstalls(vararg names: String) = File(RuntimeEnvironment.getApplication().filesDir, "proton-extras.json")
        .writeText(JSONObject().apply { names.forEach { put(it, it.replace(' ', '-')) } }.toString())

    @Test
    fun experimentalRowsUseTheReleaseNameAndTagDetail() {
        val current = release("DroidDeck-Bionic-12.8-r34", asset("DroidDeck-Bionic-12.8-r34-aarch64.tar.xz"), prerelease = true)
            .put("name", "DroidDeck Bionic 12.8 r34")
        val selectedAsset = ProtonExtras.assetOf(tool("droiddeck"), current, experimental = true)!!
        val selected = ProtonExtras.assets(tool("droiddeck"), JSONArray().put(current), true).single()
        assertEquals("DroidDeck-Bionic-12.8-r34-aarch64.tar.xz", selectedAsset.name)
        assertEquals("DroidDeck Bionic 12.8 r34", selected.releaseName)
        assertEquals("DroidDeck-Bionic-12.8-r34", selected.tag)
    }

    @Test
    fun experimentalAssetsIgnoreChecksumSidecars() {
        val sidecarOnly = release("DroidDeck-Bionic-12.8-r36", asset("DroidDeck-Bionic-12.8-r36-aarch64.tar.xz.sha512sum"))
        assertEquals(null, ProtonExtras.assetOf(tool("droiddeck"), sidecarOnly, experimental = true))
    }

    @Test
    fun experimentalAssetsSkipOtherArchitectures() {
        val foreign = release("DroidDeck-Bionic-12.8-r37", asset("DroidDeck-Bionic-12.8-r37-x86_64.tar.xz"), asset("DroidDeck-Bionic-12.8-r37-amd64.tar.gz"), prerelease = true)
        val mixed = release("DroidDeck-Bionic-12.8-r38", asset("DroidDeck-Bionic-12.8-r38-x86_64.tar.xz"), asset("DroidDeck-Bionic-12.8-r38.tar.xz"), prerelease = true)
        val named = release("DroidDeck-Bionic-12.8-r39", asset("DroidDeck-Bionic-12.8-r39-aarch64.tar.xz"), asset("DroidDeck-Bionic-12.8-r39-x86_64.tar.xz"), prerelease = true)
        assertEquals(null, ProtonExtras.assetOf(tool("droiddeck"), foreign, experimental = true))
        assertEquals("DroidDeck-Bionic-12.8-r38.tar.xz", ProtonExtras.assetOf(tool("droiddeck"), mixed, experimental = true)!!.name)
        assertEquals("DroidDeck-Bionic-12.8-r39-aarch64.tar.xz", ProtonExtras.assetOf(tool("droiddeck"), named, experimental = true)!!.name)
        assertTrue(ProtonExtras.assets(tool("droiddeck"), JSONArray().put(foreign), true).isEmpty())
    }

    @Test
    fun theSourcesInOrder() {
        assertEquals(listOf("ge", "cachyos", "droiddeck", "anticheat", "bionic"), ProtonExtras.tools.map { it.id })
        val droiddeck = tool("droiddeck")
        assertEquals("DroidDeck-Proton", droiddeck.name)
        assertEquals("DroidDeck-Proton", droiddeck.prefix)
        assertEquals("Droid-Deck/DroidDeck-Proton", droiddeck.repo)
        assertTrue(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-7.5-aarch64.tar.gz"))
        assertTrue(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-8-aarch64.tar.xz"))
        assertFalse(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-7.5-aarch64.sha512sum"))
        assertFalse(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-7.5-aarch64.build-info.json"))
        assertFalse(tool("cachyos").assetPattern.containsMatchIn("proton-cachyos-11.0-20261005-slr-x86_64.tar.xz"))
        val antiCheat = tool("anticheat")
        assertEquals("Droid-Deck/DroidDeck-Proton", antiCheat.repo)
        assertEquals("DroidDeck-Proton", antiCheat.prefix)
        assertTrue(antiCheat.assetPattern.containsMatchIn("DroidDeck-Proton-11-14.3-x86_64.tar.gz"))
        assertFalse(antiCheat.assetPattern.containsMatchIn("DroidDeck-Proton-11-14.3-x86_64.sha512sum"))
        assertFalse(antiCheat.assetPattern.containsMatchIn("DroidDeck-Proton-11-14.3-aarch64.tar.gz"))
        assertFalse(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-14.3-x86_64.tar.gz"))
    }

    @Test
    fun bionicAndDroidDeckProtonShareTheReleasesButNotTheirArchives() {
        val bionic = tool("bionic")
        assertEquals("DroidDeck-Bionic", bionic.prefix)
        assertEquals("Droid-Deck/DroidDeck-Proton", bionic.repo)
        assertTrue(bionic.assetPattern.containsMatchIn("DroidDeck-Bionic-12.8-r3-aarch64.tar.xz"))
        assertFalse(bionic.assetPattern.containsMatchIn("DroidDeck-Proton-11-12.8-aarch64.tar.gz"))
        assertFalse(bionic.assetPattern.containsMatchIn("DroidDeck-Bionic-12.8-r3-aarch64.sha512sum"))
        assertFalse(tool("droiddeck").assetPattern.containsMatchIn("DroidDeck-Bionic-12.8-r3-aarch64.tar.xz"))
    }

    @Test
    fun bionicTakesItsPrereleaseAndDroidDeckProtonSkipsIt() {
        val releases = JSONArray()
            .put(release("DroidDeck-Bionic-12.8-r3", asset("DroidDeck-Bionic-12.8-r3-aarch64.sha512sum"),
                asset("DroidDeck-Bionic-12.8-r3-aarch64.tar.xz"), prerelease = true))
            .put(droiddeckRelease("11-12.8"))
        val bionic = ProtonExtras.pickAsset(tool("bionic"), releases)!!
        assertEquals("DroidDeck-Bionic-12.8-r3-aarch64.tar.xz", bionic.name)
        assertTrue(bionic.sha512!!.endsWith("DroidDeck-Bionic-12.8-r3-aarch64.sha512sum"))
        assertEquals("DroidDeck-Proton-11-12.8-aarch64.tar.gz", ProtonExtras.pickAsset(tool("droiddeck"), releases)!!.name)
    }

    @Test
    fun theTarballAndItsSha512FileArePicked() {
        val picked = ProtonExtras.pickAsset(tool("droiddeck"), JSONArray().put(droiddeckRelease("11-7.5")))!!
        assertEquals("DroidDeck-Proton-11-7.5", picked.tag)
        assertEquals("DroidDeck-Proton-11-7.5-aarch64.tar.gz", picked.name)
        assertEquals("https://github.com/o/r/releases/download/t/DroidDeck-Proton-11-7.5-aarch64.sha512sum", picked.sha512)
        assertEquals(625_775_670L, picked.size)
        assertNull(picked.sha256)
    }

    @Test
    fun ownExperimentalReleaseUsesItsCurrentBionicTarballShape() {
        val current = release("DroidDeck-Bionic-12.8-r34", asset("DroidDeck-Bionic-12.8-r34-aarch64.tar.xz"), asset("DroidDeck-Bionic-12.8-r34-aarch64.sha512sum"), prerelease = true)
        val rows = ProtonExtras.assets(tool("droiddeck"), JSONArray().put(current), prerelease = true)
        assertEquals(listOf("DroidDeck-Bionic-12.8-r34"), rows.map { it.tag })
        assertTrue(ProtonExtras.assets(tool("droiddeck"), JSONArray().put(release("DroidDeck-Bionic-12.8-r35", asset("DroidDeck-Bionic-12.8-r35-aarch64.sha512sum"), prerelease = true)), true).isEmpty())
    }

    @Test
    fun githubsDigestIsKeptBesideTheSha512File() {
        val sum = "ab".repeat(32)
        val release = release("GE-Proton11-7", asset("GE-Proton11-7-x86_64.tar.gz"), asset("GE-Proton11-7-aarch64.sha512sum"),
            asset("GE-Proton11-7-aarch64.tar.gz", "sha256:$sum"))
        val picked = ProtonExtras.pickAsset(tool("ge"), JSONArray().put(release))!!
        assertEquals("GE-Proton11-7-aarch64.tar.gz", picked.name)
        assertEquals(sum, picked.sha256)
        assertTrue(picked.sha512!!.endsWith("GE-Proton11-7-aarch64.sha512sum"))
    }

    @Test
    fun prereleasesDraftsAndReleasesWithoutAnArm64BuildAreSkipped() {
        val releases = JSONArray()
            .put(droiddeckRelease("11-8", prerelease = true))
            .put(release("DroidDeck-Proton-11-7.9", asset("DroidDeck-Proton-11-7.9-aarch64.tar.gz"), draft = true))
            .put(release("DroidDeck-Proton-11-7.8", asset("DroidDeck-Proton-11-7.8-x86_64.tar.gz")))
            .put(droiddeckRelease("11-7.5"))
        assertEquals("DroidDeck-Proton-11-7.5", ProtonExtras.pickAsset(tool("droiddeck"), releases)?.tag)
        assertNull(ProtonExtras.pickAsset(tool("droiddeck"), JSONArray().put(droiddeckRelease("11-8", prerelease = true))))
    }

    @Test
    fun versionsCompareByTheirNumbers() {
        val sorted = listOf("GE-Proton11-10", "GE-Proton10-25", "GE-Proton11-9", "GE-Proton11-1")
            .sortedWith { a, b -> ProtonExtras.compareVersions(a, b) }
        assertEquals(listOf("GE-Proton10-25", "GE-Proton11-1", "GE-Proton11-9", "GE-Proton11-10"), sorted)
        assertTrue(ProtonExtras.compareVersions("DroidDeck-Proton 11-7.5", "DroidDeck-Proton 11-7.10") < 0)
        assertTrue(ProtonExtras.compareVersions("DroidDeck-Proton 11-7.10", "DroidDeck-Proton 11-8") < 0)
        assertTrue(ProtonExtras.compareVersions("DroidDeck-Proton 11-7", "DroidDeck-Proton 11-7.1") < 0)
        assertTrue(ProtonExtras.compareVersions("cachyos-11.0-20260703-slr", "cachyos-11.0-20261005-slr") < 0)
        assertTrue(ProtonExtras.compareVersions("cachyos-10.0-sunset-slr", "cachyos-11.0-20260601-slr") < 0)
        assertEquals(listOf(11L, 7L), ProtonExtras.versionKey("GE-Proton11-7-aarch64"))
        assertEquals(listOf(11L, 0L, 20261005L), ProtonExtras.versionKey("proton-cachyos-11.0-20261005-slr-arm64"))
        assertEquals(listOf(11L, 7L, 5L), ProtonExtras.versionKey("DroidDeck-Proton 11-7.5"))
        assertEquals(ProtonExtras.versionKey("DroidDeck-Proton-11-7.5"), ProtonExtras.versionKey("DroidDeck-Proton 11-7.5"))
    }

    @Test
    fun installedBuildsAreFoundByPrefixNewestLast() {
        val tools = temp.newFolder("compatibilitytools.d")
        for (name in listOf("GE-Proton11-10", "GE-Proton11-9", "DroidDeck-Proton 11-7.10", "DroidDeck-Proton 11-7.5",
                "droiddeck-proton-arm64", "droiddeck-proton-11-arm64", "proton-cachyos-11.0-20261005-slr-arm64")) installTool(tools, name)
        File(tools, "DroidDeck-Proton 11-6").mkdirs()
        assertEquals(listOf("GE-Proton11-9", "GE-Proton11-10"), ProtonExtras.installedIn(tools, tool("ge")))
        assertEquals(listOf("DroidDeck-Proton 11-7.5", "DroidDeck-Proton 11-7.10"), ProtonExtras.installedIn(tools, tool("droiddeck")))
        assertEquals(listOf("proton-cachyos-11.0-20261005-slr-arm64"), ProtonExtras.installedIn(tools, tool("cachyos")))
        assertEquals(emptyList<String>(), ProtonExtras.installedIn(File(tools, "missing"), tool("ge")))
    }

    @Test
    fun x86_64BuildsAreNotTakenForTheArm64Tool() {
        val tools = temp.newFolder("compatibilitytools.d")
        for (name in listOf("DroidDeck-Proton 11-7.5", "DroidDeck-Proton-11-14.2-x86_64")) installTool(tools, name)
        File(tools, "DroidDeck-Proton-11-14.2-x86_64/files/lib/wine/x86_64-unix").mkdirs()
        File(tools, "DroidDeck-Proton 11-7.5/files/lib/wine/x86_64-unix").mkdirs()
        File(tools, "DroidDeck-Proton 11-7.5/files/bin-arm64").mkdirs()
        assertEquals(listOf("DroidDeck-Proton 11-7.5"), ProtonExtras.installedIn(tools, tool("droiddeck")))
        assertTrue(ProtonExtras.x86_64Build(File(tools, "DroidDeck-Proton-11-14.2-x86_64")))
        assertEquals(listOf("DroidDeck-Proton-11-14.2-x86_64"), ProtonExtras.installedIn(tools, tool("anticheat")))
    }

    @Test
    fun theX86_64BuildIsFetchedOnlyForAnInstalledAntiCheatRuntimeUnlessTheUserRemovedIt() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        File(context.filesDir, "proton-latest.json").writeText(
            """{"anticheat":{"tag":"DroidDeck-Proton-11-14.3","at":1}}""")
        val antiCheat = tool("anticheat")
        ProtonExtras.setDeclined(context, false, "anticheat")
        assertNull(ProtonExtras.missing(context, antiCheat) { false })
        assertEquals("DroidDeck-Proton-11-14.3", ProtonExtras.missing(context, antiCheat) { true })
        ProtonExtras.setDeclined(context, true, "anticheat")
        assertNull(ProtonExtras.missing(context, antiCheat) { true })
        assertFalse(ProtonExtras.declined(context))
        ProtonExtras.setDeclined(context, false, "anticheat")
        installTool(tools, "DroidDeck-Proton 11-14.2")
        File(tools, "DroidDeck-Proton 11-14.2/files/bin-arm64").mkdirs()
        assertEquals("DroidDeck-Proton-11-14.3", ProtonExtras.missing(context, antiCheat) { true })
        installTool(tools, "DroidDeck-Proton-11-14.2-x86_64")
        File(tools, "DroidDeck-Proton-11-14.2-x86_64/files/lib/wine/x86_64-unix").mkdirs()
        assertNull(ProtonExtras.missing(context, antiCheat) { true })
    }

    @Test
    fun aLaunchRequestFetchesTheX86_64BuildWithoutARuntimeUnlessTheUserRemovedIt() {
        val context = RuntimeEnvironment.getApplication()
        val root = File(LinuxRuntime.rootDir(context), "root")
        val tools = File(root, ".local/share/Steam/compatibilitytools.d")
        val requests = File(root, ".dd-proton-extra")
        tools.deleteRecursively()
        root.mkdirs()
        File(context.filesDir, "proton-latest.json").writeText(
            """{"anticheat":{"tag":"DroidDeck-Proton-11-14.5","at":1},"ge":{"tag":"GE-Proton11-7","at":1}}""")
        val antiCheat = tool("anticheat")
        ProtonExtras.setDeclined(context, false, "anticheat")
        requests.writeText("ge\n")
        assertNull(ProtonExtras.missing(context, antiCheat) { false })
        requests.writeText("ge\nanticheat\n")
        assertEquals("DroidDeck-Proton-11-14.5", ProtonExtras.missing(context, antiCheat) { false })
        assertNull(ProtonExtras.missing(context, tool("ge")) { false })
        ProtonExtras.setDeclined(context, true, "anticheat")
        assertNull(ProtonExtras.missing(context, antiCheat) { false })
        ProtonExtras.setDeclined(context, false, "anticheat")
        installTool(tools, "DroidDeck-Proton-11-14.5-x86_64")
        File(tools, "DroidDeck-Proton-11-14.5-x86_64/files/lib/wine/x86_64-unix").mkdirs()
        assertNull(ProtonExtras.missing(context, antiCheat) { false })
        requests.delete()
    }

    @Test
    fun aRemovedBuildIsNotInstalledFromALaunchRequestAtSessionStart() {
        val context = RuntimeEnvironment.getApplication()
        val root = File(LinuxRuntime.rootDir(context), "root").apply { mkdirs() }
        val requests = File(root, ".dd-proton-extra")
        ProtonExtras.setDeclined(context, false)
        ProtonExtras.setDeclined(context, false, "anticheat")
        requests.writeText("ge\nanticheat\n")
        ProtonExtras.dropDeclinedRequests(context)
        assertEquals("ge\nanticheat\n", requests.readText())
        ProtonExtras.setDeclined(context, true, "anticheat")
        ProtonExtras.dropDeclinedRequests(context)
        assertEquals("ge\n", requests.readText())
        assertTrue(ProtonExtras.queued(context, tool("ge")))
        assertFalse(ProtonExtras.queued(context, tool("anticheat")))
        ProtonExtras.setDeclined(context, false, "anticheat")
        requests.delete()
    }

    @Test
    fun anAntiCheatRuntimeInAnyLibraryCounts() {
        val first = temp.newFolder("library-a")
        val second = temp.newFolder("library-b")
        File(second, "steamapps").mkdirs()
        assertFalse(ProtonExtras.antiCheatRuntimeIn(listOf(first, second)))
        File(second, "steamapps/appmanifest_1161040.acf").writeText("")
        assertTrue(ProtonExtras.antiCheatRuntimeIn(listOf(first, second)))
        assertFalse(ProtonExtras.antiCheatRuntimeIn(listOf(first)))
        File(first, "steamapps").mkdirs()
        File(first, "steamapps/appmanifest_1826330.acf").writeText("")
        assertTrue(ProtonExtras.antiCheatRuntimeIn(listOf(first)))
    }

    @Test
    fun interruptedBuildsAreNotReportedAsInstalled() {
        val tools = temp.newFolder("compatibilitytools.d")
        installTool(tools, "GE-Proton11-10")
        File(tools, "GE-Proton11-11").apply {
            mkdirs()
            File(this, "toolmanifest.vdf").writeText("\"manifest\" { \"commandline\" \"/proton %verb%\" }")
        }
        assertEquals(listOf("GE-Proton11-10"), ProtonExtras.installedIn(tools, tool("ge")))
    }

    @Test
    fun anUpdateIsANewerReleaseThanTheNewestInstalledBuild() {
        assertEquals("DroidDeck-Proton-11-7.6", ProtonExtras.updateFor(listOf("DroidDeck-Proton 11-7.5"), "DroidDeck-Proton-11-7.6"))
        assertEquals("DroidDeck-Proton-11-7.10", ProtonExtras.updateFor(listOf("DroidDeck-Proton-11-7.9"), "DroidDeck-Proton-11-7.10"))
        assertNull(ProtonExtras.updateFor(listOf("DroidDeck-Proton 11-7.5"), "DroidDeck-Proton-11-7.5"))
        assertNull(ProtonExtras.updateFor(listOf("DroidDeck-Proton 11-7.5", "DroidDeck-Proton-11-7.6"), "DroidDeck-Proton-11-7.6"))
        assertNull(ProtonExtras.updateFor(listOf("GE-Proton11-10"), "GE-Proton11-9"))
        assertNull(ProtonExtras.updateFor(listOf("GE-Proton11-7-aarch64"), "GE-Proton11-7"))
        assertEquals("GE-Proton11-10", ProtonExtras.updateFor(listOf("GE-Proton11-7-aarch64", "GE-Proton11-9"), "GE-Proton11-10"))
        assertEquals("cachyos-11.0-20261101-slr", ProtonExtras.updateFor(listOf("proton-cachyos-11.0-20261005-slr-arm64"), "cachyos-11.0-20261101-slr"))
        assertNull(ProtonExtras.updateFor(listOf("proton-cachyos-11.0-20261005-slr-arm64"), "cachyos-10.0-sunset-slr"))
        assertNull(ProtonExtras.updateFor(emptyList(), "GE-Proton11-10"))
        assertNull(ProtonExtras.updateFor(listOf("GE-Proton11-7"), null))
    }

    @Test
    fun aRecentCheckIsReusedAndComparedWithTheInstalledBuild() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        installTool(tools, "DroidDeck-Proton 11-7.5")
        installTool(tools, "GE-Proton11-7")
        val now = 1_800_000_000_000L
        val latest = JSONObject()
            .put("ge", JSONObject().put("tag", "GE-Proton11-7").put("at", now - 60_000))
            .put("cachyos", JSONObject().put("tag", "cachyos-11.0-20261005-slr").put("at", now - 60_000))
            .put("droiddeck", JSONObject().put("tag", "DroidDeck-Proton-11-7.6").put("at", now - ProtonExtras.CHECK_EVERY_MS + 60_000))
            .put("anticheat", JSONObject().put("tag", "DroidDeck-Proton-11-7.6").put("at", now - 60_000))
        File(context.filesDir, "proton-latest.json").writeText(latest.toString())
        assertFalse(ProtonExtras.checkLatest(context, now = now))
        assertEquals("DroidDeck-Proton-11-7.6", ProtonExtras.update(context, tool("droiddeck")))
        assertNull(ProtonExtras.update(context, tool("ge")))
        assertNull(ProtonExtras.update(context, tool("cachyos")))
        assertEquals(listOf("DroidDeck-Proton 11-7.5"), ProtonExtras.installedTags(context, tool("droiddeck")))
        File(context.filesDir, "proton-extras.json").writeText(JSONObject().put("DroidDeck-Proton 11-7.5", "DroidDeck-Proton-11-7.6").toString())
        assertEquals(listOf("DroidDeck-Proton-11-7.6"), ProtonExtras.installedTags(context, tool("droiddeck")))
        assertNull(ProtonExtras.update(context, tool("droiddeck")))
    }

    @Test
    fun removingDeletesLinksButNeverWhatTheyPointTo() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val outside = temp.newFolder("outside").apply { File(this, "keep.txt").writeText("x") }
        for (name in listOf("DroidDeck-Bionic-12.8-r3", "DroidDeck-Bionic-12.8-r5")) {
            val dosdevices = File(installTool(tools, name), "files/default_pfx/dosdevices").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(File(dosdevices, "z:").toPath(), outside.toPath())
        }
        ProtonExtras.removeOlder(context, tool("bionic"))
        ProtonExtras.remove(context, tool("bionic"), "DroidDeck-Bionic-12.8-r5")
        assertFalse(File(tools, "DroidDeck-Bionic-12.8-r3").exists())
        assertFalse(File(tools, "DroidDeck-Bionic-12.8-r5").exists())
        assertTrue(File(outside, "keep.txt").isFile)
    }

    @Test
    fun bionicStandsInForDroidDeckProtonOnlyWithoutProot() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        val tools = File(root, "root/.local/share/Steam/compatibilitytools.d")
        installTool(tools, "droiddeck-proton-arm64")
        assertFalse(ProtonExtras.ownProtonInstalled(context))
        installTool(tools, "DroidDeck-Bionic-14.1-r223")
        assertFalse(ProtonExtras.ownProtonInstalled(context))
        NativeGuest.hook(root).apply { parentFile?.mkdirs(); writeText("") }
        File(root, "usr/lib/ld-linux-aarch64.so.1").writeText("")
        assertTrue(ProtonExtras.ownProtonInstalled(context))
        NativeGuest.hook(root).delete()
        installTool(tools, "DroidDeck-Proton 11-14.1")
        assertTrue(ProtonExtras.ownProtonInstalled(context))
    }

    @Test
    fun removingDeletesOneBuildOrEveryOlderOne() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        for (name in listOf("DroidDeck-Proton 11-7.5", "DroidDeck-Proton 11-7.6", "DroidDeck-Proton 11-7.10", "GE-Proton11-7")) installTool(tools, name)
        ProtonExtras.remove(context, tool("droiddeck"), "DroidDeck-Proton 11-7.6")
        assertEquals(listOf("DroidDeck-Proton 11-7.5", "DroidDeck-Proton 11-7.10"), ProtonExtras.installedAll(context, tool("droiddeck")))
        ProtonExtras.remove(context, tool("droiddeck"), "GE-Proton11-7")
        assertTrue(File(tools, "GE-Proton11-7").isDirectory)
        assertEquals(listOf("DroidDeck-Proton 11-7.5", "DroidDeck-Proton 11-7.10"), ProtonExtras.installedAll(context, tool("droiddeck")))
        ProtonExtras.removeOlder(context, tool("droiddeck"))
        assertEquals(listOf("DroidDeck-Proton 11-7.10"), ProtonExtras.installedAll(context, tool("droiddeck")))
        assertEquals("DroidDeck-Proton 11-7.10", ProtonExtras.installed(context, tool("droiddeck")))
    }

    @Test
    fun removingABuildDropsItsStoredOriginalsAndSelections() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components").mkdirs()
        installTool(tools, "GE-Proton11-7")
        val kept = installTool(tools, "GE-Proton11-8").apply {
            File(this, "files/lib/wine").mkdirs()
            File(this, "proton").writeText("")
        }
        val originals = File(context.filesDir, "components/originals")
        for (id in listOf("GE-Proton11-7", "GE-Proton11-8")) File(originals, "$id/$id/dxvk.wcp").apply { parentFile?.mkdirs(); writeText("x") }
        val pick = JSONObject().put("dxvk", JSONObject().put("file", "dxvk.wcp").put("protonVersion", "GE-Proton11-7"))
        File(context.filesDir, "components/state.json").writeText(JSONObject()
            .put("active", JSONObject().put("GE-Proton11-7", pick).put("GE-Proton11-8", pick))
            .put("queued", JSONObject().put("GE-Proton11-7", pick)).toString())
        ProtonExtras.remove(context, tool("ge"), "GE-Proton11-7")
        assertFalse(File(originals, "GE-Proton11-7").exists())
        assertTrue(File(originals, "GE-Proton11-8/GE-Proton11-8/dxvk.wcp").isFile)
        val state = JSONObject(File(context.filesDir, "components/state.json").readText())
        assertFalse(state.getJSONObject("active").has("GE-Proton11-7"))
        assertFalse(state.getJSONObject("queued").has("GE-Proton11-7"))
        assertTrue(state.getJSONObject("active").has("GE-Proton11-8"))
        assertTrue(ComponentsManager.forgetProton(context, kept.name))
        assertTrue(File(originals, "GE-Proton11-8/GE-Proton11-8/dxvk.wcp").isFile)
        val published = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components/desired.tsv")
        published.appendText("*\tExperimental-Gone\t11\tdxvk\tfiles/lib/wine/dxvk/x86_64-windows/dxgi.dll\t-\t-\n")
        File(originals, "Experimental-Gone/11/dxvk.wcp").apply { parentFile?.mkdirs(); writeText("x") }
        assertTrue(ComponentsManager.forgetProton(context, "Experimental-Gone"))
        assertFalse(published.readLines().any { "Experimental-Gone" in it })
        assertFalse(File(originals, "Experimental-Gone").exists())

        val store = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components/store")
        File(originals, "Experimental-Stale/11/dxvk.wcp").apply { parentFile?.mkdirs(); writeText("x") }
        val stale = File(store, "original-Experimental-Stale-11-dxvk").apply { mkdirs(); File(this, ".complete").writeText("1\n") }
        val other = File(store, "original-Experimental-Stale-2-11-dxvk").apply { mkdirs(); File(this, ".complete").writeText("1\n") }
        File(originals, "Experimental-Stale/2-11/dxvk.wcp").apply { parentFile?.mkdirs(); writeText("x") }
        published.appendText("*\tExperimental-Stale-2\t11\tdxvk\tfiles/a.dll\t0\t/root/.local/share/droiddeck-components/store/${other.name}/files/a.dll\n")
        assertTrue(ComponentsManager.forgetProton(context, "Experimental-Stale"))
        assertFalse(stale.exists())
        assertTrue(File(other, ".complete").isFile)
        assertFalse(File(originals, "Experimental-Stale").exists())
    }

    @Test
    fun anUpdateKeepsTheUsersProtonSettingsFile() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        File(installTool(tools, "DroidDeck-Proton 11-11.1"), "user_settings.py").writeText("old")
        File(installTool(tools, "DroidDeck-Proton 11-11.4"), "user_settings.py").writeText("mine")
        installTool(tools, "DroidDeck-Proton 11-11.5")
        recordInstalls("DroidDeck-Proton 11-11.1", "DroidDeck-Proton 11-11.4", "DroidDeck-Proton 11-11.5")
        ProtonExtras.tidy(context)
        assertEquals(listOf("DroidDeck-Proton 11-11.5"), ProtonExtras.installedAll(context, tool("droiddeck")))
        assertEquals("mine", File(tools, "DroidDeck-Proton 11-11.5/user_settings.py").readText())
    }

    @Test
    @Config(sdk = [34])
    fun anOlderBuildStaysUntilItsPickIsSavedForTheNewOne() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        val old = "DroidDeck-Proton 11-11.4"
        val newest = "DroidDeck-Proton 11-11.5"
        listOf(old, newest).forEach { installTool(tools, it) }
        recordInstalls(old, newest)
        val updates = File(context.filesDir, "components/updates.json").apply { parentFile?.mkdirs() }
        updates.writeText(JSONObject().put("picks", JSONObject().put("vkd3d", JSONObject().put(ComponentsManager.safeName(old), "mine.wcp"))).toString())
        val blocker = File(updates.path + ".new/held").apply { assertTrue(mkdirs()) }
        try {
            ProtonExtras.tidy(context)
        } finally {
            assertTrue(blocker.delete() && blocker.parentFile!!.delete())
        }
        assertTrue(File(tools, old).isDirectory)
        ProtonExtras.tidy(context)
        assertFalse(File(tools, old).exists())
        val picks = JSONObject(updates.readText()).getJSONObject("picks").getJSONObject("vkd3d")
        assertEquals("mine.wcp", picks.getString(ComponentsManager.safeName(newest)))
    }

    @Test
    fun onlyBuildsTheAppInstalledAreReplaced() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val custom = listOf("DroidDeck-Proton 11-11.1-mine", "DroidDeck-Proton 11-11.5-mine", "DroidDeck-Proton 11-20.1",
            "DroidDeck-Bionic-12.8-r1-mine", "DroidDeck-Bionic-12.8-r5-mine", "DroidDeck-Bionic-99.1-r1")
        for (official in listOf("DroidDeck-Proton 11-11.4" to "DroidDeck-Proton 11-11.5",
                "DroidDeck-Bionic-12.8-r3" to "DroidDeck-Bionic-12.8-r5")) {
            val (old, newest) = official
            tools.deleteRecursively()
            (custom + old + newest).forEach { installTool(tools, it) }
            recordInstalls(old, newest)
            val compat = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat").apply { deleteRecursively(); mkdirs() }
            File(compat, "state.json").writeText(JSONObject().put("default", old).put("applied", 7)
                .put("tools", JSONArray().put(JSONObject().put("name", old).put("dir", old).put("valve", false))).toString())
            File(compat, "games.json").writeText(JSONObject().put("version", 1).put("games", JSONObject()
                .put("10", JSONObject().put("valve", false).put("dir", old))
                .put("20", JSONObject().put("valve", false).put("dir", custom[0]))).toString())
            assertEquals(setOf(old), ProtonExtras.untidy(context))
            ProtonExtras.tidy(context)
            assertEquals((custom + newest).toSet(), tools.list()?.toSet())
            assertTrue(ProtonExtras.untidy(context).isEmpty())
            assertEquals(false to newest, ProtonDefault.defaultChoice(context))
            assertEquals(newest, ProtonDefault.gameChoice(context, "10")?.dir)
            assertEquals(custom[0], ProtonDefault.gameChoice(context, "20")?.dir)
            val published = JSONObject(File(compat, "builds.json").readText()).getJSONArray("dirs")
            assertEquals(setOf(newest), List(published.length()) { published.getString(it) }.toSet())
        }
    }

    @Test
    fun aDeletedBuildsNameIsFreeForACustomBuild() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val name = "DroidDeck-Proton 11-11.4"
        val newest = "DroidDeck-Proton 11-11.5"
        val deletions = listOf<(File) -> Unit>(
            { ProtonExtras.deleteTool(context, it.name) },
            { it.deleteRecursively(); ProtonExtras.forgetDeleted(context) },
        )
        for (delete in deletions) {
            tools.deleteRecursively()
            val official = installTool(tools, name)
            installTool(tools, newest)
            recordInstalls(name, newest)
            delete(official)
            assertFalse(official.exists())
            installTool(tools, name)
            assertEquals(listOf(newest), ProtonExtras.installedByApp(context, tool("droiddeck")))
            ProtonExtras.tidy(context)
            assertEquals(setOf(name, newest), tools.list()?.toSet())
        }
    }

    @Test
    fun thePublishedBuildsFollowInstallsAndDeletions() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val builds = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/builds.json")
        fun published() = JSONObject(builds.readText()).getJSONArray("dirs").let { all -> List(all.length()) { all.getString(it) } }
        val first = "DroidDeck-Proton 11-11.5"
        val second = "DroidDeck-Proton 11-11.6"
        tools.deleteRecursively()
        recordInstalls()
        val official = installTool(tools, first)
        ProtonExtras.record(context, tool("droiddeck"), first, "DroidDeck-Proton-11-11.5")
        assertEquals(listOf(first), published())
        official.deleteRecursively()
        ProtonExtras.forgetDeleted(context)
        assertEquals(emptyList<String>(), published())
        installTool(tools, first)
        installTool(tools, second)
        ProtonExtras.record(context, tool("droiddeck"), second, "DroidDeck-Proton-11-11.6")
        assertEquals(listOf(second), published())
    }

    @Test
    fun aFailedPublishIsRetriedOnTheNextCheck() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val builds = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/builds.json")
        fun published() = JSONObject(builds.readText()).getJSONArray("dirs").let { all -> List(all.length()) { all.getString(it) } }
        val build = "DroidDeck-Proton 11-11.5"
        tools.deleteRecursively()
        recordInstalls()
        val official = installTool(tools, build)
        ProtonExtras.record(context, tool("droiddeck"), build, "DroidDeck-Proton-11-11.5")
        official.deleteRecursively()
        val blocker = File(builds.path + ".staged").apply { mkdirs() }
        File(blocker, "file").writeText("")
        ProtonExtras.forgetDeleted(context)
        assertEquals(listOf(build), published())
        File(blocker, "file").delete()
        blocker.delete()
        ProtonExtras.forgetDeleted(context)
        assertEquals(emptyList<String>(), published())
    }

    @Test
    fun unreadableInstallRecordsLeaveThePublishedBuildsAlone() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val builds = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/builds.json")
        val build = "DroidDeck-Proton 11-11.5"
        tools.deleteRecursively()
        recordInstalls()
        installTool(tools, build)
        ProtonExtras.record(context, tool("droiddeck"), build, "DroidDeck-Proton-11-11.5")
        val published = builds.readText()
        File(context.filesDir, "proton-extras.json").writeText("{\"$build")
        ProtonExtras.forgetDeleted(context)
        assertEquals(published, builds.readText())
    }

    @Test
    fun thePublishedBuildsStayWhenTheBuildFolderCannotBeRead() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val builds = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/builds.json")
        val build = "DroidDeck-Proton 11-11.5"
        tools.deleteRecursively()
        recordInstalls()
        installTool(tools, build)
        ProtonExtras.record(context, tool("droiddeck"), build, "DroidDeck-Proton-11-11.5")
        val published = builds.readText()
        tools.deleteRecursively()
        ProtonExtras.forgetDeleted(context)
        assertEquals(published, builds.readText())
    }

    @Test
    fun installRecordsStayWhenTheBuildFolderCannotBeRead() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val build = "DroidDeck-Proton 11-11.5"
        tools.deleteRecursively()
        recordInstalls(build)
        ProtonExtras.forgetDeleted(context)
        installTool(tools, build)
        assertEquals(listOf(build), ProtonExtras.installedByApp(context, tool("droiddeck")))
    }

    @Test
    fun aCustomDefaultStaysWhenOfficialBuildsAreReplaced() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        val mine = "DroidDeck-Proton 11-11.1-mine"
        listOf(mine, "DroidDeck-Proton 11-11.4", "DroidDeck-Proton 11-11.5").forEach { installTool(tools, it) }
        recordInstalls("DroidDeck-Proton 11-11.4", "DroidDeck-Proton 11-11.5")
        val compat = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat").apply { deleteRecursively(); mkdirs() }
        File(compat, "state.json").writeText(JSONObject().put("default", mine)
            .put("tools", JSONArray().put(JSONObject().put("name", mine).put("dir", mine).put("valve", false))).toString())
        ProtonExtras.tidy(context)
        assertEquals(setOf(mine, "DroidDeck-Proton 11-11.5"), tools.list()?.toSet())
        assertEquals(false to mine, ProtonDefault.defaultChoice(context))
        assertFalse(File(compat, "request.json").exists())
    }

    @Test
    fun aLinkedBuildFolderIsNeitherReplacedNorFollowed() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        installTool(tools, "DroidDeck-Proton 11-11.5")
        val outside = installTool(temp.newFolder("linked"), "build")
        val link = File(tools, "DroidDeck-Proton 11-11.4").toPath()
        java.nio.file.Files.createSymbolicLink(link, outside.toPath())
        recordInstalls("DroidDeck-Proton 11-11.4", "DroidDeck-Proton 11-11.5")
        assertTrue(ProtonExtras.untidy(context).isEmpty())
        ProtonExtras.tidy(context)
        assertTrue(java.nio.file.Files.isSymbolicLink(link))
        assertTrue(File(outside, "proton").isFile)
        java.nio.file.Files.delete(link)
    }

    @Test
    fun aSavedSessionKeepsOlderBuildsUntilItIsGone() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        installTool(tools, "DroidDeck-Proton 11-11.4")
        installTool(tools, "DroidDeck-Proton 11-11.5")
        installTool(tools, "DroidDeck-Bionic-12.8-r3")
        installTool(tools, "DroidDeck-Bionic-12.8-r5")
        recordInstalls("DroidDeck-Proton 11-11.4", "DroidDeck-Proton 11-11.5", "DroidDeck-Bionic-12.8-r3", "DroidDeck-Bionic-12.8-r5")
        val slot = File(SessionSnapshots.hostDir(context), "fA").apply {
            mkdirs()
            File(this, "set").writeText("saved")
            File(this, "meta.json").writeText(JSONObject().put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT).put("savedAt", 1L).toString())
        }
        try {
            assertTrue(ProtonExtras.heldBySave(context))
            ProtonExtras.tidy(context)
            assertEquals(listOf("DroidDeck-Proton 11-11.4", "DroidDeck-Proton 11-11.5"), ProtonExtras.installedAll(context, tool("droiddeck")))
            assertEquals(listOf("DroidDeck-Bionic-12.8-r3", "DroidDeck-Bionic-12.8-r5"), ProtonExtras.installedAll(context, tool("bionic")))
            assertEquals(setOf("DroidDeck-Proton 11-11.4", "DroidDeck-Bionic-12.8-r3"), ProtonExtras.untidy(context))
        } finally {
            slot.deleteRecursively()
        }
        assertFalse(ProtonExtras.heldBySave(context))
        ProtonExtras.tidy(context)
        assertEquals(listOf("DroidDeck-Proton 11-11.5"), ProtonExtras.installedAll(context, tool("droiddeck")))
        // a Bionic update made while the session was saved is tidied as well
        assertEquals(listOf("DroidDeck-Bionic-12.8-r5"), ProtonExtras.installedAll(context, tool("bionic")))
        assertTrue(ProtonExtras.untidy(context).isEmpty())
    }

    @Test
    fun droidDeckProtonIsFetchedWhenMissingUnlessTheUserRemovedIt() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        File(context.filesDir, "proton-latest.json").writeText(
            """{"droiddeck":{"tag":"DroidDeck-Proton-11-11.4","at":1},"ge":{"tag":"GE-Proton11-7","at":1}}""")
        ProtonExtras.setDeclined(context, false)
        assertEquals("DroidDeck-Proton-11-11.4", ProtonExtras.missing(context, tool("droiddeck")))
        assertNull(ProtonExtras.missing(context, tool("ge")))
        ProtonExtras.setDeclined(context, true)
        assertNull(ProtonExtras.missing(context, tool("droiddeck")))
        ProtonExtras.setDeclined(context, false)
        installTool(tools, "DroidDeck-Proton 11-11.2")
        assertNull(ProtonExtras.missing(context, tool("droiddeck")))
        assertEquals("DroidDeck-Proton-11-11.4", ProtonExtras.update(context, tool("droiddeck")))
    }

    @Test
    fun laterPagesAreReadOnlyUntilAStableBaselineIsFound() {
        val tool = tool("droiddeck")
        val pages = mapOf(
            1 to JSONArray().apply { repeat(15) { put(droiddeckRelease("11-12.${10 - it}", prerelease = true)) } },
            2 to JSONArray().put(droiddeckRelease("11-12.8")),
            3 to JSONArray().put(droiddeckRelease("11-12.7")),
        )
        val asked = mutableListOf<Int>()
        val all = ProtonExtras.releases(tool) { asked += it; pages[it] ?: JSONArray() }!!
        assertEquals(listOf(1, 2), asked)
        assertEquals("DroidDeck-Proton-11-12.8", ProtonExtras.pickAsset(tool, all)!!.tag)

        asked.clear()
        ProtonExtras.releases(tool) { asked += it; pages.getValue(2) }
        assertEquals(listOf(1), asked)

        asked.clear()
        assertEquals(0, ProtonExtras.releases(tool) { asked += it; JSONArray() }!!.length())
        assertEquals(listOf(1), asked)
        assertNull(ProtonExtras.releases(tool) { null })

        asked.clear()
        assertNull(ProtonExtras.releases(tool) { page ->
            asked += page
            if (page == 1) JSONArray().apply { repeat(15) { put(droiddeckRelease("11-12.${10 - it}", prerelease = true)) } } else null
        })
        assertEquals(listOf(1, 2), asked)
    }

    @Test
    fun anOldTestButtonInstallRemainsAUsableInstalledBuild() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val installed = installTool(tools, "DroidDeck-Proton 11-12.9")
        val releases = File(context.filesDir, "proton-extras.json")
        releases.writeText(JSONObject().put(installed.name, "DroidDeck-Proton-11-12.9").toString())
        assertEquals(listOf(installed.name), ProtonExtras.installedAll(context, tool("droiddeck")))
        assertEquals(listOf("DroidDeck-Proton-11-12.9"), ProtonExtras.installedTags(context, tool("droiddeck")))
    }

    @Test
    fun malformedReleaseEntriesAreSkipped() {
        val releases = JSONArray("[null, 5, {\"tag_name\": \"x\", \"assets\": [null]}]").put(droiddeckRelease("11-12.8"))
        assertEquals("DroidDeck-Proton-11-12.8", ProtonExtras.pickAsset(tool("droiddeck"), releases)!!.tag)
        assertNull(ProtonExtras.pickAsset(tool("droiddeck"), JSONArray("[null]")))
    }

    @Test
    fun failedOrPartialReleaseFetchDoesNotPretendMissingBuildsAreGone() {
        val tool = tool("droiddeck")
        assertNull(ProtonExtras.releasesForRemoval(tool) { null })
        val asked = mutableListOf<Int>()
        val result = ProtonExtras.releasesForRemoval(tool) { page ->
            asked += page
            if (page == 1) JSONArray().apply { repeat(15) { put(droiddeckRelease("11-12.${10 - it}", prerelease = true)) } } else null
        }
        assertNull(result)
        assertEquals(listOf(1, 2), asked)
    }

    @Test
    fun aShortReleasePageCompletesTheRemovalLookup() {
        val asked = mutableListOf<Int>()
        val result = ProtonExtras.releasesForRemoval(tool("droiddeck")) { page ->
            asked += page
            JSONArray().put(droiddeckRelease("11-12.8", prerelease = true))
        }
        assertTrue(result!!.complete)
        assertEquals(listOf(1), asked)
    }

    @Test
    fun interruptedDeleteStillHidesTheRemovedBuildAndTidyReclaimsIt() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        installTool(tools, "DroidDeck-Proton 11-14.2")
        installTool(tools, "DroidDeck-Proton 11-14.5")
        val original = File(context.filesDir, "components/originals/DroidDeck-Proton_11-14.2/dxvk.wcp").apply {
            parentFile?.mkdirs(); writeText("x")
        }
        var seenDoomed: File? = null
        assertTrue(ProtonExtras.deleteTool(context, "DroidDeck-Proton 11-14.2") { doomed -> seenDoomed = doomed })
        val trash = File(tools, ProtonExtras.REMOVED)
        assertEquals(File(trash, "DroidDeck-Proton 11-14.2"), seenDoomed)
        assertTrue(seenDoomed!!.isDirectory)
        assertFalse(File(tools, "DroidDeck-Proton 11-14.2").exists())
        assertFalse(original.exists())
        assertEquals(listOf("DroidDeck-Proton 11-14.5"), ProtonExtras.installedAll(context, tool("droiddeck")))

        ProtonExtras.tidy(context)
        assertFalse(trash.exists())
    }

    @Test
    fun deleteToolAndTidyDoNothingWhileASessionIsRunning() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        tools.deleteRecursively()
        val build = installTool(tools, "DroidDeck-Proton 11-14.2")
        val trash = File(tools, "${ProtonExtras.REMOVED}/stale").apply { mkdirs() }
        SessionState.running = true
        try {
            assertFalse(ProtonExtras.deleteTool(context, build.name))
            assertTrue(build.isDirectory)
            ProtonExtras.tidy(context)
            assertTrue(trash.isDirectory)
        } finally {
            SessionState.running = false
        }
        ProtonExtras.tidy(context)
        assertFalse(File(tools, ProtonExtras.REMOVED).exists())
    }

    @Test
    fun cleanRemovedStopsWhenCancelledAndLeavesRestForNextCleanup() {
        val tools = temp.newFolder("tools")
        val stale = File(tools, "${ProtonExtras.REMOVED}/stale").apply { mkdirs() }
        val files = listOf(
            File(stale, "a"),
            File(stale, "b"),
            File(stale, "c"),
            File(stale, "nested/d").apply { parentFile?.mkdirs() },
        ).onEach { it.writeText("x") }

        ProtonExtras.cleanRemoved(tools) { true }
        assertTrue(files.all { it.isFile })

        var checks = 0
        ProtonExtras.cleanRemoved(tools) { ++checks > 12 }
        assertTrue(File(tools, ProtonExtras.REMOVED).exists())
        assertTrue(files.any { !it.exists() })
        assertTrue(files.any { it.isFile })

        ProtonExtras.cleanRemoved(tools)
        assertFalse(File(tools, ProtonExtras.REMOVED).exists())
    }

    @Test
    fun stalePrefetchedAssetIsRejectedWhenCachedLatestIsNewer() {
        val context = RuntimeEnvironment.getApplication()
        val droiddeck = tool("droiddeck")
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        val sha = "ab".repeat(32)
        val oldArchive = File(downloads, "${droiddeck.id}-DroidDeck-Proton-11-7.5-aarch64.tar.gz").apply {
            writeText("cached-tarball")
        }
        val oldAsset = ProtonExtras.Asset(
            tag = "DroidDeck-Proton-11-7.5",
            name = "DroidDeck-Proton-11-7.5-aarch64.tar.gz",
            url = "https://example.test/old.tar.gz",
            sha512 = null,
            size = oldArchive.length(),
            sha256 = sha,
        )
        try {
            File(context.filesDir, "proton-latest.json").writeText(
                """{"droiddeck":{"tag":"DroidDeck-Proton-11-7.5","at":1}}""",
            )
            ProtonExtras.rememberPrefetch(droiddeck.id, oldAsset, oldArchive)
            assertEquals(oldAsset, ProtonExtras.usablePrefetch(context, droiddeck, downloads))

            File(context.filesDir, "proton-latest.json").writeText(
                """{"droiddeck":{"tag":"DroidDeck-Proton-11-7.6","at":2}}""",
            )
            assertNull(ProtonExtras.usablePrefetch(context, droiddeck, downloads))
        } finally {
            ProtonExtras.clearPrefetch()
            oldArchive.delete()
        }
    }

    @Test
    fun withdrawnPrefetchedBuildIsRejectedAfterLowerOrEmptyDiscovery() {
        val context = RuntimeEnvironment.getApplication()
        val own = tool("droiddeck")
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        val sha8 = "a".repeat(64)
        val sha7 = "b".repeat(64)
        val name8 = "DroidDeck-Proton-11-8-aarch64.tar.gz"
        val name7 = "DroidDeck-Proton-11-7-aarch64.tar.gz"
        val archive8 = File(downloads, "${own.id}-$name8").apply { writeText("tar-8") }
        fun rel(tag: String, name: String, sha: String) =
            JSONArray().put(release(tag, asset(name, "sha256:$sha").put("size", archive8.length())))
        try {
            val picked8 = ProtonExtras.newestAsset(context, own) { rel("DroidDeck-Proton-11-8", name8, sha8) }!!
            File(context.filesDir, "proton-latest.json").writeText("""{"droiddeck":{"tag":"DroidDeck-Proton-11-8","at":1}}""")
            ProtonExtras.rememberPrefetch(own.id, picked8, archive8)
            assertEquals(picked8, ProtonExtras.usablePrefetch(context, own, downloads))

            ProtonExtras.newestAsset(context, own) { rel("DroidDeck-Proton-11-7", name7, sha7) }
            assertNull(ProtonExtras.usablePrefetch(context, own, downloads))

            ProtonExtras.newestAsset(context, own) { rel("DroidDeck-Proton-11-8", name8, sha8) }
            ProtonExtras.rememberPrefetch(own.id, picked8, archive8)
            assertEquals(picked8, ProtonExtras.usablePrefetch(context, own, downloads))

            ProtonExtras.newestAsset(context, own) { JSONArray() }
            assertNull(ProtonExtras.usablePrefetch(context, own, downloads))
        } finally {
            ProtonExtras.clearPrefetch()
            archive8.delete()
            File(context.filesDir, "proton-assets.json").delete()
            File(context.filesDir, "proton-latest.json").delete()
        }
    }

    @Test
    fun checkLatestInvalidatesWithdrawnPrefetchEvenWhenTagChangedDuringCheck() {
        val context = RuntimeEnvironment.getApplication()
        val own = tool("droiddeck")
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        val sha8 = "c".repeat(64)
        val name8 = "DroidDeck-Proton-11-8-aarch64.tar.gz"
        val archive8 = File(downloads, "${own.id}-$name8").apply { writeText("tar-8") }
        val rel8 = JSONArray().put(release("DroidDeck-Proton-11-8", asset(name8, "sha256:$sha8").put("size", archive8.length())))
        try {
            File(context.filesDir, "proton-latest.json").writeText("""{"droiddeck":{"tag":"DroidDeck-Proton-11-7","at":1}}""")
            var prefetched = false
            assertTrue(ProtonExtras.checkLatest(context, force = true, now = 10_000_000L) { t ->
                if (!prefetched) {
                    prefetched = true
                    val picked8 = ProtonExtras.newestAsset(context, own) { rel8 }!!
                    File(context.filesDir, "proton-latest.json").writeText("""{"droiddeck":{"tag":"DroidDeck-Proton-11-8","at":2}}""")
                    ProtonExtras.rememberPrefetch(own.id, picked8, archive8)
                }
                if (t.id == own.id) JSONArray() else null
            })
            assertNull(ProtonExtras.usablePrefetch(context, own, downloads))

            File(context.filesDir, "proton-latest.json").writeText("""{"droiddeck":{"tag":"DroidDeck-Proton-11-7","at":1}}""")
            assertTrue(ProtonExtras.checkLatest(context, force = true, now = 20_000_000L) { t ->
                if (t.id == own.id) {
                    val picked8 = ProtonExtras.newestAsset(context, own) { rel8 }!!
                    File(context.filesDir, "proton-latest.json").writeText("""{"droiddeck":{"tag":"DroidDeck-Proton-11-8","at":3}}""")
                    ProtonExtras.rememberPrefetch(own.id, picked8, archive8)
                    JSONArray()
                } else {
                    null
                }
            })
            assertEquals("DroidDeck-Proton-11-8", ProtonExtras.cachedLatest(context, own))
            assertNull(ProtonExtras.usablePrefetch(context, own, downloads))
        } finally {
            ProtonExtras.clearPrefetch()
            archive8.delete()
            File(context.filesDir, "proton-assets.json").delete()
            File(context.filesDir, "proton-latest.json").delete()
        }
    }

    @Test
    fun theLastKnownBuildIsUsedWhileGitHubRefusesToAnswer() {
        val context = RuntimeEnvironment.getApplication()
        val digest = "sha256:" + "a".repeat(64)
        val releases = JSONArray().put(release("DroidDeck-Proton-11-8", asset("DroidDeck-Proton-11-8-aarch64.tar.gz", digest)))
        val own = tool("droiddeck")

        assertNull(ProtonExtras.newestAsset(context, own) { null })
        val fresh = ProtonExtras.newestAsset(context, own) { releases }!!
        assertEquals("a".repeat(64), fresh.sha256)
        assertEquals(fresh, ProtonExtras.newestAsset(context, own) { null })
        assertEquals("a finished download still installs while GitHub refuses", fresh.tag, ProtonExtras.missing(context, own) { false })
        assertNull(ProtonExtras.newestAsset(context, tool("ge")) { null })
    }

    @Test
    fun aRememberedBuildIsDroppedWhenALaterAnswerContradictsIt() {
        val context = RuntimeEnvironment.getApplication()
        val digest = "sha256:" + "a".repeat(64)
        val own = tool("droiddeck")
        fun build(n: Int) = JSONArray().put(release("DroidDeck-Proton-11-$n", asset("DroidDeck-Proton-11-$n-aarch64.tar.gz", digest)))

        ProtonExtras.newestAsset(context, own) { build(8) }
        ProtonExtras.settleLatest(context, own, "DroidDeck-Proton-11-9")
        assertNull("a newer build is already known", ProtonExtras.newestAsset(context, own) { null })
        assertEquals("DroidDeck-Proton-11-9", ProtonExtras.newestAsset(context, own) { build(9) }!!.tag)
        assertEquals("DroidDeck-Proton-11-9", ProtonExtras.newestAsset(context, own) { null }!!.tag)
        assertNull(ProtonExtras.newestAsset(context, own) { JSONArray() })
        assertNull("GitHub answered that there is no build", ProtonExtras.newestAsset(context, own) { null })
    }

    @Test
    fun onlyAPartialOfTheWantedBuildIsResumedSoon() {
        val context = RuntimeEnvironment.getApplication()
        val own = tool("droiddeck")
        val name = "DroidDeck-Proton-11-8-aarch64.tar.gz"
        ProtonExtras.newestAsset(context, own) { JSONArray().put(release("DroidDeck-Proton-11-8", asset(name, "sha256:" + "a".repeat(64)))) }
        val downloads = File(context.filesDir, "proton-downloads").apply { mkdirs() }
        File(downloads, "droiddeck-DroidDeck-Proton-11-7-aarch64.tar.gz.resume.properties").writeText("x")
        assertFalse(ProtonExtras.partlyDownloaded(context, own, "DroidDeck-Proton-11-8"))
        File(downloads, "droiddeck-$name.resume.properties").writeText("x")
        assertTrue(ProtonExtras.partlyDownloaded(context, own, "DroidDeck-Proton-11-8"))
        assertFalse(ProtonExtras.partlyDownloaded(context, own, "DroidDeck-Proton-11-9"))
    }

    @Test
    fun onlyOlderArchivesOfTheSameToolAreRemoved() {
        val downloads = temp.newFolder("proton-downloads")
        fun left(name: String) = File(downloads, name).apply { writeText("partial") }
        val current = left("droiddeck-DroidDeck-Proton-11-19.8-aarch64.tar.gz")
        val kept = listOf(
            current,
            left("${current.name}.resume.properties"),
            left("droiddeck-DroidDeck-Proton-11-19.10-aarch64.tar.gz"),
            left("droiddeck-DroidDeck-Proton-11-19.10-aarch64.tar.gz.resume.properties"),
            left("droiddeck-DroidDeck-Proton-exp-1-DroidDeck-Proton-exp-1-aarch64.tar.gz"),
            left("droiddeck-wine-test-DroidDeck-Proton-11-19.7-aarch64.tar.gz"),
            left("anticheat-DroidDeck-Proton-11-19.1-x86_64.tar.gz"),
            left("ge-GE-Proton11-18-aarch64.tar.gz"),
            left("cachyos-proton-cachyos-11.0-20261205-base-13-g2f3094db-arm64.tar.xz"),
        )
        val old = "droiddeck-DroidDeck-Proton-11-19.7-aarch64.tar.gz"
        val superseded = listOf(left(old), left("$old.resume.properties"), left("$old.resume.properties.tmp"))
        ProtonExtras.removeSuperseded(downloads, tool("droiddeck"), current)
        kept.forEach { assertTrue(it.name, it.exists()) }
        superseded.forEach { assertFalse(it.name, it.exists()) }
        ProtonExtras.removeSuperseded(downloads, tool("ge"), File(downloads, "ge-GE-Proton11-19-aarch64.tar.gz"))
        ProtonExtras.removeSuperseded(downloads, tool("cachyos"), File(downloads, "cachyos-proton-cachyos-12-arm64.tar.xz"))
        assertEquals(kept.dropLast(2).map { it.name }.toSet(), downloads.list()?.toSet())
    }
}
