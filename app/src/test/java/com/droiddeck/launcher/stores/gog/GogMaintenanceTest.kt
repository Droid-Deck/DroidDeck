package com.droiddeck.launcher.stores.gog

import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreLanguage
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GogMaintenanceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun ownedDlcDepotIsSelected() {
        val allowed = GogContent.installProducts("1", JSONArray("[{\"gameIDs\":[\"2\"]}]"), emptyList(), "unused") { setOf("2") }
        assertEquals(setOf("1", "2"), allowed)
    }

    @Test fun unownedDlcDepotIsSkipped() {
        val allowed = GogContent.installProducts("1", JSONArray("[{\"productId\":\"2\"}]"), emptyList(), "unused") { emptySet() }
        assertEquals(setOf("1"), allowed)
    }

    @Test fun ownershipFetchFailureFallsBackToBaseOnly() {
        val allowed = GogContent.installProducts("1", JSONArray("[{\"productId\":\"2\"}]"), emptyList(), "unused") { null }
        assertEquals(setOf("1"), allowed)
    }

    @Test fun installManifestCredentialsAndTempExecutableAreExtractedBeforeSanitizing() {
        val manifest = JSONObject("""{"clientId":"client","clientSecret":"secret","products":[{"temp_executable":"bin/game.exe"}]}""")
        assertEquals("client" to "secret", GogContent.clientCredentials(manifest))
        assertEquals("bin/game.exe", GogContent.tempExecutable(GogContent.sanitize(manifest)))
        assertFalse(GogContent.sanitize(manifest).toString().contains("secret"))
    }

    @Test fun emptyProductIdDepotUsesBaseAndDlcFilesKeepTheirProduct() {
        val build = GogBuild("1", "", 2, "", "https://example.invalid/build")
        val snapshot = GogContent.snapshot(GogInstallRecord("1", "depot"), build, "unused", ownership = { setOf("2") }, metadata = { url, _ ->
            when (url) {
                build.link -> JSONObject("{\"depots\":[{\"gameIDs\":[\"1\"],\"manifest\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"},{\"gameIDs\":[\"2\"],\"manifest\":\"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\"},{\"productId\":\"\",\"manifest\":\"cccccccccccccccccccccccccccccccc\"}]}")
                "https://gog-cdn-fastly.gog.com/content-system/v2/meta/aa/aa/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" -> JSONObject("{\"depot\":{\"items\":[{\"path\":\"base.bin\",\"chunks\":[{\"size\":1}]}]}}")
                "https://gog-cdn-fastly.gog.com/content-system/v2/meta/bb/bb/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" -> JSONObject("{\"depot\":{\"items\":[{\"path\":\"dlc.bin\",\"chunks\":[{\"size\":1}]}]}}")
                "https://gog-cdn-fastly.gog.com/content-system/v2/meta/cc/cc/cccccccccccccccccccccccccccccccc" -> JSONObject("{\"depot\":{\"items\":[{\"path\":\"empty.bin\",\"chunks\":[{\"size\":1}]}]}}")
                else -> error("Unexpected metadata: $url")
            }
        })
        assertEquals(setOf("1", "2"), snapshot.products.toSet())
        assertEquals("1", snapshot.files.getJSONObject(0).getString("product"))
        assertEquals("2", snapshot.files.getJSONObject(1).getString("product"))
        assertEquals("1", snapshot.files.getJSONObject(2).getString("product"))
    }

    @Test fun selectsPublicBranchAndTreatsBuildIdsAsOpaque() {
        val builds = JSONObject("""{"items":[
          {"os":"windows","branch":"beta","build_id":"99","generation":2,"link":"https://example.invalid/beta"},
          {"os":"windows","branch":null,"build_id":"0002","generation":2,"version_name":"RC-final","link":"https://example.invalid/current"},
          {"os":"windows","branch":null,"build_id":"10","generation":2,"link":"https://example.invalid/old"}]}""")
        assertEquals("0002", GogBuild.select(builds)!!.id)
        assertEquals("99", GogBuild.select(builds, branch = "beta")!!.id)
        assertEquals("10", GogBuild.select(builds, pinned = "10")!!.id)
        assertNull(GogBuild.select(builds, pinned = "missing"))
        assertNull(GogBuild.select(builds, branch = "private"))
    }

    @Test fun migrationRetainsKnownBuildLanguageAndInstalledProducts() {
        val folder = temporary.newFolder()
        File(folder, "_gog_manifest.json").writeText("""{"gameId":"1","buildId":"000123"}""")
        File(folder, "goggame-2.info").writeText("{}")
        val sidecar = StoreGameSidecar(Store.GOG, "1", "Game", "game.exe", installVersion = "000123",
            args = listOf("--custom"), env = mapOf("DD_TEST" to "1"), cloud = false, achievements = false,
            extra = mapOf(StoreLanguage.EXTRA to "pl-PL"))
        val record = GogInstallRecord.migrate(folder, sidecar)
        assertEquals("000123", record.build)
        assertEquals("pl-PL", record.language)
        assertEquals(listOf("1", "2"), record.products)
        assertEquals(record.json().toString(), GogInstallRecord.read(folder)!!.json().toString())
        assertEquals(listOf("--custom"), sidecar.args)
        assertFalse(sidecar.cloud)
    }

    @Test fun missingManifestNeverInventsLatestBuild() {
        val folder = temporary.newFolder()
        val record = GogInstallRecord.migrate(folder, StoreGameSidecar(Store.GOG, "1", "Game", "game.exe"))
        assertEquals("offline", record.source)
        assertEquals("", record.build)
        assertEquals(0, record.files.length())
    }

    @Test fun offlineRefreshWithDlcRequiresAnAuthenticMatchingDepotBuild() {
        val extracted = temporary.newFolder()
        val app = File(extracted, "app").apply { mkdirs() }
        val target = GogInstallRecord("1", "depot", build = "0000123", products = listOf("1", "2"))
        assertThrows(IllegalArgumentException::class.java) { GogOffline.validateDepotInstaller(extracted, target) }
        File(app, "goggame-1.info").writeText("""{"buildId":"0000999"}""")
        assertThrows(IllegalArgumentException::class.java) { GogOffline.validateDepotInstaller(extracted, target) }
        File(app, "goggame-1.info").writeText("""{"buildId":"0000123"}""")
        GogOffline.validateDepotInstaller(extracted, target)
        File(app, "goggame-1.info").delete()
        GogOffline.validateDepotInstaller(extracted, target.copy(source = "offline", build = ""))
    }

    @Test fun offlineRefreshRetainsTheExistingExecutableLayout() {
        val installed = temporary.newFolder()
        val extracted = temporary.newFolder()
        val app = File(extracted, "app").apply { mkdirs() }
        File(app, "game.exe").writeText("replacement")
        File(installed, "goggame-1.info").writeText("{}")
        assertEquals(extracted, GogOffline.layout(extracted, installed, "1", "game.exe").source)
        assertEquals("", GogOffline.layout(extracted, installed, "1", "game.exe").prefix)
        File(installed, "goggame-1.info").delete()
        assertEquals(extracted, GogOffline.layout(extracted, installed, "1", "app/game.exe").source)
        val flat = temporary.newFolder()
        val legacy = GogOffline.layout(flat, installed, "1", "app/game.exe")
        assertEquals(flat, legacy.source)
        assertEquals("app/", legacy.prefix)
    }

    @Test fun offlineInstallerMatchesRegionalLanguageWithoutChoosingAnotherLanguage() {
        val downloads = JSONObject("""{"installers":[
          {"id":"de","os":"windows","language":"de","files":[{"downlink":"https://example.invalid/de"}]},
          {"id":"en","os":"windows","language":"en","files":[{"downlink":"https://example.invalid/en"}]}]}""")
        assertEquals("en", GogMaintenance.offlineInstaller(downloads, "en-US").id)
        assertThrows(IllegalStateException::class.java) { GogMaintenance.offlineInstaller(downloads, "pl-PL") }
        downloads.getJSONArray("installers").put(0, JSONObject("""{"id":"neutral","os":"windows","language":"Neutral","files":[{"downlink":"https://example.invalid/neutral"}]}"""))
        assertEquals("en", GogMaintenance.offlineInstaller(downloads, "en-US").id)
        assertEquals("neutral", GogMaintenance.offlineInstaller(downloads, "pl-PL").id)
    }

    @Test fun incompleteOfflineExtractionCannotReplaceOrRemoveInstalledFiles() {
        val folder = temporary.newFolder()
        StoreGameSidecar(Store.GOG, "1", "Game", "game.exe").write(folder)
        val game = File(folder, "game.exe").apply { writeText("installed game") }
        val old = GogInstallRecord("1", "depot", files = JSONArray().put(JSONObject().put("path", game.name)
            .put("size", game.length()).put("md5", GogFiles.hash(game))))
        old.write(folder)
        val extracted = temporary.newFolder()
        File(extracted, "goggame-1.ico").writeText("ancillary file")
        assertThrows(IllegalStateException::class.java) {
            GogOffline.applyRefresh(GogMaintenance.Proposal(folder, old, old.copy(source = "offline"), GogOperation.REFRESH, 0, 0), extracted, null, AtomicBoolean(false))
        }
        assertEquals("installed game", game.readText())
        assertFalse(File(folder, "goggame-1.ico").exists())
        assertEquals("depot", GogInstallRecord.read(folder)!!.source)
        val migrated = old.copy(files = JSONArray())
        migrated.write(folder)
        assertThrows(IllegalStateException::class.java) {
            GogOffline.applyRefresh(GogMaintenance.Proposal(folder, migrated, migrated.copy(source = "offline"), GogOperation.REFRESH, 0, 0), extracted, null, AtomicBoolean(false))
        }
        assertEquals("installed game", game.readText())
        assertFalse(File(folder, "goggame-1.ico").exists())
        assertEquals("depot", GogInstallRecord.read(folder)!!.source)
        assertEquals(0, GogInstallRecord.read(folder)!!.files.length())
    }

    @Test fun offlineRefreshCombinesRootPayloadAndAppPlaceholdersInBothLayouts() {
        for (nested in listOf(false, true)) {
            val folder = temporary.newFolder()
            val executable = if (nested) "app/game.exe" else "game.exe"
            StoreGameSidecar(Store.GOG, "1", "Game", executable).write(folder)
            val game = File(folder, executable).apply { parentFile!!.mkdirs(); writeText("old game") }
            val old = GogInstallRecord("1", "offline", files = JSONArray().put(JSONObject().put("path", executable)
                .put("size", game.length()).put("md5", GogFiles.hash(game))))
            old.write(folder)
            val extracted = temporary.newFolder()
            File(extracted, "game.exe").writeText("complete new game")
            File(extracted, "Data").mkdirs()
            File(extracted, "app/Data/SaveGame").mkdirs()
            File(extracted, "app/Data/SaveGame/dummy.txt").writeBytes(byteArrayOf())
            File(extracted, "tmp").mkdirs()
            File(extracted, "tmp/installer.exe").writeText("installer support")
            GogOffline.applyRefresh(GogMaintenance.Proposal(folder, old, old, GogOperation.REFRESH, 0, 0), extracted, null, AtomicBoolean(false))
            assertEquals("complete new game", game.readText())
            assertTrue(File(folder, (if (nested) "app/" else "") + "Data/SaveGame/dummy.txt").isFile)
            assertFalse(File(folder, "tmp").exists())
            assertTrue(GogInstallRecord.read(folder)!!.files.objects().any { it.getString("path") == executable })
        }
    }

    @Test fun offlineRefreshDefersDlcCleanupAndRecordPublicationUntilDepotCompletion() {
        val folder = temporary.newFolder()
        StoreGameSidecar(Store.GOG, "1", "Game", "base.exe").write(folder)
        val base = File(folder, "base.exe").apply { writeText("old base") }
        val dlc = File(folder, "dlc.bin").apply { writeText("old DLC") }
        val obsolete = File(folder, "old.bin").apply { writeText("obsolete") }
        val save = File(folder, "save.dat").apply { writeText("player progress") }
        fun entry(file: File, product: String) = JSONObject().put("path", file.name).put("size", file.length())
            .put("md5", GogFiles.hash(file)).put("product", product).put("offset", 0).put("remotePath", file.name)
        val old = GogInstallRecord("1", "depot", build = "old", products = listOf("1", "2"),
            files = JSONArray().put(entry(base, "1")).put(entry(dlc, "2")).put(entry(obsolete, "1")))
        old.write(folder)
        val recordFile = File(GogFiles.dir(folder), "installed.json")
        val record = recordFile.readText()
        val extracted = temporary.newFolder()
        val app = File(extracted, "app").apply { mkdirs() }
        File(app, "goggame-1.info").writeText("""{"buildId":"new"}""")
        val replacement = File(app, "base.exe").apply { writeText("new base") }
        val expectedDlc = File(temporary.newFolder(), "dlc.bin").apply { writeText("new DLC") }
        val target = old.copy(build = "new", files = JSONArray().put(entry(replacement, "1")).put(entry(expectedDlc, "2")))
        GogOffline.applyRefresh(GogMaintenance.Proposal(folder, old, target, GogOperation.REFRESH, 0, 0), extracted, null, AtomicBoolean(false))
        assertEquals("new base", base.readText())
        assertEquals("old DLC", dlc.readText())
        assertTrue(obsolete.isFile)
        assertEquals(record, recordFile.readText())
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val worker = Thread {
            server.accept().use { client ->
                val reader = client.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) Unit
                val content = expectedDlc.readBytes()
                client.getOutputStream().apply {
                    write("HTTP/1.1 206 Partial Content\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(content); flush()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            GogFallback.transfer(folder, JSONObject().put("files", target.files).put("oldFiles", old.files)
                .put("links", JSONObject().put("2", JSONArray().put("http://127.0.0.1:${server.localPort}"))), null, AtomicBoolean(false))
            assertEquals("new DLC", dlc.readText())
            assertFalse(obsolete.exists())
            assertEquals("player progress", save.readText())
            assertEquals(record, recordFile.readText())
        } finally { server.close(); worker.join(2000) }
    }

    @Test fun authenticIdentityOverridesAStaleLegacyMarkerWithoutTreatingSchemaAsVersion() {
        val folder = temporary.newFolder()
        File(folder, "_gog_manifest.json").writeText("""{"buildId":"old"}""")
        File(folder, "goggame-1.id").writeText("""{"buildId":"patched"}""")
        File(folder, "goggame-1.info").writeText("""{"version":1}""")
        val record = GogInstallRecord.migrate(folder, StoreGameSidecar(Store.GOG, "1", "Game", "game.exe", installVersion = "old"))
        assertEquals("patched", record.build)
        assertEquals("", record.version)
    }

    @Test fun authenticGenerationOneResolvesProductDepotsAndRetainsHashesAndBuild() {
        fun fixture(name: String) = JSONObject(javaClass.classLoader!!.getResource("gog/$name")!!.readText())
        val build = GogBuild("3301", "", 1, "", "https://example.invalid/repository.json")
        val requested = ArrayList<String>()
        val snapshot = GogContent.snapshot(GogInstallRecord("1207658940", "depot"), build, "unused", metadata = { url, _ ->
            requested.add(url)
            when {
                url == build.link -> fixture("rayman-gen1-repository.json")
                url.endsWith("a01f6fb8-55a8-4f33-bc5b-5f5d2f591775.json") -> fixture("rayman-gen1-neutral.json")
                url.endsWith("ec88140c-2589-41a0-bbf3-8fc1f215fe5a.json") -> fixture("rayman-gen1-english-excerpt.json")
                else -> error("Unexpected metadata: $url")
            }
        })
        assertEquals("3301", snapshot.build)
        assertEquals(1, snapshot.generation)
        assertEquals(4, snapshot.files.length())
        val support = snapshot.files.getJSONObject(0)
        assertEquals("support/1207658940/galaxy_rayman2_2.1.0.39.exe", support.getString("path"))
        assertEquals("ee2c247373733f29782395f1f92622f6", support.getString("md5"))
        val game = snapshot.files.getJSONObject(1)
        assertEquals("Data/World/Levels/Raycap/Raycap.snd", game.getString("path"))
        assertEquals(384206096L, game.getLong("offset"))
        assertEquals("main.bin", game.getString("remotePath"))
        assertEquals("main.bin", support.getString("remotePath"))
        assertTrue(requested.drop(1).all { "/1207658940/windows/31847977/" in it })
        GogFiles.validate(snapshot.files, temporary.newFolder())
        val secureLink = "https://cdn.example.invalid/token=abc/content-system/v1/depots/1207658940/windows/31847977/"
        assertEquals(listOf("${secureLink}main.bin"), GogFallback.endpoints(JSONObject().put("1207658940", JSONArray().put(secureLink)),
            game.getString("product"), game.getString("remotePath")))
    }

    @Test fun onlyRelativeGenerationOneUrlsAreReducedToTheirFileName() {
        assertEquals("main.bin", GogContent.remotePath("1207663863/main.bin?expires=1", 1))
        assertEquals("https://cdn.example.invalid/1207663863/main.bin", GogContent.remotePath("https://cdn.example.invalid/1207663863/main.bin?expires=1", 1))
        assertEquals("1207663863/main.bin", GogContent.remotePath("1207663863/main.bin", 2))
        assertEquals("", GogContent.remotePath("", 1))
    }

    @Test fun multipartPatchNamesVersionsLanguageAndChecksumsSurviveParsing() {
        val downloads = JSONObject("""{"patches":[
          {"id":"patch-1","name":"Patch A to B","version":"B","language":"pl","os":"windows","files":[
            {"id":"part0","filename":"patch_original.exe","downlink":"https://example.invalid/0","size":3,"md5":"abc"},
            {"id":"part1","filename":"patch_original-1.bin","downlink":"https://example.invalid/1","size":4}]},
          {"id":"linux","os":"linux","files":[{"downlink":"https://example.invalid/linux"}]}]}""")
        val patch = GogOfflineDownload.parse(downloads, "patches").single()
        assertEquals("Patch A to B", patch.name)
        assertEquals("B", patch.version)
        assertEquals("pl", patch.language)
        assertEquals(7, patch.size)
        assertEquals(listOf("patch_original.exe", "patch_original-1.bin"), patch.parts.map { it.name })
        assertEquals("abc", patch.parts.first().md5)
        assertEquals("patch_(52404)+special.exe", GogContent.downloadFilename("https://example.invalid/patch_%2852404%29+special.exe?token=temporary"))
    }

    private fun overlaySnapshot(base: JSONArray, dlc: JSONArray, owned: Set<String> = setOf("2")): GogInstallRecord {
        val manifest = JSONObject().put("depots", JSONArray().put(JSONObject().put("productId", "1")
            .put("languages", JSONArray().put("*")).put("files", base).put("items", base)).put(JSONObject().put("productId", "2")
            .put("languages", JSONArray().put("*")).put("files", dlc).put("items", dlc)))
        return GogContent.snapshot(GogInstallRecord("1", "depot"), GogBuild("build", "", 2, "", "https://example.invalid/manifest"),
            "unused", ownership = { owned }, metadata = { _, _ -> manifest })
    }

    @Test fun generationTwoOwnedDepotOverlaysReplaceExactPathsBeforeValidation() {
        val fixture = JSONObject(javaClass.classLoader!!.getResource("gog/gen2-overlay-excerpt.json")!!.readText())
        val base = fixture.getJSONArray("base")
        val dlc = fixture.getJSONArray("dlc")
        base.put(JSONObject().put("path", "unique.bin").put("type", "DepotFile").put("chunks", JSONArray()))
        val snapshot = overlaySnapshot(base, dlc)
        assertEquals(3, snapshot.files.length())
        assertEquals(listOf("gog.dat", "gog.idx", "unique.bin"), snapshot.files.objects().map { it.getString("path") })
        for (i in 0..1) {
            val file = snapshot.files.getJSONObject(i)
            assertEquals("2", file.getString("product"))
            assertEquals(dlc.getJSONObject(i).getJSONArray("chunks").toString(), file.getJSONArray("chunks").toString())
            assertEquals(dlc.getJSONObject(i).getJSONArray("chunks").getJSONObject(0).getLong("size"), file.getLong("size"))
        }
        assertEquals("1", snapshot.files.getJSONObject(2).getString("product"))
        GogFiles.validate(snapshot.files, temporary.newFolder())
        val baseOnly = overlaySnapshot(base, dlc, emptySet())
        assertEquals(base.getJSONObject(0).getJSONArray("chunks").toString(), baseOnly.files.getJSONObject(0).getJSONArray("chunks").toString())
        assertTrue(baseOnly.files.objects().all { it.getString("product") == "1" })
        GogFiles.validate(baseOnly.files, temporary.newFolder())
    }

    @Test fun overlaysDoNotHideCaseAliasesTraversalLinksOrPathTypeChanges() {
        fun entry(path: String, type: String = "DepotFile") = JSONObject().put("path", path).put("type", type)
        for (path in listOf("game.bin", "../Game.bin", "Data/../Game.bin", ".droiddeck-store.json")) {
            val snapshot = overlaySnapshot(JSONArray().put(entry("Game.bin")), JSONArray().put(entry(path)))
            assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(snapshot.files, temporary.newFolder()) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            overlaySnapshot(JSONArray().put(entry("Game.bin")), JSONArray().put(entry("Game.bin", "DepotDirectory")))
        }
        assertThrows(IllegalStateException::class.java) {
            overlaySnapshot(JSONArray().put(entry("Game.bin")), JSONArray().put(entry("Game.bin", "DepotLink")))
        }
        val identical = JSONArray().put(entry("Game.bin"))
        assertEquals(1, overlaySnapshot(identical, identical).files.length())
        val directories = JSONArray().put(entry("Data", "DepotDirectory"))
        val merged = overlaySnapshot(directories, JSONArray().put(entry("Data", "DepotDirectory")).put(entry("Data/game.bin")))
        assertEquals(2, merged.files.length())
        GogFiles.validate(merged.files, temporary.newFolder())
        val aliases = overlaySnapshot(JSONArray().put(entry("Data/a")), JSONArray().put(entry("data/b")))
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(aliases.files, temporary.newFolder()) }
    }

    @Test fun pathsRejectTraversalSymlinksCaseCollisionsAndMetadataOverlap() {
        val folder = temporary.newFolder()
        for (path in listOf("../escape", "/absolute", "C:/file", "a/./file", "a//file")) {
            assertThrows(IllegalArgumentException::class.java) { GogFiles.inside(folder, path) }
        }
        val files = JSONArray("""[{"path":"Game.exe"},{"path":"game.exe"}]""")
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(files, folder) }
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(JSONArray("""[{"path":"Data/a"},{"path":"data/b"}]"""), folder) }
        File(folder, "Game.bin").writeText("original")
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(JSONArray("""[{"path":"game.bin"}]"""), folder) }
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(JSONArray("""[{"path":".droiddeck-store.json"}]"""), folder) }
        val data = File(folder, "Data").apply { mkdirs() }
        val installed = JSONArray()
        for (i in 0 until 2000) { File(data, "Part$i.bin").writeText(""); installed.put(JSONObject().put("path", "Data/Part$i.bin")) }
        GogFiles.validate(installed, folder)
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(JSONArray("""[{"path":"Data/Part0.bin"},{"path":"Data/part1.bin"}]"""), folder) }
        val outside = temporary.newFolder()
        try { Files.createSymbolicLink(File(folder, "link").toPath(), outside.toPath()) }
        catch (_: java.nio.file.FileSystemException) { return }
        assertThrows(IllegalArgumentException::class.java) { GogFiles.inside(folder, "link/game.exe") }
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(JSONArray("""[{"path":"Data/Part0.bin"},{"path":"link/game.exe"}]"""), folder) }
        assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(JSONArray("""[{"path":"a/./file"}]"""), folder) }
    }

    @Test fun resumedInstallSpaceCountsOnlyFilesStillMissing() {
        val folder = temporary.newFolder()
        val done = File(folder, "done.bin").apply { writeText("verified") }
        val files = JSONArray()
            .put(JSONObject().put("path", done.name).put("size", done.length()).put("md5", GogFiles.hash(done)))
            .put(JSONObject().put("path", "missing.bin").put("size", 12L).put("md5", "0".repeat(32)))
        val missingOnly = GogInstallRecord("1", "depot", files = JSONArray().put(files.getJSONObject(1)))
        fun required(target: GogInstallRecord) = GogEstimate.calculate(folder, GogInstallRecord("1", "depot"), target, JSONArray(), reuseChunks = false).required
        assertEquals(required(missingOnly), required(GogInstallRecord("1", "depot", files = files)))
    }

    @Test fun sameSizeCorruptionFailsVerificationAndLanguageVariantsRemainDistinct() {
        val folder = temporary.newFolder()
        val file = File(folder, "game.bin").apply { writeText("original") }
        val expected = JSONObject().put("path", file.name).put("size", file.length()).put("md5", GogFiles.hash(file))
        file.writeText("modified")
        assertFalse(GogFiles.matches(folder, expected))
        assertTrue(GogContent.languageSelected(listOf("*"), "zh-Hant"))
        assertFalse(GogContent.languageSelected(listOf("zh-Hans"), "zh-Hant"))
        assertTrue(GogContent.languageSelected(listOf("Polish"), "pl"))
    }

    @Test fun persistedManifestsContainNoCredentialsOrTemporaryLinks() {
        val input = JSONObject("""{"buildId":"1","clientSecret":"secret","urls":[{"url":"https://example.invalid/?token=secret"}],
          "products":[{"productId":"2","clientSecret":"nested"}],"dependencies":["ISI"]}""")
        val text = GogContent.sanitize(input).toString()
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("https://"))
        assertTrue(text.contains("ISI"))
    }

    @Test fun interruptedExternalPatchRestoresRecoveryWithoutExecutingAgain() {
        val app = RuntimeEnvironment.getApplication()
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "Patch recovery").apply { mkdirs() }
        try {
            val sidecar = StoreGameSidecar(Store.GOG, "recovery-test", "Patch recovery", "game.exe",
                args = listOf("--custom"), env = mapOf("SETTING" to "value"), cloud = false,
                achievements = false, state = StoreGameSidecar.STATE_UPDATING)
            sidecar.write(folder)
            val previous = sidecar.toJson().toString()
            GogFiles.write(GogFiles.journal(folder), JSONObject().put("operation", "PATCH").put("phase", "patch-applying"))
            val item = CatalogItem(Store.GOG, sidecar.id, sidecar.title, imageUrl = null, extra = mapOf(
                GogMaintenance.OPERATION to "PATCH", GogMaintenance.FOLDER to folder.path))
            GogMaintenance.restore(app, item)
            assertEquals(DownloadState.FAILED, DownloadQueue.entry(item.key)?.state)
            assertTrue(DownloadQueue.entry(item.key)!!.error!!.contains("recovery"))
            assertEquals(previous, StoreGameSidecar.read(folder)!!.toJson().toString())
            assertEquals("patch-applying", GogFiles.read(GogFiles.journal(folder))!!.getString("phase"))
            DownloadQueue.clear(app, item.key)
        } finally { folder.deleteRecursively() }
    }

    @Test fun signedOutCheckRemainsAFailureInsteadOfCurrent() {
        val app = RuntimeEnvironment.getApplication()
        com.droiddeck.launcher.stores.StoreAccounts.clear(app, Store.GOG)
        GogMaintenance.reset()
        val folder = temporary.newFolder()
        val game = com.droiddeck.launcher.stores.InstalledStoreGame(
            StoreGameSidecar(Store.GOG, "signed-out-check", "Check", "game.exe", installVersion = "opaque-build"), folder)
        GogMaintenance.check(app, game, force = true)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            if (GogMaintenance.checks[game.sidecar.id]?.state == GogMaintenance.State.FAILED) break
            Thread.sleep(10)
        }
        assertEquals(GogMaintenance.State.FAILED, GogMaintenance.checks[game.sidecar.id]?.state)
        assertTrue(GogMaintenance.checks[game.sidecar.id]!!.reason.contains("Sign in"))
    }

    @Test fun pauseBeforeInstallerClaimCannotStartExternalApplication() {
        val app = RuntimeEnvironment.getApplication()
        val ready = java.util.concurrent.CountDownLatch(1)
        val proceed = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val applied = AtomicBoolean(false)
        val item = com.droiddeck.launcher.stores.download.DownloadEntry(Store.GOG, "installer-claim", "Installer claim")
        DownloadQueue.enqueue(app, item) {
            object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    ready.countDown()
                    try {
                        check(proceed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        handle.interruptible(false)
                        applied.set(true)
                        return null
                    } finally { finished.countDown() }
                }
                override fun cancel(deleteFiles: Boolean) {}
            }
        }
        try {
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
            DownloadQueue.pause(item.key)
            proceed.countDown()
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(applied.get())
        } finally {
            proceed.countDown()
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (DownloadQueue.entry(item.key)?.state == DownloadState.RUNNING && System.nanoTime() < deadline) Thread.sleep(10)
            DownloadQueue.clear(app, item.key)
        }
    }

    @Test fun fileFallbackVerifiesRemoteBytesAndPreservesOriginalOnCorruption() {
        val folder = temporary.newFolder()
        val content = "verified remote content".toByteArray()
        val original = File(folder, "game.bin").apply { writeText("local data") }
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        var reply = content
        var transferred = 0
        val worker = Thread {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: java.io.IOException) { break }
                client.use {
                    val reader = it.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    it.getOutputStream().apply {
                        write("HTTP/1.1 206 Partial Content\r\nContent-Length: ${reply.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(reply); flush(); transferred += reply.size
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val expected = File(folder, "expected").apply { writeBytes(content) }
            val file = JSONObject().put("path", "game.bin").put("size", content.size).put("md5", GogFiles.hash(expected))
                .put("product", "1").put("offset", 0).put("remotePath", "data")
            val plan = JSONObject().put("files", JSONArray().put(file)).put("links", JSONObject().put("1", JSONArray().put("http://127.0.0.1:${server.localPort}")))
            reply = ByteArray(content.size) { 65 }
            assertThrows(IllegalStateException::class.java) { GogFallback.transfer(folder, plan, null, AtomicBoolean(false)) }
            assertEquals("local data", original.readText())
            reply = content
            GogFallback.transfer(folder, plan, null, AtomicBoolean(false))
            assertArrayEquals(content, original.readBytes())
            val before = transferred
            GogFallback.transfer(folder, plan, null, AtomicBoolean(false))
            assertEquals(before, transferred)
        } finally { server.close(); worker.join(2000) }
    }

    @Test fun largeManifestValidationAndEstimateHandleDeepTreesAndRespectCancellation() {
        val folder = temporary.newFolder()
        val existing = File(folder, "SRHK_Data/StreamingAssets/ContentPacks/HongKong/data/props/keep.bin")
            .apply { parentFile!!.mkdirs(); writeText("kept") }
        val existingMd5 = GogFiles.hash(existing)
        val files = JSONArray()
            .put(JSONObject().put("path", "SRHK_Data/StreamingAssets/ContentPacks/HongKong/data/props/keep.bin")
                .put("size", existing.length()).put("md5", existingMd5)
                .put("chunks", JSONArray().put(JSONObject().put("size", existing.length()).put("compressedSize", 2L).put("md5", existingMd5))))
        for (i in 0 until 5000) {
            files.put(JSONObject()
                .put("path", "SRHK_Data/StreamingAssets/ContentPacks/HongKong/data/props/item_$i.bytes")
                .put("size", 100L)
                .put("chunks", JSONArray().put(JSONObject().put("size", 100L).put("compressedSize", 40L).put("md5", "%032x".format(i)))))
        }
        GogFiles.validate(files, folder)
        val target = GogInstallRecord("1436866438", "depot", files = files)
        val size = GogEstimate.calculate(folder, GogInstallRecord("1436866438", "depot"), target, JSONArray(), reuseChunks = true)
        assertEquals(5000L * 40L, size.download)
        assertEquals(5000L * 100L + 40L, size.required)

        val cancelled = AtomicBoolean(true)
        val stopped = GogEstimate.calculate(folder, GogInstallRecord("1436866438", "depot"), target, JSONArray(), reuseChunks = true, cancelled = cancelled)
        assertEquals(0L, stopped.download)
        assertEquals(0L, stopped.required)

        // Cancelled validation returns early without failing on trailing invalid entries.
        val withBadTail = JSONArray().put(JSONObject().put("path", "a/./bad"))
        GogFiles.validate(withBadTail, folder, cancelled = cancelled)
    }

    @Test fun estimateReusesStagedChunksAndDeltaPatchesWithoutRescanningMissingFiles() {
        val folder = temporary.newFolder()
        val oldFile = File(folder, "Data/archive.bin").apply { parentFile!!.mkdirs(); writeText("old-data") }
        val oldMd5 = GogFiles.hash(oldFile)
        val stageDir = File(GogFiles.dir(folder), "stage").apply { mkdirs() }
        val stagedContent = "aaaa".toByteArray()
        val stagedMd5 = GogFiles.hash(File(folder, "tmp-a").apply { writeBytes(stagedContent) })
        File(folder, "tmp-a").delete()
        val stagedName = java.security.MessageDigest.getInstance("MD5").digest("Data/staged.bin".toByteArray())
            .joinToString("") { "%02x".format(it) }
        File(stageDir, stagedName).writeBytes(stagedContent)

        val old = GogInstallRecord("1", "depot", files = JSONArray().put(JSONObject()
            .put("path", "Data/archive.bin").put("size", oldFile.length()).put("md5", oldMd5)
            .put("chunks", JSONArray().put(JSONObject().put("size", oldFile.length()).put("md5", oldMd5)))))
        val target = GogInstallRecord("1", "depot", files = JSONArray()
            .put(JSONObject().put("path", "Data/staged.bin").put("size", 8L)
                .put("chunks", JSONArray()
                    .put(JSONObject().put("size", 4L).put("compressedSize", 3L).put("md5", stagedMd5))
                    .put(JSONObject().put("size", 4L).put("compressedSize", 5L).put("md5", "b".repeat(32)))))
            .put(JSONObject().put("path", "Data/archive.bin").put("size", 10L)
                .put("chunks", JSONArray().put(JSONObject().put("size", 10L).put("compressedSize", 9L).put("md5", "c".repeat(32))))))
        val patches = JSONArray().put(JSONObject()
            .put("path_source", "Data/archive.bin").put("path_target", "Data/archive.bin")
            .put("md5_source", oldMd5)
            .put("chunks", JSONArray().put(JSONObject().put("compressedSize", 2L))))

        val size = GogEstimate.calculate(folder, old, target, patches, reuseChunks = true)
        assertEquals(5L + 2L, size.download)
        assertEquals((8L - 4L) + 10L + 5L, size.required)
    }

    @Test fun aRepeatedFileIsDownloadedOnceUnlessEveryFileIsFetchedWhole() {
        val chunk = JSONObject().put("size", 10L).put("compressedSize", 6L).put("md5", "a".repeat(32))
        fun file(path: String) = JSONObject().put("path", path).put("size", 10L).put("chunks", JSONArray().put(chunk))
        val target = GogInstallRecord("1", "depot", files = JSONArray().put(file("Versions/A/Game")).put(file("Game")))
        fun size(reuse: Boolean) = GogEstimate.calculate(temporary.newFolder(), GogInstallRecord("1", "depot"), target, JSONArray(), reuseChunks = reuse)
        assertEquals(GogEstimate.Size(6L, 26L), size(true))
        assertEquals(GogEstimate.Size(12L, 26L), size(false))
    }

    @Test fun snapshotAndLinksStopFetchingWhenCancelled() {
        val build = GogBuild("1", "", 2, "", "https://example.invalid/build")
        val cancelled = AtomicBoolean(false)
        val fetched = ArrayList<String>()
        val result = GogContent.snapshot(GogInstallRecord("1", "depot"), build, "unused",
            ownership = { setOf("2") },
            metadata = { url, _ ->
                fetched.add(url)
                if (url == build.link) {
                    cancelled.set(true)
                    JSONObject("""{"depots":[{"gameIDs":["1"],"manifest":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}""")
                } else error("Should not fetch depot after cancellation: $url")
            },
            cancelled = cancelled)
        assertEquals(listOf(build.link), fetched)
        assertEquals(0, result.files.length())

        val links = GogContent.links(GogInstallRecord("1", "depot", products = listOf("1", "2")), "unused", cancelled = AtomicBoolean(true))
        assertEquals(0, links.length())
    }

    @Test fun validateRejectsSymlinkInsideUnreadableDirectory() {
        val folder = temporary.newFolder()
        val outside = temporary.newFolder()
        val opaque = File(folder, "Opaque").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(File(opaque, "linked").toPath(), outside.toPath())
        val perms0300 = setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
        )
        val perms0700 = setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
        )
        java.nio.file.Files.setPosixFilePermissions(opaque.toPath(), perms0300)
        try {
            val files = JSONArray().put(JSONObject().put("path", "Opaque/linked/game.bin").put("size", 4L))
            val error = assertThrows(IllegalArgumentException::class.java) { GogFiles.validate(files, folder) }
            assertTrue(error.message.orEmpty().contains("symbolic link"))
        } finally {
            java.nio.file.Files.setPosixFilePermissions(opaque.toPath(), perms0700)
        }
    }

    @Test fun hashMatchesAndRangeRespectCancellation() {
        val folder = temporary.newFolder()
        val file = File(folder, "archive.bin").apply { writeBytes(ByteArray(256 * 1024) { 7 }) }
        val md5 = GogFiles.hash(file)
        val spec = JSONObject().put("path", "archive.bin").put("size", file.length()).put("md5", md5)
        assertNull(GogFiles.hashOrNull(file, "MD5", AtomicBoolean(true)))
        assertFalse(GogFiles.matches(folder, spec, AtomicBoolean(true)))
        assertFalse(GogEstimate.range(file, 0L, file.length(), md5, AtomicBoolean(true)))
        assertTrue(GogFiles.matches(folder, spec, AtomicBoolean(false)))
        assertTrue(GogEstimate.range(file, 0L, file.length(), md5, AtomicBoolean(false)))
    }

    @Test fun estimateStillVerifiesFilesInsideUnreadableDirectories() {
        val folder = temporary.newFolder()
        val dataDir = File(folder, "Data").apply { mkdirs() }
        val installed = File(dataDir, "already.bin").apply { writeText("done") }
        val installedMd5 = GogFiles.hash(installed)
        val stageDir = File(GogFiles.dir(folder), "stage").apply { mkdirs() }
        val stagedContent = "part".toByteArray()
        val stagedMd5 = GogFiles.hash(File(folder, "tmp-s").apply { writeBytes(stagedContent) })
        File(folder, "tmp-s").delete()
        val stagedName = java.security.MessageDigest.getInstance("MD5").digest("Data/staged.bin".toByteArray())
            .joinToString("") { "%02x".format(it) }
        File(stageDir, stagedName).writeBytes(stagedContent)

        val target = GogInstallRecord("1", "depot", files = JSONArray()
            .put(JSONObject().put("path", "Data/already.bin").put("size", installed.length()).put("md5", installedMd5)
                .put("chunks", JSONArray().put(JSONObject().put("size", installed.length()).put("compressedSize", 4L).put("md5", installedMd5))))
            .put(JSONObject().put("path", "Data/staged.bin").put("size", 8L)
                .put("chunks", JSONArray()
                    .put(JSONObject().put("size", 4L).put("compressedSize", 3L).put("md5", stagedMd5))
                    .put(JSONObject().put("size", 4L).put("compressedSize", 5L).put("md5", "b".repeat(32))))))

        val perms0300 = setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
        )
        val perms0700 = setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
        )
        java.nio.file.Files.setPosixFilePermissions(dataDir.toPath(), perms0300)
        java.nio.file.Files.setPosixFilePermissions(stageDir.toPath(), perms0300)
        try {
            val size = GogEstimate.calculate(folder, GogInstallRecord("1", "depot"), target, JSONArray(), reuseChunks = true)
            assertEquals(5L, size.download)
            assertEquals(8L - 4L + 5L, size.required)
        } finally {
            java.nio.file.Files.setPosixFilePermissions(dataDir.toPath(), perms0700)
            java.nio.file.Files.setPosixFilePermissions(stageDir.toPath(), perms0700)
        }
    }

    @Test fun normalizeCdnBaseHandlesPlainTrailingSlashQueryAndGalaxyPath() {
        assertEquals(
            "https://gog-cdn-fastly.gog.com/content-system/v2/store",
            GogMaintenance.normalizeCdnBase("https://gog-cdn-fastly.gog.com/content-system/v2/store/"),
        )
        assertEquals(
            "https://gog-cdn-fastly.gog.com/content-system/v2/store?token=abc",
            GogMaintenance.normalizeCdnBase("https://gog-cdn-fastly.gog.com/content-system/v2/store/?token=abc"),
        )
        assertEquals(
            "https://gog-cdn-fastly.gog.com/token=nva=1~token=t?x=1",
            GogMaintenance.normalizeCdnBase("https://gog-cdn-fastly.gog.com/token=nva=1~token=t/{GALAXY_PATH}?x=1"),
        )
        assertEquals(
            "https://cdn.gog.com",
            GogMaintenance.normalizeCdnBase("https://cdn.gog.com/{GALAXY_PATH}"),
        )
        assertNull(GogMaintenance.normalizeCdnBase("https://cdn.gog.com/{GALAXY_PATH}/suffix"))
        assertNull(GogMaintenance.normalizeCdnBase("https://cdn.gog.com/store?p={GALAXY_PATH}"))
        assertNull(GogMaintenance.normalizeCdnBase("https://cdn.gog.com/prefix_{GALAXY_PATH}"))
        assertNull(GogMaintenance.normalizeCdnBase(""))
        assertNull(GogMaintenance.normalizeCdnBase("https://"))
    }

    @Test fun planParallelGen2PartitionsProductsFallbackDirectoriesAndEmptyFiles() {
        val compChunk = JSONObject()
            .put("md5", "a".repeat(32))
            .put("compressedMd5", "b".repeat(32))
            .put("size", 200L)
            .put("compressedSize", 100L)
        val storedChunk = JSONObject()
            .put("md5", "c".repeat(32))
            .put("compressedMd5", "c".repeat(32))
            .put("size", 50L)
            .put("compressedSize", 50L)
        val files = JSONArray()
            .put(JSONObject().put("path", "Data").put("size", 0L).put("directory", true).put("product", "1"))
            .put(JSONObject().put("path", "empty.txt").put("size", 0L).put("directory", false).put("chunks", JSONArray()).put("product", "1"))
            .put(JSONObject().put("path", "game.exe").put("size", 200L).put("md5", "a".repeat(32)).put("chunks", JSONArray().put(compChunk)).put("product", "1"))
            .put(JSONObject().put("path", "dlc.pak").put("size", 200L).put("md5", "a".repeat(32)).put("chunks", JSONArray().put(compChunk)).put("product", "2"))
            .put(JSONObject().put("path", "stored.bin").put("size", 50L).put("md5", "c".repeat(32)).put("chunks", JSONArray().put(storedChunk)).put("product", "1"))
            .put(JSONObject().put("path", "sha_only.bin").put("size", 200L).put("sha256", "d".repeat(64)).put("chunks", JSONArray().put(compChunk)).put("product", "1"))
            .put(JSONObject().put("path", "bad_base.bin").put("size", 200L).put("md5", "a".repeat(32)).put("chunks", JSONArray().put(compChunk)).put("product", "3"))
        val links = JSONObject()
            .put("1", JSONArray().put("https://cdn1.gog.com/store/{GALAXY_PATH}?tok=1"))
            .put("2", JSONArray().put("https://cdn2.gog.com/dlc/"))
            .put("3", JSONArray().put("https://cdn3.gog.com/{GALAXY_PATH}/mid"))
        val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1", "2", "3"), files = files)
        val emptyBefore = GogInstallRecord("1", "depot")

        val plan = GogMaintenance.planParallelGen2(target, emptyBefore, JSONArray(), links)!!
        assertEquals(listOf("1", "2"), plan.batches.map { it.product })
        assertEquals(listOf("https://cdn1.gog.com/store?tok=1"), plan.batches[0].cdnBases)
        assertEquals(listOf("https://cdn2.gog.com/dlc"), plan.batches[1].cdnBases)
        assertEquals(listOf("Data"), plan.directories)
        assertEquals(listOf("empty.txt"), plan.emptyFiles)
        assertEquals(listOf("stored.bin", "sha_only.bin", "bad_base.bin"), plan.fallbackFiles.objects().map { it.getString("path") })

        // Updates with existing inventory, delta patches, or Gen1 builds stay on the maintenance path.
        val withOld = GogInstallRecord("1", "depot", files = JSONArray().put(JSONObject().put("path", "old.bin").put("size", 1L)))
        assertNull(GogMaintenance.planParallelGen2(target, withOld, JSONArray(), links))
        assertNull(GogMaintenance.planParallelGen2(target, emptyBefore, JSONArray().put(JSONObject().put("path_target", "game.exe")), links))
        assertNull(GogMaintenance.planParallelGen2(target.copy(generation = 1), emptyBefore, JSONArray(), links))
    }

    @Test fun transferUsesParallelGen2TierWorkersRetriesExpiredProductAndRunsFallback() {
        val app = RuntimeEnvironment.getApplication()
        com.droiddeck.launcher.session.SessionPrefs.setGameStoresSpeedTier(app, com.droiddeck.launcher.stores.download.StoreDownloadTier.MAX.id)
        val folder = temporary.newFolder()
        org.robolectric.shadows.ShadowStatFs.registerStats(folder, 1024 * 1024, 1024 * 1024, 1024 * 1024)
        try {
            val baseData = "base-content".toByteArray()
            val dlcData = "dlc-content!".toByteArray()
            val storedData = "xyz-stored".toByteArray()
            val baseMd5 = GogFiles.hash(File(folder, "tmp-b").apply { writeBytes(baseData) })
            val dlcMd5 = GogFiles.hash(File(folder, "tmp-d").apply { writeBytes(dlcData) })
            val storedMd5 = GogFiles.hash(File(folder, "tmp-s").apply { writeBytes(storedData) })
            File(folder, "tmp-b").delete(); File(folder, "tmp-d").delete(); File(folder, "tmp-s").delete()

            // Pre-existing corrupt file without file-level MD5 must be pruned before Gen2Chunks runs.
            val corruptUnhashed = File(folder, "dlc.bin").apply { writeBytes("corrupt-size".toByteArray()) }

            val files = JSONArray()
                .put(JSONObject().put("path", "EmptyDir").put("size", 0L).put("directory", true).put("product", "1"))
                .put(JSONObject().put("path", "zero.dat").put("size", 0L).put("directory", false).put("chunks", JSONArray()).put("product", "1"))
                .put(JSONObject().put("path", "base.bin").put("size", baseData.size.toLong()).put("md5", baseMd5).put("product", "1")
                    .put("chunks", JSONArray().put(JSONObject().put("size", baseData.size.toLong()).put("compressedSize", 8L)
                        .put("md5", baseMd5).put("compressedMd5", "1".repeat(32)))))
                .put(JSONObject().put("path", "dlc.bin").put("size", dlcData.size.toLong()).put("md5", "").put("product", "2")
                    .put("chunks", JSONArray().put(JSONObject().put("size", dlcData.size.toLong()).put("compressedSize", 7L)
                        .put("md5", dlcMd5).put("compressedMd5", "2".repeat(32)))))
                .put(JSONObject().put("path", "stored.bin").put("size", storedData.size.toLong()).put("md5", storedMd5).put("product", "1")
                    .put("chunks", JSONArray().put(JSONObject().put("size", storedData.size.toLong()).put("compressedSize", storedData.size.toLong())
                        .put("md5", storedMd5).put("compressedMd5", storedMd5))))

            val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1", "2"), files = files)
            val proposal = GogMaintenance.Proposal(folder, GogInstallRecord("1", "depot"), target, GogOperation.UPDATE, 25L, 34L)

            data class Call(val kind: Int, val workers: Int, val processWorkers: Int, val sortLargestFirst: Boolean, val cdnBases: List<String>, val label: String)
            val calls = ArrayList<Call>()
            var linkFetches = 0
            var dlcExpiredOnce = false
            val reportedProgress = ArrayList<Pair<Long, Long>>()
            val engine = object : GogMaintenance.NativeEngine {
                override fun isAvailable(): Boolean = true
                override fun start(
                    kind: Int, depotManifests: Array<String>, cdnBases: Array<String>, installDir: String, skipPaths: Array<String>,
                    caBundlePath: String, maxWorkers: Int, processWorkers: Int, sortLargestFirst: Boolean, label: String, listener: GogNative.Listener,
                ): Long {
                    calls.add(Call(kind, maxWorkers, processWorkers, sortLargestFirst, cdnBases.toList(), label))
                    if (kind == GogNative.KIND_GEN2_CHUNKS && label.contains("product=1")) {
                        File(installDir, "base.bin").writeBytes(baseData)
                        listener.onBytes(baseData.size.toLong(), baseData.size.toLong())
                        listener.onProgress(baseData.size.toLong(), baseData.size.toLong(), 1, 1, "base.bin", baseData.size.toLong(), false)
                        listener.onComplete(true, false, false, "", baseData.size.toLong(), 1)
                    } else if (kind == GogNative.KIND_GEN2_CHUNKS && label.contains("product=2")) {
                        assertFalse("corrupt unhashed pre-existing file should be deleted before Gen2Chunks runs", corruptUnhashed.exists())
                        if (!dlcExpiredOnce) {
                            dlcExpiredOnce = true
                            listener.onComplete(false, false, true, "HTTP 403", 0L, 0)
                        } else {
                            File(installDir, "dlc.bin").writeBytes(dlcData)
                            listener.onBytes(dlcData.size.toLong(), dlcData.size.toLong())
                            listener.onProgress(dlcData.size.toLong(), dlcData.size.toLong(), 1, 1, "dlc.bin", dlcData.size.toLong(), false)
                            listener.onComplete(true, false, false, "", dlcData.size.toLong(), 1)
                        }
                    } else if (kind == GogNative.KIND_MAINTENANCE) {
                        val planJson = JSONObject(depotManifests[0])
                        assertEquals(listOf("stored.bin"), planJson.getJSONArray("files").objects().map { it.getString("path") })
                        File(installDir, "stored.bin").writeBytes(storedData)
                        listener.onBytes(storedData.size.toLong(), storedData.size.toLong())
                        listener.onProgress(storedData.size.toLong(), storedData.size.toLong(), 1, 1, "stored.bin", storedData.size.toLong(), false)
                        listener.onComplete(true, false, false, "", storedData.size.toLong(), 1)
                    } else {
                        error("Unexpected engine call: kind=$kind label=$label")
                    }
                    return calls.size.toLong()
                }
                override fun cancel(handle: Long) {}
                override fun release(handle: Long) {}
            }

            val cb = object : GogDownloadManager.Callback {
                override fun onProgress(message: String, pct: Int) {}
                override fun onBytes(done: Long, total: Long, speedBps: Long) { reportedProgress.add(done to total) }
            }
            GogMaintenance.transfer(
                context = app,
                proposal = proposal,
                handle = null,
                stop = AtomicBoolean(false),
                callback = cb,
                precheckedRequired = 0L,
                freshInstall = true,
                engine = engine,
                fetchLinks = {
                    linkFetches++
                    JSONObject()
                        .put("1", JSONArray().put("https://cdn1.gog.com/p1/{GALAXY_PATH}?attempt=$linkFetches"))
                        .put("2", JSONArray().put("https://cdn2.gog.com/p2/?attempt=$linkFetches"))
                },
            )

            assertEquals(2, linkFetches)
            assertEquals(4, calls.size)
            assertEquals(GogNative.KIND_GEN2_CHUNKS, calls[0].kind)
            assertEquals(96, calls[0].workers)
            assertEquals(com.droiddeck.launcher.stores.download.StoreDownloadTier.MAX.processWorkers, calls[0].processWorkers)
            assertTrue(calls[0].sortLargestFirst)
            assertEquals(listOf("https://cdn1.gog.com/p1?attempt=1"), calls[0].cdnBases)
            // Product 1 is skipped on attempt 2 after succeeding on attempt 1; product 2 retries with refreshed link.
            assertTrue(calls[1].label.contains("product=2"))
            assertEquals(listOf("https://cdn2.gog.com/p2?attempt=1"), calls[1].cdnBases)
            assertTrue(calls[2].label.contains("product=2"))
            assertEquals(listOf("https://cdn2.gog.com/p2?attempt=2"), calls[2].cdnBases)
            assertEquals(GogNative.KIND_MAINTENANCE, calls[3].kind)
            assertEquals(1, calls[3].workers)

            assertArrayEquals(baseData, File(folder, "base.bin").readBytes())
            assertArrayEquals(dlcData, File(folder, "dlc.bin").readBytes())
            assertArrayEquals(storedData, File(folder, "stored.bin").readBytes())
            assertTrue(File(folder, "EmptyDir").isDirectory)
            assertTrue(File(folder, "zero.dat").isFile)
            assertEquals(0L, File(folder, "zero.dat").length())
            // Missing SHA-256 on unhashed dlc.bin is populated after parallel transfer.
            assertEquals(GogFiles.hash(File(folder, "dlc.bin"), "SHA-256"), files.getJSONObject(3).getString("sha256"))
            assertTrue(reportedProgress.zipWithNext().all { (a, b) -> b.first >= a.first })
        } finally {
            org.robolectric.shadows.ShadowStatFs.reset()
            com.droiddeck.launcher.session.SessionPrefs.setGameStoresSpeedTier(app, com.droiddeck.launcher.stores.download.StoreDownloadTier.FAST.id)
        }
    }

    @Test fun transferStopsPromptlyWhenCancelledDuringParallelGen2() {
        val app = RuntimeEnvironment.getApplication()
        val folder = temporary.newFolder()
        org.robolectric.shadows.ShadowStatFs.registerStats(folder, 1024 * 1024, 1024 * 1024, 1024 * 1024)
        try {
            val compChunk = JSONObject()
                .put("md5", "a".repeat(32))
                .put("compressedMd5", "b".repeat(32))
                .put("size", 100L)
                .put("compressedSize", 60L)
            val files = JSONArray()
                .put(JSONObject().put("path", "base.bin").put("size", 100L).put("md5", "a".repeat(32)).put("product", "1").put("chunks", JSONArray().put(compChunk)))
                .put(JSONObject().put("path", "dlc.bin").put("size", 100L).put("md5", "a".repeat(32)).put("product", "2").put("chunks", JSONArray().put(compChunk)))
            val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1", "2"), files = files)
            val proposal = GogMaintenance.Proposal(folder, GogInstallRecord("1", "depot"), target, GogOperation.UPDATE, 120L, 200L)
            val stop = AtomicBoolean(false)
            val started = ArrayList<String>()
            val cancelled = AtomicBoolean(false)
            val released = AtomicBoolean(false)
            val engine = object : GogMaintenance.NativeEngine {
                override fun isAvailable(): Boolean = true
                override fun start(
                    kind: Int, depotManifests: Array<String>, cdnBases: Array<String>, installDir: String, skipPaths: Array<String>,
                    caBundlePath: String, maxWorkers: Int, processWorkers: Int, sortLargestFirst: Boolean, label: String, listener: GogNative.Listener,
                ): Long {
                    started.add(label)
                    Thread {
                        stop.set(true)
                        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                        while (!cancelled.get() && System.nanoTime() < deadline) Thread.sleep(10)
                        listener.onComplete(false, true, false, "cancelled", 0L, 0)
                    }.apply { isDaemon = true; start() }
                    return 42L
                }
                override fun cancel(handle: Long) { if (handle == 42L) cancelled.set(true) }
                override fun release(handle: Long) { if (handle == 42L) released.set(true) }
            }
            GogMaintenance.transfer(
                context = app,
                proposal = proposal,
                handle = null,
                stop = stop,
                freshInstall = true,
                engine = engine,
                fetchLinks = {
                    JSONObject()
                        .put("1", JSONArray().put("https://cdn1.gog.com/p1"))
                        .put("2", JSONArray().put("https://cdn2.gog.com/p2"))
                },
            )
            assertEquals(1, started.size)
            assertTrue(cancelled.get())
            assertTrue(released.get())
        } finally {
            org.robolectric.shadows.ShadowStatFs.reset()
        }
    }

    @Test fun transferKeepsExistingInventoryUpdatesOnMaintenancePath() {
        val app = RuntimeEnvironment.getApplication()
        val folder = temporary.newFolder()
        org.robolectric.shadows.ShadowStatFs.registerStats(folder, 1024 * 1024, 1024 * 1024, 1024 * 1024)
        try {
            val data = "updated".toByteArray()
            val md5 = GogFiles.hash(File(folder, "tmp-u").apply { writeBytes(data) })
            File(folder, "tmp-u").delete()
            val compChunk = JSONObject()
                .put("md5", md5)
                .put("compressedMd5", "b".repeat(32))
                .put("size", data.size.toLong())
                .put("compressedSize", 5L)
            val files = JSONArray()
                .put(JSONObject().put("path", "game.bin").put("size", data.size.toLong()).put("md5", md5).put("product", "1").put("chunks", JSONArray().put(compChunk)))
            val before = GogInstallRecord("1", "depot", generation = 2, build = "old")
            val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1"), files = files)
            val proposal = GogMaintenance.Proposal(folder, before, target, GogOperation.UPDATE, 5L, data.size.toLong())
            val kinds = ArrayList<Int>()
            val engine = object : GogMaintenance.NativeEngine {
                override fun isAvailable(): Boolean = true
                override fun start(
                    kind: Int, depotManifests: Array<String>, cdnBases: Array<String>, installDir: String, skipPaths: Array<String>,
                    caBundlePath: String, maxWorkers: Int, processWorkers: Int, sortLargestFirst: Boolean, label: String, listener: GogNative.Listener,
                ): Long {
                    kinds.add(kind)
                    File(installDir, "game.bin").writeBytes(data)
                    listener.onComplete(true, false, false, "", data.size.toLong(), 1)
                    return 1L
                }
                override fun cancel(handle: Long) {}
                override fun release(handle: Long) {}
            }
            GogMaintenance.transfer(
                context = app,
                proposal = proposal,
                handle = null,
                stop = AtomicBoolean(false),
                engine = engine,
                fetchLinks = { JSONObject().put("1", JSONArray().put("https://cdn1.gog.com/p1")) },
            )
            assertEquals(listOf(GogNative.KIND_MAINTENANCE), kinds)
        } finally {
            org.robolectric.shadows.ShadowStatFs.reset()
        }
    }

    @Test fun planParallelGen2DefersBhtmpCollisionsAndMismatchedEmptyDigestsToFallback() {
        val compChunk = JSONObject()
            .put("md5", "a".repeat(32))
            .put("compressedMd5", "b".repeat(32))
            .put("size", 200L)
            .put("compressedSize", 100L)
        val files = JSONArray()
            .put(JSONObject().put("path", "a.bin.bhtmp").put("size", 200L).put("md5", "a".repeat(32)).put("chunks", JSONArray().put(compChunk)).put("product", "1"))
            .put(JSONObject().put("path", "a.bin").put("size", 200L).put("md5", "a".repeat(32)).put("chunks", JSONArray().put(compChunk)).put("product", "2"))
            .put(JSONObject().put("path", "ok_empty.txt").put("size", 0L).put("md5", "d41d8cd98f00b204e9800998ecf8427e").put("chunks", JSONArray()).put("product", "1"))
            .put(JSONObject().put("path", "bad_empty_md5.txt").put("size", 0L).put("md5", "0".repeat(32)).put("chunks", JSONArray()).put("product", "1"))
            .put(JSONObject().put("path", "bad_empty_sha.txt").put("size", 0L).put("sha256", "0".repeat(64)).put("chunks", JSONArray()).put("product", "1"))
        val links = JSONObject()
            .put("1", JSONArray().put("https://cdn1.gog.com/p1"))
            .put("2", JSONArray().put("https://cdn2.gog.com/p2"))
        val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1", "2"), files = files)

        val folder = temporary.newFolder()
        File(folder, "existing.bin.bhtmp").writeText("user data")
        files.put(JSONObject().put("path", "existing.bin").put("size", 200L).put("md5", "a".repeat(32)).put("chunks", JSONArray().put(compChunk)).put("product", "1"))
        val plan = GogMaintenance.planParallelGen2(target, GogInstallRecord("1", "depot"), JSONArray(), links, folder)!!
        assertEquals(listOf("1"), plan.batches.map { it.product })
        assertEquals(listOf("a.bin.bhtmp"), plan.batches[0].files.map { it.getString("path") })
        assertEquals(listOf("ok_empty.txt"), plan.emptyFiles)
        assertEquals(listOf("a.bin", "bad_empty_md5.txt", "bad_empty_sha.txt", "existing.bin"), plan.fallbackFiles.objects().map { it.getString("path") })
    }

    @Test fun transferParallelGen2IgnoresStageDeductionsInSpacePrecheck() {
        val app = RuntimeEnvironment.getApplication()
        val folder = temporary.newFolder()
        val fileSize = 200L * 1024L * 1024L
        val compSize = 100L * 1024L * 1024L
        val compChunk = JSONObject()
            .put("md5", "a".repeat(32))
            .put("compressedMd5", "b".repeat(32))
            .put("size", fileSize)
            .put("compressedSize", compSize)
        val files = JSONArray()
            .put(JSONObject().put("path", "big.pak").put("size", fileSize).put("md5", "a".repeat(32)).put("product", "1").put("chunks", JSONArray().put(compChunk)))
        val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1"), files = files)
        val before = GogInstallRecord("1", "depot")
        val stageDir = File(GogFiles.dir(folder), "stage").apply { mkdirs() }
        val stamp = java.security.MessageDigest.getInstance("MD5").digest("big.pak".toByteArray()).joinToString("") { "%02x".format(it) }
        java.io.RandomAccessFile(File(stageDir, stamp), "rw").use { it.setLength(fileSize) }

        val withStage = GogEstimate.calculate(folder, before, target, JSONArray(), reuseChunks = true, useStage = true).required
        val withoutStage = GogEstimate.calculate(folder, before, target, JSONArray(), reuseChunks = true, useStage = false).required
        assertTrue(withoutStage > withStage)

        val blockSize = 4096
        val availableBlocks = ((withStage + 10L * 1024L * 1024L) / blockSize).toInt()
        org.robolectric.shadows.ShadowStatFs.registerStats(folder, availableBlocks, availableBlocks, availableBlocks)
        try {
            var started = false
            val engine = object : GogMaintenance.NativeEngine {
                override fun isAvailable(): Boolean = true
                override fun start(
                    kind: Int, depotManifests: Array<String>, cdnBases: Array<String>, installDir: String, skipPaths: Array<String>,
                    caBundlePath: String, maxWorkers: Int, processWorkers: Int, sortLargestFirst: Boolean, label: String, listener: GogNative.Listener,
                ): Long {
                    started = true
                    listener.onComplete(false, false, false, "unexpected start", 0L, 0)
                    return 1L
                }
                override fun cancel(handle: Long) {}
                override fun release(handle: Long) {}
            }
            val proposal = GogMaintenance.Proposal(folder, before, target, GogOperation.UPDATE, compSize, fileSize)
            val err = runCatching {
                GogMaintenance.transfer(
                    context = app,
                    proposal = proposal,
                    handle = null,
                    stop = AtomicBoolean(false),
                    precheckedRequired = withStage,
                    freshInstall = true,
                    engine = engine,
                    fetchLinks = { JSONObject().put("1", JSONArray().put("https://cdn1.gog.com/p1")) },
                )
            }.exceptionOrNull()
            assertTrue(err is IllegalStateException)
            assertFalse(started)
        } finally {
            org.robolectric.shadows.ShadowStatFs.reset()
        }
    }

    @Test fun transferMixedPlanKeepsStageDeductionForFallbackSubsetOnly() {
        val app = RuntimeEnvironment.getApplication()
        val folder = temporary.newFolder()
        val parallelSize = 50L * 1024L * 1024L
        val parallelComp = 25L * 1024L * 1024L
        val fallbackSize = 200L * 1024L * 1024L
        val fallbackComp = 100L * 1024L * 1024L
        val parallelChunk = JSONObject()
            .put("md5", "a".repeat(32))
            .put("compressedMd5", "b".repeat(32))
            .put("size", parallelSize)
            .put("compressedSize", parallelComp)
        val fallbackChunk = JSONObject()
            .put("md5", "c".repeat(32))
            .put("compressedMd5", "d".repeat(32))
            .put("size", fallbackSize)
            .put("compressedSize", fallbackComp)
        val files = JSONArray()
            .put(JSONObject().put("path", "fast.pak").put("size", parallelSize).put("md5", "a".repeat(32)).put("product", "1").put("chunks", JSONArray().put(parallelChunk)))
            .put(JSONObject().put("path", "sha_only.pak").put("size", fallbackSize).put("sha256", "e".repeat(64)).put("product", "1").put("chunks", JSONArray().put(fallbackChunk)))
        val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1"), files = files)
        val before = GogInstallRecord("1", "depot")
        val stageDir = File(GogFiles.dir(folder), "stage").apply { mkdirs() }
        val stamp = java.security.MessageDigest.getInstance("MD5").digest("sha_only.pak".toByteArray()).joinToString("") { "%02x".format(it) }
        java.io.RandomAccessFile(File(stageDir, stamp), "rw").use { it.setLength(fallbackSize) }

        val splitRequired = (parallelSize + parallelComp) + fallbackComp
        val allWithoutStage = (parallelSize + parallelComp) + (fallbackSize + fallbackComp)
        assertTrue(allWithoutStage > splitRequired)

        val blockSize = 4096
        val availableBlocks = ((splitRequired + 10L * 1024L * 1024L) / blockSize).toInt()
        org.robolectric.shadows.ShadowStatFs.registerStats(folder, availableBlocks, availableBlocks, availableBlocks)
        try {
            val kinds = ArrayList<Int>()
            val engine = object : GogMaintenance.NativeEngine {
                override fun isAvailable(): Boolean = true
                override fun start(
                    kind: Int, depotManifests: Array<String>, cdnBases: Array<String>, installDir: String, skipPaths: Array<String>,
                    caBundlePath: String, maxWorkers: Int, processWorkers: Int, sortLargestFirst: Boolean, label: String, listener: GogNative.Listener,
                ): Long {
                    kinds.add(kind)
                    listener.onComplete(true, false, false, "", 0L, 1)
                    return kinds.size.toLong()
                }
                override fun cancel(handle: Long) {}
                override fun release(handle: Long) {}
            }
            val proposal = GogMaintenance.Proposal(folder, before, target, GogOperation.UPDATE, parallelComp + fallbackComp, parallelSize + fallbackSize)
            GogMaintenance.transfer(
                context = app,
                proposal = proposal,
                handle = null,
                stop = AtomicBoolean(false),
                precheckedRequired = splitRequired,
                freshInstall = true,
                engine = engine,
                fetchLinks = { JSONObject().put("1", JSONArray().put("https://cdn1.gog.com/p1")) },
            )
            assertEquals(listOf(GogNative.KIND_GEN2_CHUNKS, GogNative.KIND_MAINTENANCE), kinds)
        } finally {
            org.robolectric.shadows.ShadowStatFs.reset()
        }
    }

    @Test fun transferParallelGen2CarriesRetryBytesAndScalesFallbackWireProgress() {
        val app = RuntimeEnvironment.getApplication()
        val folder = temporary.newFolder()
        org.robolectric.shadows.ShadowStatFs.registerStats(folder, 1024 * 1024, 1024 * 1024, 1024 * 1024)
        try {
            val compChunk = JSONObject()
                .put("md5", "a".repeat(32))
                .put("compressedMd5", "b".repeat(32))
                .put("size", 200L)
                .put("compressedSize", 100L)
            val files = JSONArray()
                .put(JSONObject().put("path", "part1.bin").put("size", 200L).put("md5", "a".repeat(32)).put("product", "1").put("chunks", JSONArray().put(compChunk)))
                .put(JSONObject().put("path", "part2.bin").put("size", 200L).put("md5", "a".repeat(32)).put("product", "1").put("chunks", JSONArray().put(compChunk)))
                .put(JSONObject().put("path", "sha_only.bin").put("size", 200L).put("sha256", "d".repeat(64)).put("product", "1").put("chunks", JSONArray().put(compChunk)))
            val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1"), files = files)
            val proposal = GogMaintenance.Proposal(folder, GogInstallRecord("1", "depot"), target, GogOperation.UPDATE, 300L, 600L)
            val byteReports = ArrayList<Pair<Long, Long>>()
            val callback = object : GogDownloadManager.Callback {
                override fun onProgress(message: String, pct: Int) {}
                override fun onBytes(done: Long, total: Long, speedBps: Long) { byteReports.add(done to total) }
            }
            var gen2Attempts = 0
            val engine = object : GogMaintenance.NativeEngine {
                override fun isAvailable(): Boolean = true
                override fun start(
                    kind: Int, depotManifests: Array<String>, cdnBases: Array<String>, installDir: String, skipPaths: Array<String>,
                    caBundlePath: String, maxWorkers: Int, processWorkers: Int, sortLargestFirst: Boolean, label: String, listener: GogNative.Listener,
                ): Long {
                    if (kind == GogNative.KIND_GEN2_CHUNKS) {
                        gen2Attempts++
                        if (gen2Attempts == 1) {
                            listener.onProgress(200L, 400L, 1, 2, "part1.bin", 200L, false)
                            listener.onBytes(200L, 400L)
                            listener.onComplete(false, false, true, "HTTP 403", 200L, 1)
                        } else {
                            listener.onProgress(0L, 400L, 1, 2, "part1.bin", 200L, true)
                            listener.onBytes(50L, 400L)
                            listener.onProgress(200L, 400L, 2, 2, "part2.bin", 200L, false)
                            listener.onBytes(450L, 400L)
                            listener.onComplete(true, false, false, "", 200L, 2)
                        }
                    } else {
                        listener.onBytes(50L, 100L)
                        listener.onBytes(100L, 100L)
                        listener.onComplete(true, false, false, "", 100L, 1)
                    }
                    return gen2Attempts.toLong() + 1L
                }
                override fun cancel(handle: Long) {}
                override fun release(handle: Long) {}
            }
            GogMaintenance.transfer(
                context = app,
                proposal = proposal,
                handle = null,
                stop = AtomicBoolean(false),
                callback = callback,
                freshInstall = true,
                engine = engine,
                fetchLinks = { JSONObject().put("1", JSONArray().put("https://cdn1.gog.com/p1")) },
            )
            assertEquals(2, gen2Attempts)
            assertTrue(byteReports.contains(250L to 600L))
            assertTrue(byteReports.contains(400L to 600L))
            assertTrue(byteReports.contains(500L to 600L))
            assertTrue(byteReports.none { it.first > 600L || it.second > 600L })
            assertEquals(600L to 600L, byteReports.last())
        } finally {
            org.robolectric.shadows.ShadowStatFs.reset()
        }
    }

    @Test fun transferParallelGen2MarksExecutableFilesAndPublishesMonotonicFileCounts() {
        val app = RuntimeEnvironment.getApplication()
        val folder = temporary.newFolder()
        org.robolectric.shadows.ShadowStatFs.registerStats(folder, 1024 * 1024, 1024 * 1024, 1024 * 1024)
        try {
            val data = "program".toByteArray()
            val md5 = java.security.MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }
            val chunk = JSONObject()
                .put("md5", md5)
                .put("compressedMd5", "b".repeat(32))
                .put("size", data.size.toLong())
                .put("compressedSize", data.size.toLong())
            val resumedExec = File(folder, "Game.app/Contents/MacOS/resumed").apply {
                parentFile!!.mkdirs()
                writeBytes(data)
                setExecutable(false, false)
            }
            val files = JSONArray()
                .put(JSONObject().put("path", "Game.app/Contents/MacOS/game").put("size", data.size.toLong()).put("md5", md5).put("product", "1").put("executable", true).put("chunks", JSONArray().put(chunk)))
                .put(JSONObject().put("path", "Game.app/Contents/MacOS/resumed").put("size", data.size.toLong()).put("md5", md5).put("product", "1").put("executable", true).put("chunks", JSONArray().put(chunk)))
                .put(JSONObject().put("path", "Game.app/Contents/Resources/data.bin").put("size", data.size.toLong()).put("md5", md5).put("product", "1").put("chunks", JSONArray().put(chunk)))
            val target = GogInstallRecord("1", "depot", generation = 2, products = listOf("1"), files = files)
            val proposal = GogMaintenance.Proposal(folder, GogInstallRecord("1", "depot"), target, GogOperation.UPDATE, data.size * 3L, data.size * 3L)
            val stageCounts = ArrayList<Int>()
            val callback = object : GogDownloadManager.Callback {
                override fun onProgress(message: String, pct: Int) {}
                override fun onStage(stage: String, done: Long, total: Long, itemsDone: Int, itemsTotal: Int) { stageCounts.add(itemsDone) }
            }
            val engine = object : GogMaintenance.NativeEngine {
                override fun isAvailable(): Boolean = true
                override fun start(
                    kind: Int, depotManifests: Array<String>, cdnBases: Array<String>, installDir: String, skipPaths: Array<String>,
                    caBundlePath: String, maxWorkers: Int, processWorkers: Int, sortLargestFirst: Boolean, label: String, listener: GogNative.Listener,
                ): Long {
                    File(folder, "Game.app/Contents/MacOS/game").apply { parentFile!!.mkdirs(); writeBytes(data); setExecutable(false, false) }
                    File(folder, "Game.app/Contents/Resources/data.bin").apply { parentFile!!.mkdirs(); writeBytes(data); setExecutable(false, false) }
                    listener.onProgress(data.size.toLong(), data.size * 3L, 2, 3, "Game.app/Contents/MacOS/game", data.size.toLong(), false)
                    listener.onProgress(data.size.toLong(), data.size * 3L, 1, 3, "Game.app/Contents/MacOS/resumed", data.size.toLong(), true)
                    listener.onProgress(data.size * 3L, data.size * 3L, 3, 3, "Game.app/Contents/Resources/data.bin", data.size.toLong(), false)
                    listener.onComplete(true, false, false, "", data.size * 3L, 3)
                    return 1L
                }
                override fun cancel(handle: Long) {}
                override fun release(handle: Long) {}
            }
            GogMaintenance.transfer(
                context = app,
                proposal = proposal,
                handle = null,
                stop = AtomicBoolean(false),
                callback = callback,
                freshInstall = true,
                engine = engine,
                fetchLinks = { JSONObject().put("1", JSONArray().put("https://cdn1.gog.com/p1")) },
            )
            assertTrue(File(folder, "Game.app/Contents/MacOS/game").canExecute())
            assertTrue(resumedExec.canExecute())
            assertFalse(File(folder, "Game.app/Contents/Resources/data.bin").canExecute())
            assertEquals(listOf(2, 3), stageCounts)
        } finally {
            org.robolectric.shadows.ShadowStatFs.reset()
        }
    }
}
