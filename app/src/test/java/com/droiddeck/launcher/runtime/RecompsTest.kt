package com.droiddeck.launcher.runtime

import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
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

    private val launcherFeed = JSONObject("""{"apps":[
        {"id":"zelda64recomp","name":"Zelda 64: Recompiled","game":"The Legend of Zelda: Majora's Mask","origin":"n64",
         "repo":"Zelda64Recomp/Zelda64Recomp","tag":"v1.2.2","released_at":"2025-08-27T00:58:35Z","downloads":415396,
         "assets":{"windows":"Zelda64Recompiled-*-Windows.zip","linux":"Zelda64Recompiled-*-Linux-X64.zip","macos":"Z-*-macOS.zip"},
         "files":{"windows":{"name":"Zelda64Recompiled-v1.2.2-Windows.zip","sha256":"${"a".repeat(64)}"}},
         "needs":"Your own copy of The Legend of Zelda: Majora's Mask","boot":{"kind":"portable","start":"Zelda64Recompiled.exe"}},
        {"id":"ironwail","name":"Ironwail","game":"Quake","origin":"pc","repo":"andrei-drexler/ironwail","tag":"v0.8.2","downloads":10,
         "assets":{"linux":"ironwail-*-linux-x64.tar.gz","windows":"ironwail-*-win32.zip"},"boot":{"start_linux":"ironwail"},
         "needs":"Your Quake id1 folder"},
        {"id":"otherm","name":"Other M","origin":"wii","repo":"o/otherm","tag":"1.0","assets":{"windows":"OtherM.zip","linux":"OtherM-Flatpak.zip"},
         "setup_required":true,"setup_steps":["Run setup.bat once.","Then play."]},
        {"id":"gone","name":"Gone","repo":"o/gone","archived":true,"assets":{"windows":"g.zip"}},
        {"id":"tool","name":"Tool","repo":"o/tool","boot":{"kind":"not-a-game"},"assets":{"windows":"t.zip"}},
        {"id":"lab","name":"Lab","repo":"git.example/x/y","host":"gitlab","assets":{"windows":"l.zip"}}
    ]}""")

    private val recompaFeed = JSONObject("""{"ports":[
        {"id":"zelda","name":"Majora","upstream":"https://github.com/Zelda64Recomp/Zelda64Recomp","original_platform":"n64",
         "requirements":{"abi":["arm64-v8a"],"min_sdk":24},"forks":[
          {"repo":"x/Zelda-Android","name":"Zelda Android","package":"com.z.mm","signer_sha256":"${"b".repeat(64)}","downloads":9,
           "release":{"tag":"a1","published_at":"p","asset":{"name":"z.apk","url":"https://h/z.apk","sha256":"${"c".repeat(64)}"}}},
          {"repo":"x/unsigned","package":"com.z.other","downloads":99,"release":{"tag":"t","asset":{"name":"u.apk","url":"https://h/u.apk"}}}]},
        {"id":"sm64","name":"SM64","upstream":"https://github.com/o/sm64","original_platform":"n64","type":"decomp",
         "assets":[{"label":"SM64 ROM","accepted":[{"sha1":"9BEF1128717F958171A4AFAC3ED78EE2BB4E86CE"}],"instructions_md":"Pick `sm64.z64`.\n"}],
         "forks":[{"repo":"y/sm64","package":"com.y.sm64","signer_sha256":"${"d".repeat(64)}",
          "release":{"tag":"r2","asset":{"name":"sm64.apk","url":"https://h/s.apk","sha256":"${"e".repeat(64)}"}}}]},
        {"id":"x86only","upstream":"https://github.com/o/x","requirements":{"abi":["x86_64"]},"forks":[]},
        {"id":"recompa-app","upstream":"https://github.com/kalasyan/recompa","forks":[{"repo":"kalasyan/recompa","package":"io.github.kalasyan.recompa",
         "signer_sha256":"${"f".repeat(64)}","release":{"tag":"v1","asset":{"name":"r.apk","url":"https://h/r.apk","sha256":"${"f".repeat(64)}"}}}]}
    ]}""")

    private val merged by lazy { RecompCatalog.merge(RecompCatalog.fromRecompLauncher(launcherFeed), RecompCatalog.fromRecompa(recompaFeed)) }
    private fun entry(id: String) = merged.first { it.id == id }

    @Test fun recompLauncherAppsBecomeRunnableBuildsAndTheRestIsLeftOut() {
        assertEquals(listOf("zelda64recomp", "ironwail", "otherm", "sm64"), merged.map { it.id })
        val z = entry("zelda64recomp")
        assertEquals("N64", z.origin)
        assertEquals(setOf(RecompCatalog.Platform.LINUX_X64, RecompCatalog.Platform.WINDOWS_X64, RecompCatalog.Platform.ANDROID), z.builds.map { it.platform }.toSet())
        val win = z.build(RecompCatalog.Platform.WINDOWS_X64)!!
        assertEquals("Zelda64Recompiled.exe", win.entry)
        assertEquals("a".repeat(64), win.sha256)
        assertTrue(z.build(RecompCatalog.Platform.LINUX_X64)!!.asset.matches("Zelda64Recompiled-v1.2.2-Linux-X64.zip"))
        assertNull(z.build(RecompCatalog.Platform.LINUX_X64)!!.file)
        assertNull(entry("ironwail").build(RecompCatalog.Platform.WINDOWS_X64))
        assertEquals("ironwail", entry("ironwail").build(RecompCatalog.Platform.LINUX_X64)!!.entry)
        val m = entry("otherm")
        assertEquals(listOf(RecompCatalog.Platform.WINDOWS_X64), m.builds.map { it.platform })
        assertEquals("OtherM.zip", m.builds.single().file)
        assertEquals("Run setup.bat once. Then play.", m.setup)
        assertEquals("Wii", m.origin)
    }

    @Test fun recompaPortsAddSignedApksAndTheirRomNeeds() {
        val z = entry("zelda64recomp")
        assertEquals(listOf(RecompCatalog.RECOMP_LAUNCHER.id, RecompCatalog.RECOMPA.id), z.sources)
        assertEquals(RecompCatalog.Platform.ANDROID, z.preferred()?.platform)
        val apk = z.android!!
        assertEquals("com.z.mm", apk.pkg)
        assertEquals("b".repeat(64), apk.signer)
        val pin = RecompInstaller.pinned(z, apk)!!
        assertEquals("https://h/z.apk", pin.url)
        assertEquals("a1", pin.tag)
        assertEquals("c".repeat(64), pin.sha256)
        val s = entry("sm64")
        assertEquals(listOf(RecompCatalog.RECOMPA.id), s.sources)
        assertEquals(RecompCatalog.DataKind.ROM, s.data.kind)
        assertEquals(listOf("9bef1128717f958171a4afac3ed78ee2bb4e86ce"), s.data.sha1)
        assertEquals("Pick sm64.z64.", s.data.note)
    }

    @Test fun aNamedReleaseFileDownloadsWithoutTheApi() {
        val m = entry("otherm")
        assertEquals("https://github.com/o/otherm/releases/download/1.0/OtherM.zip", RecompInstaller.pinned(m, m.builds.single())!!.url)
        assertNull(RecompInstaller.pinned(entry("ironwail"), entry("ironwail").builds.single()))
    }

    @Test fun theNewestStableReleaseWithAMatchingAssetIsPicked() {
        val body = """[
          {"tag_name":"v3","draft":true,"assets":[{"name":"Game-Linux-ARM64.zip","browser_download_url":"https://d/3"}]},
          {"tag_name":"v2-rc","prerelease":true,"assets":[{"name":"Game-Linux-ARM64.zip","browser_download_url":"https://d/2"}]},
          {"tag_name":"v1","published_at":"2026-01-01T00:00:00Z","assets":[
            {"name":"Game-Windows.zip","browser_download_url":"https://d/w"},
            {"name":"Game-Linux-ARM64.zip","browser_download_url":"https://d/1","digest":"sha256:${"a".repeat(64)}"}]}
        ]"""
        val stable = RecompInstaller.pickRelease(body, RecompCatalog.globRegex("Game-Linux-ARM64.zip"), prerelease = false)!!
        assertEquals("v1", stable.tag)
        assertEquals("a".repeat(64), stable.sha256)
        assertNull(RecompInstaller.pickRelease(body, Regex("macOS"), prerelease = false))
    }

    @Test fun pcPortsMatchOwnedGamesByTitleAndConsoleRecompsNever() {
        val steam = RecompData.Install(Store.STEAM, "Quake", temporary.newFolder("Quake"), "/root/.local/share/Steam/steamapps/common/Quake")
        val found = RecompData.resolve(entry("ironwail"), RecompData.Inputs(listOf(steam), emptyList()))
        assertEquals("/root/.local/share/Steam/steamapps/common/Quake", (found as RecompData.State.Found).guest)
        val item = CatalogItem(Store.GOG, "1", "Quake", null)
        assertTrue(RecompData.resolve(entry("ironwail"), RecompData.Inputs(emptyList(), listOf(RecompData.Owner(Store.GOG, "Quake™ GOTY Edition", item)))) is RecompData.State.Owned)
        assertTrue(RecompData.resolve(entry("ironwail"), RecompData.Inputs(emptyList(), listOf(RecompData.Owner(Store.GOG, "Quake II", item)))) is RecompData.State.BringYourOwn)
        val majora = RecompData.Install(Store.STEAM, "The Legend of Zelda: Majora's Mask", temporary.root, "/x")
        assertTrue(RecompData.resolve(entry("zelda64recomp"), RecompData.Inputs(listOf(majora), emptyList())) is RecompData.State.BringYourOwn)
    }

    @Test fun titlesFollowDecompBuddysRules() {
        assertTrue(RecompData.sameGame("Fallout 2", "Fallout 2: A Post Nuclear Role Playing Game"))
        assertTrue(RecompData.sameGame("The Elder Scrolls III: Morrowind", "The Elder Scrolls III: Morrowind® Game of the Year Edition"))
        assertTrue(RecompData.sameGame("Civilization II", "Sid Meier's Civilization II"))
        assertTrue(RecompData.sameGame("Diablo", "Diablo + Hellfire".replace(" + Hellfire", " Gold")))
        assertTrue(!RecompData.sameGame("Fallout", "Fallout 2"))
        assertTrue(!RecompData.sameGame("Quake", "Quake II"))
        assertTrue(!RecompData.sameGame("", "Quake"))
    }

    private val decompBuddyFeed = JSONObject("""{"schema":1,"games":[
        {"id":"github:diasurgical/devilutionx","slug":"diablo-pc","title":"Diablo","console":"PC (Windows)","repo":"diasurgical/DevilutionX",
         "host":"github","repoUrl":"https://github.com/diasurgical/DevilutionX","iconUrl":"https://i/d.png","downloads":50,"updatedAt":"2026-11-01T00:00:00Z",
         "platforms":["Windows","Linux","Linux (ARM)","Android"]},
        {"id":"github:zelda64recomp/zelda64recomp","slug":"majoras-mask-n64","title":"Majora's Mask","console":"Nintendo 64","repo":"Zelda64Recomp/Zelda64Recomp","host":"github"},
        {"id":"github:o/noplan","slug":"no-plan","title":"No Plan","console":"Xbox","repo":"o/noplan","host":"github"},
        {"id":"gitlab:o/lab","slug":"lab","title":"Lab","console":"PC (Windows)","repo":"o/lab","host":"gitlab"}
    ]}""")

    private val decompBuddyPlans = """{"updatedAt":"x","plans":{
        "github:diasurgical/devilutionx":{"tag":"1.5.5","generatedAt":"g","targets":{
          "linux":{"redirect_repo":null,"games":[{"game_title":"Diablo","console":"PC","build":{"method":"release","release_asset":"devilutionx-linux-x86_64.tar.xz",
             "release_tag":"1.5.5","executable":"devilutionx","scanned":{"sha256":"${"1".repeat(64)}","size":1}},
             "game_files":[{"label":"DIABDAT.MPQ from Diablo","expected_filename":"DIABDAT.MPQ","how_provided":"folder","kind":"game","accepted_formats":[".mpq"]}],
             "first_run":["a"],"notes":[],"mods":{"supported":false}}]},
          "windows":{"games":[{"game_title":"Diablo","build":{"method":"release","release_asset":"devilutionx-windows-x86_64.zip","release_tag":"1.5.5",
             "executable":"bin\\devilutionx.exe","scanned":{"sha256":"${"2".repeat(64)}"}},"game_files":[]}]},
          "android":{"games":[{"build":{"method":"release","release_asset":"devilutionx-android.apk","release_tag":"1.5.5","package_id":"org.diasurgical.devilutionx",
             "scanned":{"sha256":"${"3".repeat(64)}"}},"game_files":[]}]},
          "macos-arm64":{"games":[{"build":{"method":"release","release_asset":"d.dmg"}}]}}},
        "github:zelda64recomp/zelda64recomp":{"tag":"v1.2.2","targets":{"windows":{"games":[{"build":{"method":"source","release_asset":"x.zip"}}]}}}
    }}"""

    @Test fun decompBuddyPlansStreamIntoBuildsWithTheirProgramChecksumAndNeededFile() {
        val plans = DecompBuddyPlans.read(java.io.StringReader(decompBuddyPlans))
        assertEquals(setOf("linux", "windows", "android"), plans.getValue("github:diasurgical/devilutionx").targets.keys)
        val list = RecompCatalog.fromDecompBuddy(decompBuddyFeed, plans)
        assertEquals(listOf("diablo-pc"), list.map { it.id })
        val d = list.single()
        assertEquals("PC", d.origin)
        assertTrue(d.pc)
        val linux = d.build(RecompCatalog.Platform.LINUX_X64)!!
        assertEquals("devilutionx", linux.entry)
        assertEquals("devilutionx-linux-x86_64.tar.xz", linux.file)
        assertTrue(linux.mirrored)
        assertEquals("devilutionx.exe", d.build(RecompCatalog.Platform.WINDOWS_X64)!!.entry)
        assertEquals("org.diasurgical.devilutionx", d.android!!.pkg)
        assertNull(d.android!!.signer)
        assertEquals("DIABDAT.MPQ", d.data.file)
        assertEquals("https://github.com/diasurgical/DevilutionX/releases/download/1.5.5/devilutionx-linux-x86_64.tar.xz", RecompInstaller.pinned(d, linux)!!.url)
        assertEquals("https://files.decompbuddy.com/${"1".repeat(64)}/devilutionx-linux-x86_64.tar.xz", RecompCatalog.mirrorUrl("1".repeat(64), linux.file!!))
    }

    @Test fun decompBuddyComesFirstAndRecompaAddsItsSignerToTheSameApk() {
        val plans = DecompBuddyPlans.read(java.io.StringReader(decompBuddyPlans))
        val recompa = JSONObject("""{"ports":[{"id":"devilutionx","upstream":"https://github.com/diasurgical/devilutionX","forks":[{"repo":"diasurgical/devilutionX",
            "package":"org.diasurgical.devilutionx","signer_sha256":"${"9".repeat(64)}","downloads":1,
            "release":{"tag":"1.5.5","asset":{"name":"devilutionx-android.apk","url":"https://h/d.apk","sha256":"${"3".repeat(64)}"}}}]}]}""")
        val all = RecompCatalog.merge(RecompCatalog.fromDecompBuddy(decompBuddyFeed, plans), RecompCatalog.fromRecompLauncher(launcherFeed), RecompCatalog.fromRecompa(recompa))
        val d = all.first { it.id == "diablo-pc" }
        assertEquals(listOf(RecompCatalog.DECOMP_BUDDY.id, RecompCatalog.RECOMPA.id), d.sources)
        assertEquals("9".repeat(64), d.android!!.signer)
        assertEquals("Diablo", d.name)
        assertEquals(listOf("diablo-pc", "zelda64recomp", "ironwail", "otherm"), all.map { it.id })
    }

    @Test fun theNeededFileFindsTheFolderInsideAStoreInstall() {
        val plans = DecompBuddyPlans.read(java.io.StringReader(decompBuddyPlans))
        val d = RecompCatalog.fromDecompBuddy(decompBuddyFeed, plans).single()
        val gog = temporary.newFolder("Diablo GOG")
        File(gog, "hellfire").mkdirs()
        File(gog, "hellfire/diabdat.mpq").writeText("x")
        val install = RecompData.Install(Store.GOG, "Diablo + Hellfire".substringBefore(" +"), gog, "/root/Games/Stores/GOG/Diablo")
        val found = RecompData.resolve(d, RecompData.Inputs(listOf(install), emptyList()))
        assertEquals("/root/Games/Stores/GOG/Diablo/hellfire", (found as RecompData.State.Found).guest)
        File(gog, "hellfire/diabdat.mpq").delete()
        assertTrue(RecompData.resolve(d, RecompData.Inputs(listOf(install), emptyList())) is RecompData.State.BringYourOwn)
    }

    @Test fun theArm64TwinOfAnX64FileKeepsItsName() {
        assertEquals(listOf("Game-aarch64.tar.gz", "Game-arm64.tar.gz", "Game-ARM64.tar.gz"), RecompInstaller.armNames("Game-x86_64.tar.gz"))
        assertEquals(listOf("Zelda64Recompiled-v1.2.2-Linux-aarch64.zip", "Zelda64Recompiled-v1.2.2-Linux-arm64.zip", "Zelda64Recompiled-v1.2.2-Linux-ARM64.zip"),
            RecompInstaller.armNames("Zelda64Recompiled-v1.2.2-Linux-X64.zip"))
        assertEquals(emptyList<String>(), RecompInstaller.armNames("Game-Linux.zip"))
    }

    @Test fun theWrapperStartsTheProgramFromItsOwnFolder() {
        val files = temporary.newFolder("files")
        File(files, "Game-1.0").mkdirs()
        File(files, "Game-1.0/game").apply {
            writeText("#!/bin/sh\necho \"cwd=\$PWD\"\nfor a in \"\$@\"; do echo \"arg=\$a\"; done\n")
            setExecutable(true)
        }
        val wrapper = File(files, RecompInstaller.WRAPPER).apply { writeText(RecompInstaller.wrapper("Game-1.0/game")) }
        val p = ProcessBuilder("/bin/sh", wrapper.name, "it's").directory(files).redirectErrorStream(true).start()
        p.waitFor(10, TimeUnit.SECONDS)
        val out = p.inputStream.bufferedReader().readLines()
        assertEquals(listOf("cwd=${File(files, "Game-1.0").canonicalPath}", "arg=it's"), out.map { it.replace(files.path, files.canonicalPath) })
    }

    @Test fun theEntryIsFoundInsideAVersionedFolder() {
        val root = temporary.newFolder("stage")
        File(root, "ironwail-0.8.2-linux-x64").mkdirs()
        File(root, "ironwail-0.8.2-linux-x64/ironwail").writeText("x")
        assertEquals("ironwail-0.8.2-linux-x64/ironwail", RecompInstaller.findEntry(root, "ironwail")!!.relativeTo(root).path)
        assertNull(RecompInstaller.findEntry(root, "missing"))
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
        val e = RecompCatalog.Entry("sonic-recomp", "Sonic Recompiled", "Sonic", "Xbox 360", "recomp", "o/SonicRecomp", "", "", null,
            listOf(RecompCatalog.Build(RecompCatalog.Platform.LINUX_X64, Regex("x"))), RecompCatalog.Data(RecompCatalog.DataKind.NONE, ""), listOf("recompa"))
        elf("Game/libSDL2.so", 4000, program = false)
        elf("Game/lib/helper", 9000, program = false)
        elf("Game/crashpad", 5000, program = true)
        val main = elf("Game/SonicRecompiled", 3000, program = true)
        assertEquals(main, RecompInstaller.guessEntry(root, e))
        val image = File(root, "Game/Sonic.AppImage").apply { writeText("x") }
        assertEquals(image, RecompInstaller.guessEntry(root, e))
    }

    @Test fun anInstalledAndroidPortWithoutARecordIsNeverOfferedAnUpdate() {
        val unknown = RecompInstaller.Installed("z", "android:com.z.mm", null, null, "android", temporary.root)
        assertTrue(!RecompInstaller.isNewer(RecompInstaller.Release("a2", "q", "", "", null), unknown))
        val known = RecompInstaller.Installed("z", "android:com.z.mm", "a1", "p", "android", temporary.root)
        assertTrue(RecompInstaller.isNewer(RecompInstaller.Release("a2", "q", "", "", null), known))
    }
}
