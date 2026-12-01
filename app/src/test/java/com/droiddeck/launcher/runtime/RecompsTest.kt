package com.droiddeck.launcher.runtime

import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RecompsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val bundled by lazy { RecompCatalog.parse(File("src/main/assets/${RecompCatalog.BUNDLED}").readText())!! }

    @Test fun theBundledCatalogParsesAndEveryEntryHasARunnableBuild() {
        assertTrue(bundled.size >= 1000)
        assertEquals(bundled.size, bundled.map { it.id }.distinct().size)
        for (e in bundled) {
            assertNotNull(e.id, e.preferred())
            assertTrue(e.id, e.sources.isNotEmpty())
            e.android?.let { assertNotNull(e.id, it.pkg); assertNotNull(e.id, it.url) }
            if (e.data.kind == RecompCatalog.DataKind.STORE) {
                assertTrue(e.id, e.data.stores.isNotEmpty())
                assertNotNull(e.id, e.data.probe)
            }
        }
        val zelda = bundled.first { it.id == "zelda64recomp" }
        assertTrue(RecompCatalog.SOURCE_DROIDDECK in zelda.sources && RecompCatalog.SOURCE_RECOMP_LAUNCHER in zelda.sources)
        assertTrue(bundled.any { RecompCatalog.SOURCE_RECOMPA in it.sources && it.android != null })
    }

    @Test fun anAndroidBuildUsesItsOwnReleaseAndUrl() {
        val e = RecompCatalog.parse("""{"schema":1,"recomps":[{"id":"a","name":"A","repo":"o/r","release":{"tag":"v9"},
            "android_release":{"tag":"apk-3","published":"p3"},"sources":["recompa"],"popularity":5,
            "builds":{"linux-x64":{"asset":"x","file":"x.zip"},"android":{"asset":"a","file":"a.apk","url":"https://h/a.apk",
            "sha256":"${"c".repeat(64)}","package":"com.example.game","signer":"${"d".repeat(64)}"}}}]}""")!!.single()
        assertEquals(RecompCatalog.Platform.ANDROID, e.preferred()?.platform)
        val apk = RecompInstaller.pinned(e, e.android!!)!!
        assertEquals("apk-3", apk.tag)
        assertEquals("https://h/a.apk", apk.url)
        assertEquals("com.example.game", e.android!!.pkg)
        assertEquals("v9", RecompInstaller.pinned(e, e.build(RecompCatalog.Platform.LINUX_X64)!!)!!.tag)
        assertEquals(listOf(RecompCatalog.SOURCE_RECOMPA), e.sources)
        assertNull(RecompCatalog.parse("""{"schema":1,"recomps":[{"id":"b","name":"B","repo":"o/r","builds":{"android":{"asset":"a","package":"not a package"}}}]}""")!!
            .single().android!!.pkg)
    }

    @Test fun anUnnamedProgramIsGuessedFromTheArchive() {
        val root = temporary.newFolder("guess")
        fun elf(path: String, size: Int, program: Boolean) = File(root, path).apply {
            parentFile.mkdirs()
            val bytes = ByteArray(size)
            byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1).copyInto(bytes)
            bytes[16] = 3
            if (program) "/lib/ld-linux-x86-64.so.2".toByteArray().copyInto(bytes, 64)
            writeBytes(bytes)
        }
        val e = RecompCatalog.parse("""{"schema":1,"recomps":[{"id":"sonic-recomp","name":"Sonic Recompiled","repo":"o/SonicRecomp","builds":{"linux-x64":{"asset":"x"}}}]}""")!!.single()
        elf("Game/libSDL2.so", 4000, program = false)
        elf("Game/lib/helper", 9000, program = false)
        elf("Game/crashpad", 5000, program = true)
        val main = elf("Game/SonicRecompiled", 3000, program = true)
        assertEquals(main, RecompInstaller.guessEntry(root, e))
        val image = File(root, "Game/Sonic.AppImage").apply { writeText("x") }
        assertEquals(image, RecompInstaller.guessEntry(root, e))
    }

    @Test fun nativeArmIsPreferredOverFexAndFexOverProton() {
        val zelda = bundled.first { it.id == "zelda64recomp" }
        assertEquals(RecompCatalog.Platform.LINUX_ARM64, zelda.preferred()?.platform)
        assertEquals(RecompCatalog.Platform.LINUX_X64, bundled.first { it.id == "ironwail" }.preferred()?.platform)
        assertEquals(RecompCatalog.Platform.ANDROID, bundled.first { it.id == "unleashedrecomp" }.preferred()?.platform)
        assertTrue(bundled.any { it.preferred()?.platform == RecompCatalog.Platform.WINDOWS_X64 })
    }

    @Test fun aNewerSchemaAndBadEntriesAreRefused() {
        assertNull(RecompCatalog.parse("""{"schema": 99, "recomps": []}"""))
        val list = RecompCatalog.parse("""{"schema":1,"recomps":[
            {"id":"ok","name":"Ok","repo":"a/b","builds":{"linux-x64":{"asset":"x","entry":"x"}}},
            {"id":"../evil","name":"Bad","repo":"a/b"},
            {"id":"bad-repo","name":"Bad","repo":"https://evil"},
            {"id":"probe","name":"P","repo":"a/b","data":{"kind":"store","stores":[{"store":"steam","id":"1"},{"store":"nowhere","id":"2"}],"probe":"../etc"}}
        ]}""")!!
        assertEquals(listOf("ok", "probe"), list.map { it.id })
        assertNull(list[1].data.probe)
        assertEquals(listOf(Store.STEAM), list[1].data.stores.map { it.store })
    }

    @Test fun theNewestStableReleaseWithAMatchingAssetIsPicked() {
        val body = """[
          {"tag_name":"v3","draft":true,"assets":[{"name":"Game-Linux-ARM64.zip","browser_download_url":"https://d/3"}]},
          {"tag_name":"v2-rc","prerelease":true,"published_at":"2026-02-01T00:00:00Z","assets":[{"name":"Game-Linux-ARM64.zip","browser_download_url":"https://d/2"}]},
          {"tag_name":"v1","published_at":"2026-01-01T00:00:00Z","assets":[
            {"name":"Game-Windows.zip","browser_download_url":"https://d/w"},
            {"name":"Game-Linux-ARM64.zip","browser_download_url":"https://d/1","digest":"sha256:${"a".repeat(64)}"}]}
        ]"""
        val asset = Regex("^Game-Linux-ARM64\\.zip$", RegexOption.IGNORE_CASE)
        val stable = RecompInstaller.pickRelease(body, asset, prerelease = false)!!
        assertEquals("v1", stable.tag)
        assertEquals("https://d/1", stable.url)
        assertEquals("a".repeat(64), stable.sha256)
        assertEquals("v2-rc", RecompInstaller.pickRelease(body, asset, prerelease = true)!!.tag)
        assertNull(RecompInstaller.pickRelease(body, Regex("macOS"), prerelease = false))
    }

    @Test fun aPinnedReleaseDownloadsStraightFromTheReleaseWithItsDigest() {
        val e = RecompCatalog.parse("""{"schema":1,"recomps":[{"id":"z","name":"Z","repo":"o/r","release":{"tag":"v 1+2","published":"p"},
            "builds":{"linux-arm64":{"asset":"x","entry":"z","file":"Z Linux.zip","sha256":"${"B".repeat(64)}"},
                      "linux-x64":{"asset":"y","entry":"z","file":"../bad","sha256":"short"}}}]}""")!!.single()
        val arm = RecompInstaller.pinned(e, e.build(RecompCatalog.Platform.LINUX_ARM64)!!)!!
        assertEquals("https://github.com/o/r/releases/download/v%201%2B2/Z%20Linux.zip", arm.url)
        assertEquals("b".repeat(64), arm.sha256)
        assertEquals("v 1+2", arm.tag)
        assertNull(RecompInstaller.pinned(e, e.build(RecompCatalog.Platform.LINUX_X64)!!))
        val installed = RecompInstaller.Installed("z", "script:z", "v 1+2", "p", "linux-arm64", temporary.root)
        assertTrue(!RecompInstaller.isNewer(arm, installed))
        assertTrue(RecompInstaller.isNewer(RecompInstaller.Release("v2", "q", "", "", null), installed))
    }

    @Test fun theWrapperPassesTheLinkedFolderOnlyWhenOneIsLinked() {
        val app = temporary.newFolder("app")
        val files = File(app, "files/Game-1.0").apply { mkdirs() }
        File(files, "game").apply {
            writeText("#!/bin/sh\necho \"cwd=\$PWD\"\nfor a in \"\$@\"; do echo \"arg=\$a\"; done\n")
            setExecutable(true)
        }
        val build = RecompCatalog.Build(RecompCatalog.Platform.LINUX_X64, Regex("x"), "game", listOf("--data-dir", "{data}", "-x", "it's"), inData = false)
        val wrapper = File(app, "files/${RecompInstaller.WRAPPER}").apply { writeText(RecompInstaller.wrapper("Game-1.0/game", build)) }
        assertEquals(listOf("cwd=${app.canonicalPath}/files"), run(wrapper, "files").filter { it.startsWith("cwd") }.map { it.replace(app.path, app.canonicalPath) })
        assertEquals(emptyList<String>(), run(wrapper, "files").filter { it.startsWith("arg") })
        val data = temporary.newFolder("Game Data")
        File(app, RecompInstaller.META_DATA).writeText(data.path)
        assertEquals(listOf("arg=--data-dir", "arg=${data.path}", "arg=-x", "arg=it's", "arg=extra"),
            run(wrapper, "files", "extra").filter { it.startsWith("arg") })
        val inData = RecompCatalog.Build(RecompCatalog.Platform.LINUX_X64, Regex("x"), "game", emptyList(), inData = true)
        wrapper.writeText(RecompInstaller.wrapper("Game-1.0/game", inData))
        assertEquals(listOf("cwd=${data.canonicalPath}"), run(wrapper, "files").filter { it.startsWith("cwd") }.map { it.replace(data.path, data.canonicalPath) })
    }

    private fun run(wrapper: File, cwd: String, vararg args: String): List<String> {
        val p = ProcessBuilder(listOf("/bin/sh", wrapper.name) + args).directory(File(wrapper.parentFile.parentFile, cwd)).redirectErrorStream(true).start()
        p.waitFor(10, TimeUnit.SECONDS)
        return p.inputStream.bufferedReader().readLines()
    }

    @Test fun theEntryIsFoundInsideAVersionedFolder() {
        val root = temporary.newFolder("stage")
        File(root, "ironwail-0.8.2-linux-x64").mkdirs()
        File(root, "ironwail-0.8.2-linux-x64/ironwail").writeText("x")
        File(root, "ironwail-0.8.2-linux-x64/ironwail.pak").writeText("x")
        assertEquals("ironwail-0.8.2-linux-x64/ironwail", RecompInstaller.findEntry(root, "ironwail")!!.relativeTo(root).path)
        assertNull(RecompInstaller.findEntry(root, "missing"))
    }

    @Test fun gameFilesAreProbedWithoutCaseAtTheShallowestFolder() {
        val install = temporary.newFolder("Quake")
        File(install, "rerelease/id1").mkdirs()
        File(install, "rerelease/id1/pak0.pak").writeText("x")
        File(install, "Id1").mkdirs()
        File(install, "Id1/PAK0.PAK").writeText("x")
        assertEquals(install, RecompData.probeDir(install, "id1/pak0.pak"))
        File(install, "Id1/PAK0.PAK").delete()
        assertEquals(File(install, "rerelease"), RecompData.probeDir(install, "id1/pak0.pak"))
        assertNull(RecompData.probeDir(install, "DIABDAT.MPQ"))
    }

    @Test fun storeDataResolvesToTheInstalledCopyThenOwnershipThenAStoreLink() {
        val quake = bundled.first { it.id == "ironwail" }
        val dir = temporary.newFolder("steamapps", "common", "Quake")
        File(dir, "id1").mkdirs()
        File(dir, "id1/PAK0.PAK").writeText("x")
        val gogInstall = RecompData.Install(Store.GOG, "1440166133", temporary.newFolder("gog-quake"), "/root/Games/Stores/GOG/Quake")
        val steamInstall = RecompData.Install(Store.STEAM, "2310", dir, "/root/.local/share/Steam/steamapps/common/Quake")
        val found = RecompData.resolve(quake, RecompData.Inputs(listOf(gogInstall, steamInstall), emptySet(), emptyMap()))
        found as RecompData.State.Found
        assertEquals(Store.STEAM, found.store)
        assertEquals("/root/.local/share/Steam/steamapps/common/Quake", found.guest)

        val incomplete = RecompData.resolve(quake, RecompData.Inputs(listOf(gogInstall), emptySet(), emptyMap()))
        assertEquals(Store.GOG, (incomplete as RecompData.State.Incomplete).store)

        val item = CatalogItem(Store.GOG, "1440166133", "Quake", null)
        val owned = RecompData.resolve(quake, RecompData.Inputs(emptyList(), setOf(RecompData.key(Store.GOG, "1440166133")), mapOf(RecompData.key(Store.GOG, "1440166133") to item)))
        assertEquals(item, (owned as RecompData.State.Owned).item)

        val missing = RecompData.resolve(quake, RecompData.Inputs(emptyList(), emptySet(), emptyMap()))
        assertEquals(listOf(Store.STEAM, Store.GOG), (missing as RecompData.State.Missing).refs.map { it.store })

        assertTrue(RecompData.resolve(bundled.first { it.id == "zelda64recomp" }, RecompData.Inputs(emptyList(), emptySet(), emptyMap())) is RecompData.State.BringYourOwn)
    }

    @Test fun aNestedFolderInTheInstallGivesANestedGuestPath() {
        val diablo = bundled.first { it.id == "devilutionx" }
        val host = temporary.newFolder("Diablo")
        File(host, "hellfire").mkdirs()
        File(host, "hellfire/diabdat.mpq").writeText("x")
        val state = RecompData.resolve(diablo, RecompData.Inputs(listOf(RecompData.Install(Store.GOG, "1412601690", host, "/mnt/droiddeck-stores/abc/GOG/Diablo")), emptySet(), emptyMap()))
        assertEquals("/mnt/droiddeck-stores/abc/GOG/Diablo/hellfire", (state as RecompData.State.Found).guest)
    }
}
