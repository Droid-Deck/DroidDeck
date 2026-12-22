package com.droiddeck.launcher.session

import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.artifact.GitHubArtifacts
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
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection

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

    private fun withCustomRelease(
        archiveNames: List<String>,
        manifestPrefix: String? = null,
        block: (RepositorySources.Source) -> Unit,
    ) {
        val context = RuntimeEnvironment.getApplication()
        val source = RepositorySources.source("example/proton")
        ProtonExtras.saveSources(context, ProtonExtras.sources(context).map { it.copy(hidden = true) } + source)
        val sha = "a".repeat(64)
        val manifest = manifestPrefix?.let {
            JSONObject().put("schema", 1).put("component", "proton").put("variant", "custom")
                .put("name", "Custom Proton").put("prefix", it)
                .put("artifact", JSONObject().put("name", archiveNames.first()).put("size", 42)
                    .put("sha256", sha)).toString()
        }
        val assets = JSONArray()
        archiveNames.forEachIndexed { index, name ->
            assets.put(JSONObject().put("id", index + 1).put("name", name).put("size", 42)
                .put("digest", "sha256:$sha")
                .put("browser_download_url", GitHubArtifacts.releaseAssetUrl(source.repository, "v1", name)))
        }
        val manifestName = "droiddeck-component-proton.json"
        if (manifest != null) {
            val bytes = manifest.toByteArray()
            assets.put(JSONObject().put("id", 100).put("name", manifestName).put("size", bytes.size)
                .put("digest", "sha256:${RepositorySources.sha256(bytes)}")
                .put("browser_download_url", GitHubArtifacts.releaseAssetUrl(source.repository, "v1", manifestName)))
        }
        val catalog = JSONArray().put(JSONObject().put("id", 1).put("tag_name", "v1").put("assets", assets)).toString()
        val production = GitHubArtifacts.openConnection
        try {
            GitHubArtifacts.clearRateLimits()
            GitHubArtifacts.openConnection = { url ->
                val body = when (url.path) {
                    "/repos/${source.repository}" -> JSONObject().put("id", 123).put("full_name", source.repository).toString()
                    "/repositories/123/releases" -> catalog
                    "/${source.repository}/releases/download/v1/$manifestName" -> requireNotNull(manifest)
                    else -> error("Unexpected request: $url")
                }
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = 200
                    override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
                }
            }
            block(source)
        } finally {
            GitHubArtifacts.openConnection = production
            GitHubArtifacts.clearRateLimits()
        }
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
        assertEquals("droid-deck/droiddeck-proton", droiddeck.repo)
        assertTrue(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-7.5-aarch64.tar.gz"))
        assertTrue(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-8-aarch64.tar.xz"))
        assertFalse(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-7.5-aarch64.sha512sum"))
        assertFalse(droiddeck.assetPattern.containsMatchIn("DroidDeck-Proton-11-7.5-aarch64.build-info.json"))
        assertFalse(tool("cachyos").assetPattern.containsMatchIn("proton-cachyos-11.0-20261005-slr-x86_64.tar.xz"))
        val antiCheat = tool("anticheat")
        assertEquals(droiddeck.repo, antiCheat.repo)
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
        assertEquals(tool("droiddeck").repo, bionic.repo)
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
    fun sourceHashesDoNotChangeVersionOrderOrWhichOlderBuildIsRemoved() {
        val context = RuntimeEnvironment.getApplication()
        val directory = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val older = "GE-Proton11-7--dd-${"9a".repeat(32)}-${"8c".repeat(32)}"
        val newer = "GE-Proton11-7.1--dd-${"1b".repeat(32)}-${"2d".repeat(32)}"
        installTool(directory, older)
        installTool(directory, newer)
        assertEquals(listOf(11L, 7L), ProtonExtras.versionKey(older))
        assertEquals(listOf(older, newer), ProtonExtras.installedAll(context, tool("ge")))
        ProtonExtras.removeOlder(context, tool("ge"))
        assertFalse(File(directory, older).exists())
        assertTrue(File(directory, newer).isDirectory)
    }

    @Test
    fun truncatedPlacementNamesUseTheReleaseTagWhenKeepingTheNewestBuild() {
        val context = RuntimeEnvironment.getApplication()
        val directory = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val source = RepositorySources.source("owner/proton")
        val prefix = "P".repeat(60)
        val tool = ProtonExtras.Tool("custom", "Custom Proton", prefix, source.repository, Regex("a^"), source.id, "manifest")
        fun install(hash: Char, tag: String): File {
            val name = "${prefix.take(56)}--dd-${source.id}-${hash.toString().repeat(64)}-${"a".repeat(64)}"
            return installTool(directory, name).also {
                File(it, ".droiddeck-source.json").writeText(JSONObject().put("schema", 1).put("sourceId", source.id)
                    .put("toolId", tool.id).put("toolPrefix", prefix).put("tag", tag).toString())
            }
        }
        val older = install('f', "v1")
        val newer = install('0', "")
        File(context.filesDir, "proton-extras.json").writeText(JSONObject().put(newer.name, "v2").toString())
        assertTrue(ProtonExtras.versionKey(older.name).isEmpty())
        assertTrue(ProtonExtras.versionKey(newer.name).isEmpty())
        assertEquals(listOf("v1", "v2"), ProtonExtras.installedTags(context, tool))
        assertEquals(listOf(older.name, newer.name), ProtonExtras.installedAll(context, tool))
        assertEquals(newer.name, ProtonExtras.installed(context, tool))
        ProtonExtras.removeOlder(context, tool)
        assertFalse(older.exists())
        assertTrue(newer.isDirectory)
    }

    @Test
    fun adoptionPublishesTheReleaseTagToAndroidAndTheGuestOnlyForTheRegisteredTree() {
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val source = RepositorySources.source(tool("ge").repo)
        val selected = tool("ge").copy(sourceId = source.id)
        val update = ProtonExtras.Asset("v3", "GE-Proton-v3-aarch64.tar.gz", "", null, 42,
            "a".repeat(64), source.id, source.repository, 5L, 6L, 7L)
        val identity = ProtonExtras.placementIdentity(selected, update)
        val directory = installTool(tools, "GE-Proton11-aarch64--dd-$identity")
        File(directory, "compatibilitytool.vdf").writeText(
            """"compatibilitytools" { "compat_tools" { "GE--dd-$identity" { "from_oslist" "windows" } } }""")
        val receipt = File(directory, ".droiddeck-source.json")
        receipt.writeText(JSONObject().put("schema", 1).put("sourceId", source.id)
            .put("repository", source.repository).put("repositoryId", 5L).put("sha256", update.sha256)
            .put("toolId", selected.id).put("baseId", selected.baseId).put("toolPrefix", selected.prefix)
            .put("tag", "v1").toString())
        // Earlier versions recorded the newer tag only in Android's separate index.
        File(context.filesDir, "proton-extras.json").writeText(JSONObject().put(directory.name, "v2").toString())
        assertEquals(listOf("v2"), ProtonExtras.installedTags(context, selected))
        val before = receipt.readText()
        assertFalse(ProtonExtras.record(context, selected, directory.name, update.copy(sha256 = "b".repeat(64))))
        assertEquals(before, receipt.readText())
        val marker = File(directory, ".droiddeck-registration-pending").apply { createNewFile() }
        assertFalse(ProtonExtras.record(context, selected, directory.name, update))
        assertEquals(before, receipt.readText())
        assertTrue(marker.delete())

        assertTrue(ProtonExtras.record(context, selected, directory.name, update))
        val recorded = JSONObject(receipt.readText())
        assertEquals("v3", recorded.getString("tag"))
        assertEquals(update.releaseId, recorded.getLong("releaseId"))
        assertEquals(update.assetId, recorded.getLong("assetId"))
        assertEquals(update.sha256, recorded.getString("sha256"))
        assertEquals(listOf("v3"), ProtonExtras.installedTags(context, selected))
        assertEquals(directory.name, ProtonExtras.installed(context, selected))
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
    fun forcedRefreshReportsRateLimitAndKeepsLastGoodVersions() {
        val context = RuntimeEnvironment.getApplication()
        val latest = File(context.filesDir, "proton-latest.json")
        val cache = JSONObject().put("ge", JSONObject().put("tag", "GE-Proton11-7").put("at", 123L)).toString()
        latest.writeText(cache)
        val production = GitHubArtifacts.openConnection
        var calls = 0
        try {
            GitHubArtifacts.clearRateLimits()
            GitHubArtifacts.openConnection = { url ->
                calls++
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = 429
                }
            }
            val error = runCatching { ProtonExtras.checkLatest(context, force = true) }.exceptionOrNull()!!
            assertTrue(GitHubArtifacts.isRateLimited(error))
            assertEquals(1, calls)
            assertEquals(cache, latest.readText())
            assertEquals("GE-Proton11-7", ProtonExtras.cachedLatest(context, tool("ge")))
        } finally {
            GitHubArtifacts.openConnection = production
            GitHubArtifacts.clearRateLimits()
        }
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
    fun hiddenSourceStopsChecksButItsInstalledBuildRemainsVisible() {
        val context = RuntimeEnvironment.getApplication()
        val ge = tool("ge")
        val toolsDir = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        installTool(toolsDir, "GE-Proton11-7")
        val rows = ProtonExtras.sources(context).map {
            if (it.repository == ge.repo) it.copy(hidden = true) else it
        }
        assertEquals("", ProtonExtras.hiddenGuestTools(context))
        ProtonExtras.saveSources(context, rows)
        assertEquals("ge", ProtonExtras.hiddenGuestTools(context))
        assertTrue(ProtonExtras.availableTools(context).none { it.id == ge.id })
        assertEquals(listOf("GE-Proton11-7"), ProtonExtras.installedAll(context, ge))
    }

    @Test
    fun hidingOwnRepositoryStopsEveryGuestDownloadButKeepsInstalledAntiCheat() {
        val context = RuntimeEnvironment.getApplication()
        val toolsDir = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val installed = installTool(toolsDir, "DroidDeck-Proton-12-x86_64")
        installed.resolve("files/lib/wine/x86_64-unix").mkdirs()
        ProtonExtras.saveSources(context, ProtonExtras.sources(context).map {
            it.copy(hidden = it.id == ProtonExtras.ownSourceId)
        })
        val ids = setOf(ProtonExtras.OWN, ProtonExtras.ANTICHEAT, ProtonExtras.BIONIC)
        assertEquals(ids, ProtonExtras.hiddenGuestTools(context).split(':').toSet())
        assertTrue(ProtonExtras.availableTools(context).none { it.id in ids })
        assertEquals(installed.name, ProtonExtras.installed(context, tool(ProtonExtras.ANTICHEAT)))
        assertTrue(ProtonExtras.displayTools(context).any { it.id == ProtonExtras.ANTICHEAT })
    }

    @Test
    fun compatibleForkToolKeepsRepositoryIdentityInItsRow() {
        val context = RuntimeEnvironment.getApplication()
        val custom = RepositorySources.source("wallentx/proton-ge-custom")
        ProtonExtras.saveSources(context, ProtonExtras.sources(context) + custom)
        val id = "${custom.id.take(12)}-ge"
        File(context.filesDir, "proton-latest.json").writeText(JSONObject()
            .put(id, JSONObject().put("tag", "GE-Proton11-8").put("at", 1L)
                .put("sourceId", custom.id).put("baseId", "ge").put("name", "wallentx/proton-ge-custom · GE-Proton"))
            .toString())
        val fork = ProtonExtras.availableTools(context).single { it.id == id }
        assertEquals("wallentx/proton-ge-custom", fork.repo)
        assertTrue(fork.name.contains(fork.repo))
    }

    @Test
    fun customGeRefreshReclassifiesTheRecentWrongSiblingWhenAnotherVariantIsDue() {
        withCustomRelease(listOf("GE-Proton11-7-aarch64.tar.gz")) { source ->
            val context = RuntimeEnvironment.getApplication()
            val wrongId = "${source.id.take(12)}-droiddeck"
            val now = System.currentTimeMillis() + ProtonExtras.CHECK_EVERY_MS
            File(context.filesDir, "proton-latest.json").writeText(JSONObject()
                .put(wrongId, JSONObject().put("tag", "v1").put("at", now - 60_000)
                    .put("sourceId", source.id).put("baseId", "droiddeck"))
                .toString())
            assertTrue(ProtonExtras.checkLatest(context, force = false, now = now))
            val row = ProtonExtras.availableTools(context).single()
            assertEquals("ge", row.baseId)
            assertEquals("GE-Proton", row.prefix)
            assertEquals(source.id, row.sourceId)
            assertFalse(JSONObject(File(context.filesDir, "proton-latest.json").readText()).has(wrongId))
        }
    }

    @Test
    fun customDroidDeckReleaseExposesOnlyTheDroidDeckInstallPrefix() {
        withCustomRelease(listOf("DroidDeck-Proton-11-7.5-aarch64.tar.xz")) {
            val context = RuntimeEnvironment.getApplication()
            assertTrue(ProtonExtras.checkLatest(context, force = true))
            val row = ProtonExtras.availableTools(context).single()
            assertEquals("droiddeck", row.baseId)
            assertEquals("DroidDeck-Proton", row.prefix)
        }
    }

    @Test
    fun customCachyosReleaseKeepsTheArm64Variant() {
        withCustomRelease(listOf("proton-cachyos-11.0-20261005-slr-x86_64.tar.xz",
                "proton-cachyos-11.0-20261005-slr-arm64.tar.xz")) {
            val context = RuntimeEnvironment.getApplication()
            assertTrue(ProtonExtras.checkLatest(context, force = true))
            val row = ProtonExtras.availableTools(context).single()
            assertEquals("cachyos", row.baseId)
            assertEquals("proton-cachyos", row.prefix)
        }
    }

    @Test
    fun customArchiveWithoutAKnownProducerOrManifestIsNotOffered() {
        withCustomRelease(listOf("custom-aarch64.tar.gz", "custom-arm64.tar.xz", "GE-Proton11-7-x86_64.tar.gz")) {
            val context = RuntimeEnvironment.getApplication()
            assertTrue(ProtonExtras.checkLatest(context, force = true))
            assertTrue(ProtonExtras.availableTools(context).isEmpty())
        }
    }

    @Test
    fun customSourceWithoutAMatchingAssetStillHonorsTheCheckInterval() {
        withCustomRelease(listOf("custom-arm64.tar.gz")) {
            val context = RuntimeEnvironment.getApplication()
            val transport = GitHubArtifacts.openConnection
            var calls = 0
            GitHubArtifacts.openConnection = { url ->
                calls++
                transport(url)
            }
            val now = 1_900_000_000_000L
            assertTrue(ProtonExtras.checkLatest(context, force = true, now = now))
            val firstCalls = calls
            assertTrue(firstCalls > 0)
            assertFalse(ProtonExtras.checkLatest(context, now = now + 30 * 60_000L))
            assertEquals(firstCalls, calls)
            assertTrue(ProtonExtras.availableTools(context).isEmpty())
        }
    }

    @Test
    fun customManifestIdentityTakesPrecedenceOverTheArchiveName() {
        withCustomRelease(listOf("GE-Proton11-7-aarch64.tar.gz"), manifestPrefix = "Custom-Proton") { source ->
            val context = RuntimeEnvironment.getApplication()
            val oldId = "${source.id.take(12)}-ge"
            val installed = installTool(File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d"),
                "GE-Proton11-6")
            File(installed, ".droiddeck-source.json").writeText(JSONObject()
                .put("sourceId", source.id).put("toolId", oldId).put("baseId", "ge")
                .put("toolPrefix", "GE-Proton").put("toolName", "Old GE-Proton")
                .put("repository", source.repository).toString())
            assertTrue(ProtonExtras.checkLatest(context, force = true))
            val row = ProtonExtras.availableTools(context).single()
            assertEquals("manifest", row.baseId)
            assertEquals("Custom Proton", row.name)
            assertEquals("Custom-Proton", row.prefix)
            ProtonExtras.saveSources(context, ProtonExtras.sources(context).map { it.copy(hidden = true) })
            assertTrue(ProtonExtras.availableTools(context).isEmpty())
            val installedRow = ProtonExtras.displayTools(context).single()
            assertEquals(oldId, installedRow.id)
            assertEquals(listOf(installed.name), ProtonExtras.installedAll(context, installedRow))
        }
    }

    @Test
    fun aFreshManifestDefinesThePrefixAndDoesNotReuseAnotherToolsPlacement() {
        val tool = ProtonExtras.Tool("source-ge", "Old label", "Old-Proton", "example/proton", Regex("a^"))
        val asset = ProtonExtras.Asset("v1", "archive.tar.gz", "https://example.invalid/archive.tar.gz", null, 42,
            "b".repeat(64), "a".repeat(64), "example/proton", toolName = "New label", toolPrefix = "New-Proton")
        val selected = ProtonExtras.selectedTool(tool, asset)
        assertEquals("New-Proton", selected.prefix)
        assertEquals("New label", selected.name)
        val plain = ProtonExtras.placementIdentity(selected, asset)
        val manifest = ProtonExtras.placementIdentity(selected.copy(id = "source-manifest", baseId = "manifest"), asset)
        assertFalse(plain == manifest)
        assertEquals(ProtonExtras.versionKey("New-Proton-11--dd-$plain"), ProtonExtras.versionKey("New-Proton-11--dd-$manifest"))
    }

    @Test
    fun adoptedPlacementRequiresTheExactSourceReceiptAndToolIdentity() {
        val context = RuntimeEnvironment.getApplication()
        val sourceId = "a".repeat(64)
        val sha256 = "b".repeat(64)
        val tool = ProtonExtras.Tool("custom", "Custom Proton", "Custom-Proton", "example/proton",
            Regex("a^"), sourceId, "manifest")
        val asset = ProtonExtras.Asset("v1", "custom-aarch64.tar.gz", "https://example.invalid/custom.tar.gz",
            null, 42, sha256, sourceId, "example/proton", 1, 2, 3, tool.name, tool.prefix)
        val directory = "Custom-Proton--dd-$sourceId-$sha256"
        val installed = installTool(File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d"), directory)
        File(installed, "compatibilitytool.vdf").writeText(
            "\"compatibilitytools\" { \"compat_tools\" { \"Custom-Proton--dd-$sourceId-$sha256\" { \"install_path\" \".\" } } }")
        val receipt = File(installed, ".droiddeck-source.json")
        receipt.writeText(JSONObject().put("schema", 1).put("sourceId", sourceId).put("sha256", sha256)
            .put("toolId", tool.id).put("baseId", tool.baseId).put("toolPrefix", tool.prefix).toString())

        assertTrue(ProtonExtras.adoptedPlacementMatches(context, directory, tool, asset))

        val manifest = File(installed, "toolmanifest.vdf")
        val originalManifest = manifest.readText()
        val wrapper = File(installed, "droiddeck-proton-wrap").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        manifest.writeText("\"manifest\" { \"commandline\" \"/${wrapper.name} %verb%\" }")
        assertFalse(ProtonExtras.adoptedPlacementMatches(context, directory, tool, asset))
        val backup = File(installed, "toolmanifest.vdf.droiddeck-orig").apply { writeText(manifest.readText()) }
        assertFalse(ProtonExtras.adoptedPlacementMatches(context, directory, tool, asset))
        backup.writeText(originalManifest)
        assertTrue(ProtonExtras.adoptedPlacementMatches(context, directory, tool, asset))

        receipt.writeText(JSONObject(receipt.readText()).put("toolId", "other").toString())
        assertFalse(ProtonExtras.adoptedPlacementMatches(context, directory, tool, asset))
        assertTrue(installed.isDirectory)
    }

    @Test
    fun hiddenSourceReceiptsRemainRetryableAcrossLegacyAndPrivatePlacementLayouts() {
        val context = RuntimeEnvironment.getApplication()
        val repo = RepositorySources.source("example/private-proton")
        ProtonExtras.saveSources(context, ProtonExtras.sources(context) + repo)
        val generation = ProtonExtras.sourceGeneration(context)
        RepositorySources.bind(context, ProtonExtras.SOURCE_SCOPE, ProtonExtras.sourceBuiltIns(), repo, 77, generation)
        ProtonExtras.saveSources(context, ProtonExtras.sources(context).map { it.copy(hidden = true) })
        val source = ProtonExtras.sources(context).single { it.id == repo.id }
        val tool = ProtonExtras.Tool("custom", "Custom Proton", "Custom-Proton", source.repository,
            Regex("a^"), source.id, "manifest")
        val asset = ProtonExtras.Asset("v1", "build.tar.gz", "", null, 42, "b".repeat(64),
            source.id, source.repository, 77, 2, 3, tool.name, tool.prefix)
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val identity = "${source.id}-${asset.sha256}"
        val name = "${tool.prefix}--dd-$identity"
        val legacy = installTool(tools, name)
        val descriptor = """"compatibilitytools" { "compat_tools" { "custom--dd-$identity" { "from_oslist" "windows" } } }"""
        legacy.resolve("compatibilitytool.vdf").delete()
        legacy.resolve(".droiddeck-registration-pending").createNewFile()
        legacy.resolve(".droiddeck-compatibilitytool-pending").writeText(descriptor)
        legacy.resolve(".droiddeck-source.json").writeText(JSONObject().put("schema", 1)
            .put("sourceId", source.id).put("repository", source.repository).put("repositoryId", 77)
            .put("toolId", tool.id).put("baseId", tool.baseId).put("toolName", tool.name)
            .put("toolPrefix", tool.prefix).put("sha256", asset.sha256).put("tag", asset.tag).toString())

        assertTrue(ProtonExtras.adoptedPlacementMatches(context, name, tool, asset))
        assertTrue(ProtonExtras.installedAll(context, tool).isEmpty())
        val staged = File(File(tools, ProtonExtras.PENDING_DIR).apply { mkdirs() }, name)
        assertTrue(legacy.renameTo(staged))
        assertTrue(ProtonExtras.adoptedPlacementMatches(context, name, tool, asset))
        assertTrue(staged.resolve(".droiddeck-compatibilitytool-pending").renameTo(staged.resolve("compatibilitytool.vdf")))
        assertTrue(staged.resolve(".droiddeck-registration-pending").delete())
        assertTrue(ProtonExtras.availableTools(context).isEmpty())
        assertEquals(tool.id, ProtonExtras.displayTools(context).single().id)
        assertTrue(ProtonExtras.adoptedPlacementMatches(context, name, tool, asset))
        assertTrue(ProtonExtras.installedAll(context, tool).isEmpty())
        assertTrue(ProtonExtras.commitRegistration(
            context, tool, staged, true, ProtonExtras.sourceGeneration(context), source, asset,
        ) { false })
        assertTrue(ProtonExtras.installedAll(context, tool).isEmpty())
        val retry = requireNotNull(ProtonExtras.pendingPlacement(context, tool))
        assertTrue(retry.source.hidden)
        assertEquals(name, retry.directory)
        assertTrue(ProtonExtras.publishAndRecord(
            context, retry.selected, retry.directory, retry.asset, retry.sourceGeneration, retry.source, null,
        ) { true })
        assertEquals(listOf(name), ProtonExtras.installedAll(context, tool))
    }

    @Test
    fun invalidCustomManifestDoesNotFallBackToAConflictingFilenameIdentity() {
        withCustomRelease(listOf("GE-Proton11-7-aarch64.tar.gz"), manifestPrefix = "../Invalid") {
            val context = RuntimeEnvironment.getApplication()
            assertTrue(runCatching { ProtonExtras.checkLatest(context, force = true) }.isFailure)
            assertTrue(ProtonExtras.availableTools(context).isEmpty())
        }
    }

    @Test
    fun invalidCustomManifestPreservesTheEntireLastGoodSourceCache() {
        withCustomRelease(listOf("GE-Proton11-7-aarch64.tar.gz"), manifestPrefix = "../Invalid") { source ->
            val context = RuntimeEnvironment.getApplication()
            val id = "${source.id.take(12)}-ge"
            val latest = File(context.filesDir, "proton-latest.json")
            val previous = JSONObject().put(id, JSONObject().put("tag", "GE-Proton11-6").put("at", 1L)
                .put("sourceId", source.id).put("baseId", "ge").put("prefix", "GE-Proton"))
                .toString()
            latest.writeText(previous)
            assertTrue(runCatching { ProtonExtras.checkLatest(context, force = true) }.isFailure)
            assertEquals(previous, latest.readText())
            val row = ProtonExtras.availableTools(context).single()
            assertEquals(id, row.id)
            assertEquals("GE-Proton11-6", ProtonExtras.cachedLatest(context, row))
        }
    }

    @Test
    fun receiptToolIdentityOwnsInstallEvenWhenItsPrefixChanges() {
        val directory = temp.newFolder("receipt-tools")
        val installed = installTool(directory, "Foo-Proton-1--dd-${"a".repeat(64)}-${"b".repeat(64)}")
        File(installed, ".droiddeck-source.json").writeText(JSONObject()
            .put("sourceId", "source-1").put("toolId", "manifest-one").toString())
        val owner = ProtonExtras.Tool("manifest-one", "One", "Bar-Proton", "owner/proton", Regex("a^"), "source-1", "manifest")
        val sibling = ProtonExtras.Tool("known-one", "Known", "Foo-Proton", "owner/proton", Regex("a^"), "source-1", "ge")
        assertEquals(listOf(installed.name), ProtonExtras.installedIn(directory, owner))
        assertTrue(ProtonExtras.installedIn(directory, sibling).isEmpty())
    }

    @Test fun tidyMovesAnExplicitOfficialRequestAcrossSourceQualifiedBuilds() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        val dirs = File(root, "root/.local/share/Steam/compatibilitytools.d")
        val official = tool(ProtonExtras.OWN)
        val source = RepositorySources.source(official.repo)
        fun build(version: Int): File {
            val digest = version.toString().repeat(64)
            val dir = installTool(dirs, "${official.prefix}-v$version--dd-${source.id}-$digest")
            dir.resolve(".droiddeck-source.json").writeText(JSONObject()
                .put("schema", 1).put("sourceId", source.id).put("repository", source.repository)
                .put("sha256", digest).put("toolId", official.id).put("baseId", official.baseId)
                .put("toolPrefix", official.prefix).put("tag", "v$version").toString())
            return dir
        }
        val old = build(1)
        val newest = build(2)
        val request = File(root, "root/.local/share/droiddeck-compat/request.json")
        request.parentFile!!.mkdirs()
        request.writeText(JSONObject().put("seq", 1).put("valve", false).put("dir", old.name).toString())
        ProtonExtras.tidy(context)
        assertFalse(old.exists())
        assertEquals(false to newest.name, ProtonDefault.defaultChoice(context))
    }

    @Test fun tidyMovesTheSavedDefaultForEveryReplaceableForkFamily() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        val dirs = File(root, "root/.local/share/Steam/compatibilitytools.d")
        val request = File(root, "root/.local/share/droiddeck-compat/request.json")
        request.parentFile!!.mkdirs()
        File(root, "root/.local/share/droiddeck-components").mkdirs()
        val source = RepositorySources.source("example/proton")
        for (family in listOf(ProtonExtras.OWN, ProtonExtras.ANTICHEAT, ProtonExtras.BIONIC)) {
            fun build(version: Int): File {
                val digest = version.toString().repeat(64)
                val name = "Fork-$family-v$version--dd-${source.id}-$digest"
                return installTool(dirs, name).also { path ->
                    File(path, ".droiddeck-source.json").writeText(JSONObject()
                        .put("schema", 1).put("sha256", digest)
                        .put("sourceId", source.id).put("repository", source.repository)
                        .put("toolId", "fork-$family").put("baseId", family)
                        .put("toolPrefix", "Fork-$family").put("tag", "v$version").toString())
                }
            }
            val old = build(1)
            val newest = build(2)
            request.writeText(JSONObject().put("seq", 1).put("valve", false).put("dir", old.name).toString())
            ProtonExtras.tidy(context)
            assertEquals(newest.name, JSONObject(request.readText()).getString("dir"))
            assertFalse(old.exists())
        }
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
    fun tidyIncludesReceiptOwnedDroidDeckProtonBuilds() {
        val context = RuntimeEnvironment.getApplication()
        val tool = tool("droiddeck")
        val source = RepositorySources.source(tool.repo)
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val managed = listOf("11-11.1", "11-11.5").map { version ->
            val digest = RepositorySources.digest(version)
            val installed = installTool(tools, "DroidDeck-Proton $version--dd-${source.id}-$digest")
            File(installed, ".droiddeck-source.json").writeText(JSONObject()
                .put("schema", 1).put("sourceId", source.id).put("toolId", tool.id)
                .put("tag", version).put("sha256", digest)
                .put("baseId", tool.id).put("toolPrefix", tool.prefix)
                .put("toolName", tool.name).put("repository", source.repository).toString())
            installed
        }
        val manual = File(tools, "DroidDeck-Proton 11-11.1-mine")
        assertTrue(managed.first().copyRecursively(manual))
        assertTrue(manual.resolve("proton").setExecutable(true))
        val foreign = installTool(tools, "DroidDeck-Proton 11-10.9")
        File(foreign, ".droiddeck-source.json").writeText(JSONObject()
            .put("schema", 1).put("sourceId", "foreign-source").put("toolId", tool.id)
            .put("baseId", tool.id).put("toolPrefix", tool.prefix)
            .put("toolName", "Foreign DroidDeck Proton").put("repository", "other/proton").toString())

        ProtonExtras.tidy(context)

        val owned = ProtonExtras.displayTools(context).first { it.id == ProtonExtras.OWN }
        assertEquals(listOf(managed.last().name), ProtonExtras.installedByApp(context, owned))
        assertEquals(setOf(manual.name, managed.last().name), ProtonExtras.installedAll(context, owned).toSet())
        assertFalse(managed.first().exists())
        assertTrue(manual.isDirectory)
        assertTrue(foreign.isDirectory)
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
        val context = RuntimeEnvironment.getApplication()
        val tools = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/compatibilitytools.d")
        val stale = File(tools, "${ProtonExtras.REMOVED}/stale").apply { mkdirs() }
        val files = listOf(
            File(stale, "a"),
            File(stale, "b"),
            File(stale, "c"),
            File(stale, "nested/d").apply { parentFile?.mkdirs() },
        ).onEach { it.writeText("x") }

        ProtonExtras.cleanRemoved(context) { true }
        assertTrue(files.all { it.isFile })

        ProtonExtras.cleanRemoved(context) { files.any { !it.exists() } }
        assertTrue(File(tools, ProtonExtras.REMOVED).exists())
        assertTrue(files.any { !it.exists() })
        assertTrue(files.any { it.isFile })

        ProtonExtras.cleanRemoved(context)
        assertFalse(File(tools, ProtonExtras.REMOVED).exists())
    }
}
