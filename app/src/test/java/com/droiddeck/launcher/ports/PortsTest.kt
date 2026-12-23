package com.droiddeck.launcher.ports

import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadState
import com.droiddeck.launcher.stores.download.SavedQueue
import com.droiddeck.launcher.ui.PortFilter
import com.droiddeck.launcher.ui.PortRow
import com.droiddeck.launcher.ui.plainText
import com.droiddeck.launcher.ui.visiblePorts
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.StringReader
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
class PortsTest {
    @Test fun zandatsuUsesTheSteamFolderOnlyForPcCapableReleases() {
        fun parse(tag: String, repo: String = "dfdx047/Zandatsu") = PortCatalog.fromRecompa(JSONObject("""
            {"ports":[{"id":"zandatsu","original_platform":"xbox360","assets":[{"id":"disc"}],
              "forks":[{"repo":"$repo","release":{"tag":"$tag","asset":{"name":"game.apk","url":"https://example.org/game.apk","abis":["arm64-v8a"]}}}]}]}
        """), listOf("arm64-v8a"))

        assertTrue(parse("v1.4.1").isEmpty())
        assertTrue(parse("v1.5-rc1").isEmpty())
        assertTrue(parse("v1.5.0-beta.1").isEmpty())
        assertEquals(1, parse("v1.5.0+android").size)
        assertEquals(1, parse("v1.6-beta").size)
        assertTrue(parse("v1.5", "other/fork").isEmpty())
        val port = parse("v1.5").single()
        assertEquals(setOf("235460"), port.steamAppIds)
        assertEquals("pc", port.origin)
        val need = port.needs.single()
        assertEquals(Store.STEAM, PortCatalog.storeOnly(port, need))
        assertEquals(PortCatalog.Delivery.IN_APP_PICKER, need.delivery)
        assertNull(need.fileName)
        assertFalse(need.zipOk)
        assertTrue(need.wholeFolder)
        assertFalse(PortData.allowsZip(need, port.apks.single()))
        assertEquals("steam", parse("v1.10").single().needs.single().id)
    }

    @Test fun folderOnlyDeliveryRejectsArchivesAndPartialMoves() {
        val port = ports().first()
        val need = PortCatalog.DataNeed("folder", "Steam", "", PortCatalog.Delivery.IN_APP_PICKER,
            null, null, false, names = listOf("GameData"), wholeFolder = true)
        val apk = port.apks.first()
        val source = tmp.newFolder("steam")
        val target = tmp.newFolder("staging")
        source.resolve("GameData").mkdir()
        source.resolve("steam_api.dll").writeText("required")
        assertThrows(IllegalArgumentException::class.java) {
            PortData.plan(port, need, source, target, PortData.Shape.FOLDER, need.names, move = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PortData.plan(port, need, source, target, PortData.Shape.ZIP)
        }
        val key = PortsState.deliveryKey("folder-only", need)
        val app = RuntimeEnvironment.getApplication()
        PortsState.markDelivered(app, key, tmp.newFile("stale.ZIP").path)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(PortsState.deliveredAny("folder-only", listOf(need), apk))
        PortData.copy(PortData.plan(port, need, source, target, PortData.Shape.FOLDER))
        assertEquals("required", target.resolve("steam_api.dll").readText())
        assertTrue(source.resolve("steam_api.dll").exists())
        PortsState.markDelivered(app, key, target.path)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(PortsState.deliveredAny("folder-only", listOf(need), apk))
        val zipNamedDir = tmp.newFolder("MGR.zip")
        assertTrue(PortData.acceptsDelivery(zipNamedDir.path, need, apk))
        PortsState.markDelivered(app, key, zipNamedDir.path)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(PortsState.deliveredAny("folder-only", listOf(need), apk))
        PortsState.markDelivered(app, key, target.path)
        val nested = target.resolve("GameData/sub").apply { mkdirs() }
        PortsState.markPartial(app, nested.path)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(PortsState.deliveredAny("folder-only", listOf(need), apk))
        assertFalse(PortMatch.holdsGame(target, need) { PortPartial.isTreePartial(PortsState.partial, it) })
        val untouched = target.resolve("GameData/other").apply { mkdirs() }
        PortsState.markPartial(app, untouched.path)
        PortsState.markDelivered(app, key, target.path, setOf(target.resolve("GameData"), nested))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(PortsState.isPartial(nested.path))
        assertTrue(PortsState.isPartial(untouched.path))
        assertFalse(PortsState.deliveredAny("folder-only", listOf(need), apk))
        PortsState.markDelivered(app, PortsState.deliveryKey("nested-other", null), untouched.path)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(PortsState.deliveredAny("folder-only", listOf(need), apk))
        assertTrue(PortMatch.holdsGame(target, need) { PortPartial.isTreePartial(PortsState.partial, it) })
    }

    @Test fun retriedInterruptedMoveClearsRepairedFoldersAcrossAttempts() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val port = ports().first()
        val need = PortCatalog.DataNeed("folder", "Steam", "", PortCatalog.Delivery.IN_APP_PICKER,
            null, null, false, names = listOf("GameData"), wholeFolder = true)
        val apk = port.apks.first()
        val key = PortsState.deliveryKey("retried-move", need)

        val source = tmp.newFolder("move-src")
        source.resolve("GameData/first").mkdirs()
        source.resolve("GameData/first/a.bin").writeText("first")
        source.resolve("GameData/second").mkdirs()
        source.resolve("GameData/second/b.bin").writeText("second")
        val target = tmp.newFolder("move-target")
        val firstDir = target.resolve("GameData/first").apply { mkdirs() }
        val secondDir = target.resolve("GameData/second").apply { mkdirs() }
        val untouchedDir = target.resolve("GameData/other").apply { mkdirs() }
        PortsState.markPartial(app, firstDir.path)
        PortsState.markPartial(app, secondDir.path)
        PortsState.markPartial(app, untouchedDir.path)
        looper.idle()

        val record = File(tmp.root, "move-record.json")
        val plan = PortData.plan(port, need, source, target, PortData.Shape.FOLDER, record = record, move = true)
        var stop = false
        assertThrows(InterruptedException::class.java) {
            PortData.copy(plan, { stop }, starting = { PortsState.markPartial(app, target.path) }) { stop = true }
        }
        assertFalse(source.resolve("GameData/first/a.bin").exists())
        assertTrue(source.resolve("GameData/second/b.bin").exists())
        assertTrue(PortData.repairedFile(record)!!.isFile)

        // A different source copying into the same target must not inherit the first source's saved paths.
        val foreignSource = tmp.newFolder("foreign-src").apply { resolve("only.bin").writeText("x") }
        val foreignRecord = File(tmp.root, "foreign-record.json")
        PortData.repairedFile(record)!!.copyTo(PortData.repairedFile(foreignRecord)!!, overwrite = true)
        var foreignRepaired = emptySet<String>()
        PortData.copy(
            PortData.plan(port, need, foreignSource, target, PortData.Shape.FOLDER, record = foreignRecord, move = false),
            onRepaired = { foreignRepaired = it },
        )
        assertEquals(setOf("only.bin"), foreignRepaired)
        assertFalse(PortData.repairedFile(foreignRecord)!!.exists())

        // Retrying the interrupted move clears both folders repaired across the two attempts, leaving untouched partial.
        var repaired = emptySet<String>()
        PortData.copy(
            PortData.plan(port, need, source, target, PortData.Shape.FOLDER, record = record, move = true),
            starting = { PortsState.markPartial(app, target.path) },
            onRepaired = { repaired = it },
        )
        assertEquals(setOf("GameData/first/a.bin", "GameData/second/b.bin"), repaired)
        PortsState.markDelivered(app, key, target.path, PortPartial.repairedPaths(target, repaired))
        PortData.clearRepaired(record)
        looper.idle()
        assertFalse(PortData.repairedFile(record)!!.exists())
        assertFalse(PortsState.isPartial(target.path))
        assertFalse(PortsState.isPartial(firstDir.path))
        assertFalse(PortsState.isPartial(secondDir.path))
        assertTrue(PortsState.isPartial(untouchedDir.path))
        assertFalse(PortsState.deliveredAny("retried-move", listOf(need), apk))
        PortsState.markDelivered(app, PortsState.deliveryKey("other-nested", null), untouchedDir.path)
        looper.idle()
        assertTrue(PortsState.deliveredAny("retried-move", listOf(need), apk))

        // Retrying after a move emptied the source but stopped before markDelivered still clears its repaired folders.
        val source2 = tmp.newFolder("move-src-2")
        source2.resolve("GameData/done").mkdirs()
        source2.resolve("GameData/done/c.bin").writeText("third")
        val target2 = tmp.newFolder("move-target-2")
        val doneDir = target2.resolve("GameData/done").apply { mkdirs() }
        val key2 = PortsState.deliveryKey("retried-move-empty", need)
        PortsState.markPartial(app, doneDir.path)
        val record2 = File(tmp.root, "move-record-2.json")
        PortData.copy(
            PortData.plan(port, need, source2, target2, PortData.Shape.FOLDER, record = record2, move = true),
            starting = { PortsState.markPartial(app, target2.path) },
        )
        assertFalse(source2.exists())
        var repairedAfterEmpty = emptySet<String>()
        PortData.copy(
            PortData.plan(port, need, source2, target2, PortData.Shape.FOLDER, record = record2, move = true),
            onRepaired = { repairedAfterEmpty = it },
        )
        assertEquals(setOf("GameData/done/c.bin"), repairedAfterEmpty)
        PortsState.markDelivered(app, key2, target2.path, PortPartial.repairedPaths(target2, repairedAfterEmpty))
        PortData.clearRepaired(record2)
        looper.idle()
        assertFalse(PortsState.isPartial(doneDir.path))
        assertTrue(PortsState.deliveredAny("retried-move-empty", listOf(need), apk))
    }

    @Test fun moveRepairJournalRejectsModifiedOutputsAndSurvivesMidBatchStop() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val port = ports().first()
        val need = PortCatalog.DataNeed("folder", "Steam", "", PortCatalog.Delivery.IN_APP_PICKER,
            null, null, false, names = listOf("GameData"), wholeFolder = true)

        // Overwriting a previously moved output between attempts invalidates its saved repair coverage.
        val source = tmp.newFolder("mod-src")
        source.resolve("A").mkdirs()
        source.resolve("A/a.bin").writeText("orig-a")
        source.resolve("B").mkdirs()
        source.resolve("B/b.bin").writeText("orig-b")
        val target = tmp.newFolder("mod-target")
        val dirA = target.resolve("A").apply { mkdirs() }
        val dirB = target.resolve("B").apply { mkdirs() }
        PortsState.markPartial(app, dirA.path)
        PortsState.markPartial(app, dirB.path)
        val record = File(tmp.root, "mod-record.json")
        var stop = false
        assertThrows(InterruptedException::class.java) {
            PortData.copy(PortData.plan(port, need, source, target, PortData.Shape.FOLDER, record = record, move = true),
                { stop }) { stop = true }
        }
        assertFalse(source.resolve("A/a.bin").exists())
        // Another interrupted write replaces target/A/a.bin before the retry runs.
        target.resolve("A/a.bin").writeText("overwritten-incomplete")
        PortsState.markPartial(app, dirA.path)
        var repaired = emptySet<String>()
        PortData.copy(
            PortData.plan(port, need, source, target, PortData.Shape.FOLDER, record = record, move = true),
            onRepaired = { repaired = it },
        )
        assertEquals(setOf("B/b.bin"), repaired)
        PortsState.markDelivered(app, PortsState.deliveryKey("mod-move", need), target.path, PortPartial.repairedPaths(target, repaired))
        PortData.clearRepaired(record)
        looper.idle()
        assertTrue(PortsState.isPartial(dirA.path))
        assertFalse(PortsState.isPartial(dirB.path))

        // Each renamed file is flushed to the journal before finally runs, surviving abrupt stops before 50 files.
        val crashSource = tmp.newFolder("crash-src")
        crashSource.resolve("X").mkdirs()
        crashSource.resolve("X/x.bin").writeText("x")
        crashSource.resolve("Y").mkdirs()
        crashSource.resolve("Y/y.bin").writeText("y")
        crashSource.resolve("Z").mkdirs()
        crashSource.resolve("Z/z.bin").writeText("z")
        val crashTarget = tmp.newFolder("crash-target")
        val crashRecord = File(tmp.root, "crash-record.json")
        val snapshotJournal = File(tmp.root, "crash-snapshot.json")
        var moves = 0
        assertThrows(InterruptedException::class.java) {
            PortData.copy(
                PortData.plan(port, need, crashSource, crashTarget, PortData.Shape.FOLDER, record = crashRecord, move = true),
                { moves >= 2 },
            ) {
                moves++
                if (moves == 2) {
                    // Snapshot the live journal before finally runs (simulating process death after 2 renames).
                    PortData.repairedFile(crashRecord)!!.copyTo(PortData.repairedFile(snapshotJournal)!!, overwrite = true)
                }
            }
        }
        var recovered = emptySet<String>()
        PortData.copy(
            PortData.plan(port, need, crashSource, crashTarget, PortData.Shape.FOLDER, record = snapshotJournal, move = true),
            onRepaired = { recovered = it },
        )
        assertEquals(setOf("X/x.bin", "Y/y.bin", "Z/z.bin"), recovered)

        // A non-move whole-folder retry replaces a same-length corrupted output instead of reporting it repaired.
        val verifySrc = tmp.newFolder("verify-src")
        verifySrc.resolve("GameData").mkdirs()
        verifySrc.resolve("GameData/a.bin").writeText("GOOD")
        val verifyDst = tmp.newFolder("verify-dst")
        val verifyRec = File(tmp.root, "verify-record.json")
        PortData.copy(PortData.plan(port, need, verifySrc, verifyDst, PortData.Shape.FOLDER, record = verifyRec))
        verifyDst.resolve("GameData/a.bin").writeText("BAD!")
        var verifyRepaired = emptySet<String>()
        PortData.copy(
            PortData.plan(port, need, verifySrc, verifyDst, PortData.Shape.FOLDER, record = verifyRec),
            onRepaired = { verifyRepaired = it },
        )
        assertEquals("GOOD", verifyDst.resolve("GameData/a.bin").readText())
        assertEquals(setOf("GameData/a.bin"), verifyRepaired)
        // Byte verification honors cancellation promptly.
        var checks = 0
        assertThrows(InterruptedException::class.java) {
            PortData.sameBytes(verifySrc.resolve("GameData/a.bin"), verifyDst.resolve("GameData/a.bin")) { ++checks >= 2 }
        }

        // If the move repair journal cannot be written, the move fails before removing the source file.
        val failSrc = tmp.newFolder("journal-fail-src")
        failSrc.resolve("GameData").mkdirs()
        failSrc.resolve("GameData/a.bin").writeText("keep-me")
        val failDst = tmp.newFolder("journal-fail-dst")
        val failRec = File(tmp.root, "journal-fail.json")
        val obstacle = PortData.repairedFile(failRec)!!
        assertTrue(obstacle.mkdirs())
        File(obstacle, "block").writeText("dir")
        try {
            assertThrows(java.io.IOException::class.java) {
                PortData.copy(PortData.plan(port, need, failSrc, failDst, PortData.Shape.FOLDER, record = failRec, move = true))
            }
            assertTrue(failSrc.resolve("GameData/a.bin").isFile)
            assertEquals("keep-me", failSrc.resolve("GameData/a.bin").readText())
        } finally {
            obstacle.deleteRecursively()
        }
    }

    @Test fun partialAncestorFolderStaysPartialWhenUncoveredFilesRemainAndPartialSourcesAreRefused() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val port = ports().first()
        val need = PortCatalog.DataNeed("folder", "Steam", "", PortCatalog.Delivery.IN_APP_PICKER,
            null, null, false, names = listOf("GameData"), wholeFolder = true)
        val target = tmp.newFolder("ancestor-target")
        val gameData = target.resolve("GameData").apply { mkdirs() }
        gameData.resolve("a.bin").writeText("a")
        gameData.resolve("b.bin").writeText("leftover-incomplete")
        PortsState.markPartial(app, gameData.path)
        looper.idle()

        // Writing only a.bin leaves leftover b.bin uncovered, so GameData must keep its partial mark.
        val partialRepair = PortPartial.repairedPaths(target, listOf("GameData/a.bin"), PortsState.partial)
        assertFalse(gameData.absoluteFile in partialRepair)
        PortsState.markDelivered(app, PortsState.deliveryKey("ancestor-port", need), target.path, partialRepair)
        looper.idle()
        assertTrue(PortsState.isPartial(gameData.path))

        // Writing every file inside GameData clears its partial mark.
        val fullRepair = PortPartial.repairedPaths(target, listOf("GameData/a.bin", "GameData/b.bin"), PortsState.partial)
        assertTrue(gameData.absoluteFile in fullRepair)
        PortsState.markDelivered(app, PortsState.deliveryKey("ancestor-port", need), target.path, fullRepair)
        looper.idle()
        assertFalse(PortsState.isPartial(gameData.path))

        // Any folder copy or move whose source (or a descendant) carries a partial mark is refused before copying.
        val src = tmp.newFolder("incomplete-src")
        val sub = src.resolve("GameData/sub").apply { mkdirs() }
        sub.resolve("a.bin").writeText("partial")
        val dst = tmp.newFolder("incomplete-dst")
        val plan = PortData.plan(port, need, src, dst, PortData.Shape.FOLDER)
        PortsState.markPartial(app, sub.path)
        looper.idle()
        assertThrows(Exception::class.java) { PortsState.ensureCompleteSource(app, plan, keepExistingZip = false) }
        PortsState.markDelivered(app, PortsState.deliveryKey("src-done", null), sub.path)
        looper.idle()
        PortsState.ensureCompleteSource(app, plan, keepExistingZip = false)
    }

    @Test fun storeExportClearsOnlyWrittenPathsAndPreservesUntouchedNestedDeliveries() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val port = ports().first()
        val need = PortCatalog.DataNeed("folder", "Steam", "", PortCatalog.Delivery.IN_APP_PICKER,
            null, null, false, names = listOf("GameData"), wholeFolder = true)
        val apk = port.apks.first()
        val target = tmp.newFolder("store-export-target")
        val repairedDir = target.resolve("GameData/sub").apply { mkdirs() }
        val untouchedDir = target.resolve("GameData/other").apply { mkdirs() }
        PortsState.markPartial(app, repairedDir.path)
        PortsState.markPartial(app, untouchedDir.path)
        looper.idle()

        val key = PortsState.deliveryKey("store-export-port", need)
        val handle = DownloadQueue.JobHandle("store-export-port", java.util.concurrent.atomic.AtomicBoolean())

        // A cancelled export leaves both pre-existing partial marks intact and marks target partial.
        val cancelledJob = PortsState.storeExportJob(app, "store-export-port", key, target) { starting ->
            var written = emptyList<String>()
            val inner = object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String? {
                    starting()
                    written = listOf("GameData/sub/data.cpk")
                    return null
                }
                override fun cancel(deleteFiles: Boolean) {}
            }
            inner to { written }
        }
        assertNull(cancelledJob.run(handle))
        looper.idle()
        assertTrue(PortsState.isPartial(target.path))
        assertTrue(PortsState.isPartial(repairedDir.path))
        assertTrue(PortsState.isPartial(untouchedDir.path))

        // A completed export clears only what it wrote, keeping the untouched nested delivery partial.
        val completedJob = PortsState.storeExportJob(app, "store-export-port", key, target) { starting ->
            var written = emptyList<String>()
            val inner = object : DownloadQueue.DownloadJob {
                override fun run(handle: DownloadQueue.JobHandle): String {
                    starting()
                    target.resolve("GameData/sub/data.cpk").writeText("ok")
                    target.resolve("game.exe").writeText("exe")
                    written = listOf("game.exe", "GameData\\sub\\data.cpk")
                    return target.path
                }
                override fun cancel(deleteFiles: Boolean) {}
            }
            inner to { written }
        }
        assertEquals(target.path, completedJob.run(handle))
        looper.idle()
        assertFalse(PortsState.isPartial(target.path))
        assertFalse(PortsState.isPartial(repairedDir.path))
        assertTrue(PortsState.isPartial(untouchedDir.path))
        assertFalse(PortsState.deliveredAny("store-export-port", listOf(need), apk))
        PortsState.markDelivered(app, PortsState.deliveryKey("nested-export", null), untouchedDir.path)
        looper.idle()
        assertTrue(PortsState.deliveredAny("store-export-port", listOf(need), apk))

        assertEquals(
            listOf("game.exe", "GameData/sub/data.cpk"),
            com.droiddeck.launcher.stores.steam.SteamExportJob.writtenPaths(
                JSONObject("""{"ok":true,"files":["game.exe","GameData/sub/data.cpk"]}""")
            ),
        )
        assertTrue(com.droiddeck.launcher.stores.steam.SteamExportJob.writtenPaths(JSONObject("""{"ok":true}""")).isEmpty())
    }

    @get:Rule val tmp = TemporaryFolder()

    private val recompa = """
    {"schema_version":1,"ports":[
      {"id":"sonic-cd","name":"Sonic CD RSDKv3","game":"Sonic CD","original_platform":"pc","type":"decomp",
       "forks":[{"repo":"Rubberduckycooly/Sonic-CD-11-Decompilation","asset_pattern":"(?i)\\.apk$","downloads":900,
         "release":{"tag":"1.3.3","published_at":"2026-10-01T00:00:00Z","prerelease":false,
           "asset":{"name":"SonicCD.apk","url":"https://example.invalid/SonicCD.apk","size":10,"sha256":"AB"}},
         "package":"org.rems.soniccd","signer_sha256":"CC",
         "signers":[{"sha256":"DD","decision":"accept"},{"sha256":"EE","decision":"reject"}]}],
       "requirements":{"abi":["arm64-v8a"],"min_sdk":24},
       "assets":[{"id":"data","label":"Sonic CD Data.rsdk","accepted":[],"manual":true,
         "delivery":{"mode":"shared_folder","path":"RSDK/v3/","filename":"Data.rsdk"},
         "instructions_md":"Put `Data.rsdk` from **Steam** (store.steampowered.com/app/200940) in RSDK/v3."}],
       "art":{"cover":"https://example.invalid/c.png","screenshots":["https://example.invalid/s.jpg"]},
       "description":"Decomp.","downloads":900,"added_at":"2026-01-01T00:00:00Z"},
      {"id":"balatro","name":"Balatro Dual Screen","game":"Balatro","original_platform":"pc","type":"recomp",
       "forks":[{"repo":"a/balatro","asset_pattern":"(?i)\\.apk$","downloads":5,
         "release":{"tag":"v1","published_at":"2026-11-01T00:00:00Z","asset":{"name":"b.zip","url":"https://example.invalid/b.zip","size":1,"sha256":"aa"}},
         "package":"a.balatro","signer_sha256":"ff","zip_entry":"balatro.*\\.apk"},
         {"repo":"b/unreleased","asset_pattern":"x","downloads":0,"release":null}],
       "requirements":{"abi":["arm64-v8a"],"min_sdk":29,"vulkan":true},
       "assets":[{"id":"exe","label":"Balatro.exe","accepted":[],"zip_ok":true,"delivery":{"mode":"in_app_picker"},"instructions_md":""}],
       "description":"","downloads":5,"added_at":""},
      {"id":"zelda","name":"Zelda64","game":"Majora","original_platform":"n64","type":"recomp","forks":[],"requirements":{},"description":"","added_at":""}
    ]}
    """.trimIndent()

    private val buddyCatalog = """
    {"games":[
      {"id":"github:x/devilutionx","slug":"devx","title":"Diablo (DevilutionX)","console":"PC (Windows)","repo":"x/devilutionX",
       "repoUrl":"https://github.com/x/devilutionX","boxartUrl":"https://example.invalid/d.png","downloads":50,"listedAt":"2026-02-02",
       "latestVersion":"1.5","aka":null},
      {"id":"github:rubberduckycooly/sonic-cd-11-decompilation","slug":"scd","title":"Sonic CD","console":"PC (Windows)",
       "repo":"Rubberduckycooly/Sonic-CD-11-Decompilation","downloads":2000},
      {"id":"github:y/n64","slug":"n64","title":"N64 thing","console":"Nintendo 64","repo":"y/n64"}
    ]}
    """.trimIndent()

    private val buddyPlans = """
    {"plans":{
      "github:x/devilutionx":{"tag":"1.5","targets":{
        "linux":{"games":[{"game_title":"Diablo","build":{"method":"release","release_asset":"devx.tar.gz"},"game_files":[]}]},
        "android":{"games":[{"game_title":"Diablo","build":{"method":"release","release_asset":"devilutionx.apk","release_tag":"1.5.0",
          "package_id":"org.diasurgical.devilutionx","scanned":{"sha256":"BEEF"}},
          "game_files":[{"label":"DIABDAT.MPQ","description":"From GOG.","expected_filename":"DIABDAT.MPQ","how_provided":"folder",
            "push_to":"Android/data/org.diasurgical.devilutionx/files","expected_hashes":[{"algo":"md5","value":"x"}]}]}]}}},
      "github:rubberduckycooly/sonic-cd-11-decompilation":{"targets":{"android":{"games":[{"build":{"method":"release","release_asset":"s.apk"},"game_files":[]}]}}},
      "github:z/source":{"targets":{"android":{"games":[{"build":{"method":"source","release_asset":null},"game_files":[]}]}}}
    },"updatedAt":"x"}
    """.trimIndent()

    private fun ports(): List<PortCatalog.Port> {
        val plans = PortCatalog.androidPlans(StringReader(buddyPlans))
        return PortCatalog.merge(PortCatalog.fromRecompa(JSONObject(recompa), listOf("arm64-v8a")), PortCatalog.fromDecompBuddy(JSONObject(buddyCatalog), plans))
    }

    @Test fun openSa2ZipHandoffUsesTheStagedCopyAndLeavesItIntact() {
        val game = tmp.newFolder("Sonic Adventure 2")
        val executable = game.resolve("sonic2app.exe").apply { writeText("exe") }
        assertNull(PortData.openSa2Input(listOf(game)))
        assertTrue(game.resolve("resource/empty").mkdirs())
        val asset = game.resolve("resource/empty/model").apply { writeText("") }
        assertNull(PortData.openSa2Input(listOf(game)))
        asset.writeText("asset")
        assertEquals(PortData.OpenSa2Input(game, false), PortData.openSa2Input(listOf(game)))

        val prior = tmp.newFile("Sonic Adventure 2.zip").apply { writeText("not a zip") }
        assertNull(PortData.openSa2Input(listOf(prior)))
        val late = File(prior.parentFile, "Sonic Adventure 2 (2).zip")
        val zip = PortData.copy(PortData.Plan(game, prior, PortData.Shape.ZIP), keepExistingZip = true) {
            if (!late.exists()) late.writeText("another copy finished first")
        }
        assertEquals("Sonic Adventure 2 (3).zip", zip.name)
        assertEquals(PortData.OpenSa2Input(zip, true), PortData.openSa2Input(listOf(game, prior, zip)))
        assertEquals("another copy finished first", late.readText())
        assertEquals("exe", executable.readText())
        assertEquals("asset", asset.readText())
        assertEquals("not a zip", prior.readText())
    }

    @Test fun openSa2ZipRejectsIncompleteAndSelectedOnlyContentBeforePublishing() {
        val game = tmp.newFolder("open-sa2-incomplete")
        val resource = game.resolve("resource").apply { mkdir() }
        val asset = resource.resolve("asset").apply { writeText("data") }
        val zip = File(game.parentFile, "not-ready.zip")
        val whole = PortData.Plan(game, zip, PortData.Shape.ZIP)
        assertThrows(PortData.MissingFile::class.java) { PortData.copy(whole, keepExistingZip = true) }
        val exe = game.resolve("sonic2app.exe").apply { writeText("exe") }
        val selected = PortData.Plan(game, zip, PortData.Shape.ZIP, listOf(exe))
        assertThrows(PortData.MissingFile::class.java) { PortData.copy(selected, keepExistingZip = true) }
        asset.writeText("")
        assertThrows(PortData.MissingFile::class.java) { PortData.copy(whole, keepExistingZip = true) }
        assertFalse(zip.exists())
        assertEquals("exe", exe.readText())
        asset.writeText("data")
        assertEquals(zip, PortData.copy(whole, keepExistingZip = true))
    }

    @Test fun openSa2WholeFolderZipWaitsForPartialDescendants() {
        val root = tmp.newFolder("open-sa2-staged")
        val resource = File(root, "resource")
        val otherRoot = File(root.parentFile, "open-sa2-staged-other")
        val zip = File(root.parentFile, root.name + ".zip")
        val pending = PortPartial.begin(emptySet(), resource.path)

        assertFalse(PortPartial.isPartial(pending, root.path))
        assertTrue(PortPartial.isTreePartial(pending, root.path))
        assertFalse(PortPartial.isTreePartial(pending, otherRoot.path))
        assertFalse(PortPartial.isTreePartial(pending, zip.path))
        assertFalse(PortPartial.isTreePartial(PortPartial.finish(pending, resource.path, folder = true), root.path))
        assertTrue(PortPartial.isTreePartial(PortPartial.begin(emptySet(), root.path), resource.path))
    }

    @Test fun openSa2DoesNotHideADifferentSelectedTransfer() {
        val staged = tmp.newFolder("staged")
        val other = tmp.newFolder("new-source")
        assertTrue(PortData.sameZipTransfer(staged, staged, staged, PortData.Shape.ZIP))
        assertFalse(PortData.sameZipTransfer(staged, other, staged, PortData.Shape.ZIP))
        assertFalse(PortData.sameZipTransfer(staged, staged, other, PortData.Shape.ZIP))
        assertFalse(PortData.sameZipTransfer(staged, null, staged, PortData.Shape.FOLDER))
    }

    @Test fun collisionSafeZipCannotMoveAnySourceFiles() {
        val game = tmp.newFolder("open-sa2-source")
        val file = game.resolve("sonic2app.exe").apply { writeText("original") }
        val zip = tmp.newFile("protected.zip").apply { writeText("prior") }
        val plan = PortData.Plan(game, zip, PortData.Shape.ZIP, move = true)

        assertThrows(IllegalArgumentException::class.java) { PortData.copy(plan, keepExistingZip = true) }
        assertEquals("original", file.readText())
        assertEquals("prior", zip.readText())
    }

    @Test fun openSa2HandoffIsLimitedToTheOfficialApk() {
        val apk = PortCatalog.Apk("kittycache9/OpenSA2", null, "https://example.invalid/sa2.apk", "sa2.apk",
            10, null, "v0.1.0-alpha.7", "", "com.sa2recomp.app", emptySet())
        val need = PortCatalog.DataNeed("game", "Game", "", PortCatalog.Delivery.IN_APP_PICKER, null, null, false)
        assertTrue(PortData.allowsZip(need, apk))
        assertTrue(PortData.acceptsDelivery("game.zip", need, apk))
        assertFalse(PortData.allowsZip(need, null))
        assertTrue(PortData.openSa2UsesZip(apk))
        assertFalse(PortData.openSa2UsesZip(ports().first().apks.single()))
        assertFalse(PortData.openSa2UsesZip(null))
    }

    @Test fun recompaKeepsOnlyPcPortsWithAReleasedApk() {
        val list = PortCatalog.fromRecompa(JSONObject(recompa), listOf("arm64-v8a"))
        assertEquals(listOf("sonic-cd", "balatro"), list.map { it.id })
        val sonic = list[0]
        val apk = sonic.apks.single()
        assertEquals("org.rems.soniccd", apk.pkg)
        assertEquals(setOf("cc", "dd"), apk.signers)
        assertEquals("ab", apk.sha256)
        val need = sonic.needs.single()
        assertEquals(PortCatalog.Delivery.SHARED_FOLDER, need.delivery)
        assertEquals("RSDK/v3", need.path)
        assertEquals("Data.rsdk", need.fileName)
        assertEquals(setOf("200940"), sonic.steamAppIds)
        val balatro = list[1]
        assertEquals(1, balatro.apks.size)
        assertTrue(balatro.apks[0].zipEntry!!.containsMatchIn("balatro-1.apk"))
        assertTrue(balatro.vulkan)
        assertEquals(PortCatalog.Delivery.IN_APP_PICKER, balatro.needs.single().delivery)
        assertTrue(balatro.needs.single().zipOk)
    }

    @Test fun decompBuddyAddsAndroidReleasesRecompaLacks() {
        val all = ports()
        assertEquals(listOf("sonic-cd", "balatro", "db:devx"), all.map { it.id })
        val sonic = all[0]
        assertEquals(listOf("recompa", "decomp-buddy"), sonic.sources)
        assertEquals(2000, sonic.downloads)
        val diablo = all[2]
        val apk = diablo.apks.single()
        assertEquals("https://github.com/x/devilutionX/releases/download/1.5.0/devilutionx.apk", apk.url)
        assertEquals("org.diasurgical.devilutionx", apk.pkg)
        assertEquals("beef", apk.sha256)
        assertEquals("Diablo", diablo.game)
        val need = diablo.needs.single()
        assertEquals(PortCatalog.Delivery.SHARED_FOLDER, need.delivery)
        assertEquals("Android/data/org.diasurgical.devilutionx/files", need.path)
        assertEquals("DIABDAT.MPQ", need.fileName)
    }

    private val updates = """
    {"ports":[{"id":"ac2","name":"AC2","game":"Assassin's Creed II","original_platform":"pc","type":"recomp",
      "forks":[{"repo":"z/ac2","package":"ch.plum.ac2","signer_sha256":"NEW",
        "release":{"tag":"v0.7.0","published_at":"x",
          "asset":{"name":"ac2-x86_64.apk","url":"https://e.invalid/x86.apk","sha256":"x86sha","abis":["x86_64"]},
          "variants":[{"name":"ac2-arm64.apk","url":"https://e.invalid/arm.apk","sha256":"ARMSHA","abis":["arm64-v8a"]}]},
        "history":[{"tag":"v0.6.0","asset":{"name":"old.apk","url":"u","sha256":"OLDSHA"}}],
        "former_lines":[{"signer_sha256":"OLDKEY","package":"ch.plum.ac2","release":{"tag":"v0.1.8","asset":{"name":"a","url":"u","sha256":"FORMERSHA"}}}]},
        {"repo":"j/zipped","package":"j.z","signer_sha256":"aa","release":{"tag":"3.9","asset":{"name":"j.zip","url":"https://e.invalid/j.zip","sha256":"zipsha",
          "entry":{"path":"inner/j.apk","sha256":"ENTRYSHA"}}}}],
      "assets":[
        {"id":"a","label":"Game folder","delivery":{"mode":"in_app_picker"},
         "instructions_md":"Copy `main.pak` and the `properties` folder to `Android/data/io.x.pvz/files/`. Never `../bad`."},
        {"id":"b","label":"ZIP of REPO_Data","zip_ok":true,"delivery":{"mode":"in_app_picker"},"instructions_md":"Compress it into a `.zip` and pick it."}],
      "requirements":{"abi":["arm64-v8a"],"min_sdk":29},"description":"","added_at":""}]}
    """.trimIndent()

    @Test fun picksTheApkForThisCpuAndKnowsEveryReleasesHash() {
        val port = PortCatalog.fromRecompa(JSONObject(updates), listOf("arm64-v8a", "armeabi-v7a")).single()
        val apk = port.apks[0]
        assertEquals("https://e.invalid/arm.apk", apk.url)
        assertEquals("armsha", apk.sha256)
        assertEquals(mapOf("x86sha" to "v0.7.0", "armsha" to "v0.7.0", "oldsha" to "v0.6.0", "formersha" to "v0.1.8"), apk.knownTags)
        assertEquals("v0.6.0", PortApk.tagFor(apk, "OLDSHA", null))
        assertEquals("v0.6.0", PortApk.tagFor(apk, null, "0.6.0"))
        assertNull(PortApk.tagFor(apk, "nope", "9.9"))
        val zipped = port.apks[1]
        assertEquals("inner/j.apk", zipped.entryPath)
        assertEquals("entrysha", zipped.entrySha256)
    }

    @Test fun signersDecideWhetherAnInstallIsUpdated() {
        val port = PortCatalog.fromRecompa(JSONObject(updates), listOf("arm64-v8a")).single()
        val apk = port.apks[0]
        assertEquals(PortApk.Trust.OK, PortApk.trust(apk, port.apks, "ch.plum.ac2", listOf("new")))
        assertEquals(PortApk.Trust.OLD_KEY, PortApk.trust(null, port.apks, "ch.plum.ac2", listOf("oldkey")))
        assertEquals(PortApk.Trust.UNKNOWN_SIGNER, PortApk.trust(null, port.apks, "ch.plum.ac2", listOf("someone")))
        val unsigned = listOf(apk.copyAs("a/one", emptySet()), apk.copyAs("b/two", emptySet()))
        assertEquals(PortApk.Trust.UNVERIFIED, PortApk.trust(PortApk.owner(unsigned, listOf("x"), null, false), unsigned, "ch.plum.ac2", listOf("x")))
        assertEquals("b/two", PortApk.owner(unsigned, listOf("x"), "b/two", true)?.repo)
        val shared = listOf(apk.copyAs("a/one", setOf("k")), apk.copyAs("b/two", setOf("k")))
        assertEquals("b/two", PortApk.owner(shared, listOf("k"), "b/two", true)?.repo)
        assertEquals("a/one", PortApk.owner(shared, listOf("k"), null, false)?.repo)
    }

    private fun PortCatalog.Apk.copyAs(repo: String, signers: Set<String>) = PortCatalog.Apk(repo, label, url, fileName, size, sha256, tag, published, pkg, signers)

    @Test fun catalogPathsCannotLeaveTheStorageRoot() {
        assertNull(PortCatalog.safePath("../../data/data/com.droiddeck.launcher"))
        assertNull(PortCatalog.safePath("a/./b"))
        assertEquals("RSDK/v3", PortCatalog.safePath("RSDK/v3/"))
        assertNull(PortCatalog.safePath("/RSDK/v3/"))
        val root = tmp.newFolder("sd")
        val port = ports()[0]
        val bad = PortCatalog.DataNeed("x", "x", "", PortCatalog.Delivery.SHARED_FOLDER, "../escape", null, true)
        assertEquals(File(root, "Download/DroidDeckPorts/Sonic CD"), PortData.defaultTarget(port, bad, root))
        val src = tmp.newFolder("src2")
        File(tmp.root, "secret.txt").writeText("s")
        assertNull(PortMatch.locate(src, "../secret.txt"))
    }

    @Test fun aCopyReplacesOnlyFilesItDidNotAlreadyCopy() {
        val src = tmp.newFolder("ed1")
        File(src, "a.bin").writeText("AAAA")
        val target = File(tmp.newFolder("dst"), "game")
        val record = File(tmp.root, "record.json")
        PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER, record = record))
        // Another edition: same name, size and modified time, different bytes, from another folder.
        val other = tmp.newFolder("ed2")
        File(other, "a.bin").writeText("BBBB")
        File(other, "a.bin").setLastModified(File(src, "a.bin").lastModified())
        PortData.copy(PortData.Plan(other, target, PortData.Shape.FOLDER, record = record))
        assertEquals("BBBB", File(target, "a.bin").readText())
        // The same source again is reused, not copied: its output is left as it is.
        File(target, "a.bin").setLastModified(1000)
        PortData.copy(PortData.Plan(other, target, PortData.Shape.FOLDER, record = record))
        assertEquals(1000L, File(target, "a.bin").lastModified())
        assertTrue(target.listFiles()!!.none { it.name.endsWith(".part") })
        File(target.parentFile, "keep.zip").writeText("old")
        File(target.parentFile, "keep.zip.part").writeText("mine")
        PortData.copy(PortData.Plan(src, File(target.parentFile, "keep.zip"), PortData.Shape.ZIP))
        assertEquals("mine", File(target.parentFile, "keep.zip.part").readText())
    }

    @Test fun aMoveEmptiesTheSourceButWhatItKeeps() {
        val src = tmp.newFolder("install")
        File(src, "Data/sub").mkdirs()
        File(src, "Data/sub/b.pak").writeText("BB")
        File(src, "a.bin").writeText("AAAA")
        File(src, ".droiddeck-store.json").writeText("{}")
        val target = File(tmp.newFolder("port"), "game")
        val plan = PortData.Plan(src, target, PortData.Shape.FOLDER, record = File(tmp.root, "mv.json"), move = true, keep = setOf(".droiddeck-store.json"))
        assertEquals(target, PortData.copy(plan))
        assertEquals("AAAA", File(target, "a.bin").readText())
        assertEquals("BB", File(target, "Data/sub/b.pak").readText())
        // The kept record stays for the store's uninstall; emptied folders go.
        assertEquals(listOf(".droiddeck-store.json"), src.list()!!.toList())
    }

    @Test fun aStoppedMoveFinishesWhenStartedAgain() {
        val src = tmp.newFolder("half")
        (1..3).forEach { File(src, "f$it.bin").writeText("x".repeat(it)) }
        val target = File(tmp.newFolder("to"), "game")
        val plan = PortData.Plan(src, target, PortData.Shape.FOLDER, record = File(tmp.root, "half.json"), move = true)
        var stop = false
        assertThrows(InterruptedException::class.java) { PortData.copy(plan, { stop }) { stop = true } }
        assertTrue(File(target, "f1.bin").isFile)
        assertFalse(File(src, "f1.bin").exists())
        PortData.copy(plan)
        assertEquals(listOf("f1.bin", "f2.bin", "f3.bin"), target.list()!!.sorted())
        assertFalse(src.exists())
        // Nothing left to take: the moved folder is the answer, not an error.
        assertEquals(target, PortData.copy(plan))
    }

    @Test fun movingAfterACopyTakesOnlyWhatWasCopied() {
        val src = tmp.newFolder("copied")
        File(src, "a.bin").writeText("AAAA")
        val target = File(tmp.newFolder("dest"), "game")
        val record = File(tmp.root, "c.json")
        PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER, record = record))
        File(src, "b.bin").writeText("B")
        PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER, record = record, move = true))
        assertEquals(listOf("a.bin", "b.bin"), target.list()!!.sorted())
        assertFalse(src.exists())
    }

    @Test fun aMoveIntoAZipTakesTheFilesOnlyOnceTheArchiveIsWhole() {
        val src = tmp.newFolder("zipme")
        File(src, "d").mkdirs()
        File(src, "d/x.txt").writeText("X")
        val zip = PortData.copy(PortData.Plan(src, File(tmp.newFolder("z"), "game"), PortData.Shape.ZIP, move = true))
        ZipFile(zip).use { assertEquals("X", it.getInputStream(it.getEntry("d/x.txt")).bufferedReader().readText()) }
        assertFalse(src.exists())
    }

    @Test fun aStoppedMoveOfNamedFilesFinishesWhenPlannedAgain() {
        val src = tmp.newFolder("pvzmove")
        File(src, "properties").mkdirs()
        File(src, "properties/a.xml").writeText("a")
        File(src, "main.pak").writeText("pak")
        File(src, "PlantsVsZombies.exe").writeText("exe")
        val port = PortCatalog.fromRecompa(JSONObject(updates), listOf("arm64-v8a")).single()
        val need = port.needs[0]
        val target = File(tmp.newFolder("pvzout"), "t")
        val names = listOf("main.pak", "properties")
        var stop = false
        assertThrows(InterruptedException::class.java) {
            PortData.copy(PortData.plan(port, need, src, target, PortData.Shape.FOLDER, names, move = true), { stop }) { stop = true }
        }
        assertFalse(File(src, "main.pak").exists())
        // main.pak is only in the target now; planning again still takes the rest, not the whole folder.
        PortData.copy(PortData.plan(port, need, src, target, PortData.Shape.FOLDER, names, move = true))
        assertEquals("a", File(target, "properties/a.xml").readText())
        assertFalse(File(target, "PlantsVsZombies.exe").exists())
        assertEquals(listOf("PlantsVsZombies.exe"), src.list()!!.toList())
    }

    @Test fun aMovedFileStaysTheResultWhenMovedAgain() {
        val src = tmp.newFolder("rsdk")
        File(src, "RSDK").mkdirs()
        File(src, "RSDK/Data.rsdk").writeText("data")
        val sonic = ports()[0]
        val target = File(tmp.newFolder("v3"), "RSDK/v3")
        assertEquals(File(target, "Data.rsdk"), PortData.copy(PortData.plan(sonic, sonic.needs[0], src, target, PortData.Shape.FOLDER, move = true)))
        assertEquals(File(target, "Data.rsdk"), PortData.copy(PortData.plan(sonic, sonic.needs[0], src, target, PortData.Shape.FOLDER, move = true)))
        assertEquals("data", File(target, "Data.rsdk").readText())
    }

    @Test fun aZipMoveRetriedKeepsTheArchiveItAlreadyMade() {
        val src = tmp.newFolder("zipretry")
        File(src, "a.txt").writeText("A")
        File(src, "b.txt").writeText("B")
        val out = File(tmp.newFolder("zr"), "game")
        val zip = PortData.copy(PortData.Plan(src, out, PortData.Shape.ZIP))
        // The archive was published and a.txt taken, then the clean-up stopped before b.txt.
        File(src, "a.txt").delete()
        PortData.copy(PortData.Plan(src, out, PortData.Shape.ZIP, move = true))
        ZipFile(zip).use { z -> assertEquals(setOf("a.txt", "b.txt"), z.entries().asSequence().map { it.name }.toSet()) }
        assertFalse(src.exists())
        // Moving again with nothing left keeps it too.
        PortData.copy(PortData.Plan(src, out, PortData.Shape.ZIP, move = true))
        ZipFile(zip).use { z -> assertEquals(2, z.size()) }
    }

    @Test fun aMoveNeverDeletesASourceWhoseOutputWasChanged() {
        val src = tmp.newFolder("guard")
        File(src, "a.bin").writeText("AAAA")
        val target = File(tmp.newFolder("guardout"), "game")
        val record = File(tmp.root, "guard.json")
        PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER, record = record))
        File(target, "a.bin").writeText("BBBB")
        File(target, "a.bin").setLastModified(File(src, "a.bin").lastModified())
        PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER, record = record, move = true))
        assertEquals("AAAA", File(target, "a.bin").readText())
        assertTrue(PortData.sameBytes(File(target, "a.bin"), File(target, "a.bin")))
    }

    @Test fun theStagingFolderNeverResolvesThroughALinkOutOfIt() {
        val root = tmp.newFolder("sd")
        val download = File(root, "Download").apply { mkdirs() }
        File(download, "notes.txt").writeText("keep")
        val ports = File(download, "DroidDeckPorts").apply { mkdirs() }
        val port = PortCatalog.fromRecompa(JSONObject(updates), listOf("arm64-v8a")).single()
        val name = PortData.safeName(port.game.ifBlank { port.name })
        java.nio.file.Files.createSymbolicLink(File(ports, name).toPath(), download.toPath())
        java.nio.file.Files.createSymbolicLink(File(ports, "$name (DroidDeck)").toPath(), download.toPath())
        val target = PortData.defaultTarget(port, null, root)
        assertEquals(File(ports, "$name (DroidDeck 2)"), target)
        assertTrue(PortData.inside(target, ports))
    }

    @Test fun aSourceThatChangesWhileItIsReadLeavesTheOldCopy() {
        val src = tmp.newFolder("moving")
        File(src, "a.bin").writeText("NEW!")
        val target = File(tmp.newFolder("out"), "game").apply { mkdirs() }
        File(target, "a.bin").writeText("old")
        val record = File(tmp.root, "moving.json")
        val plan = PortData.Plan(src, target, PortData.Shape.FOLDER, record = record)
        val touched = java.util.concurrent.atomic.AtomicBoolean(false)
        assertThrows(java.io.IOException::class.java) {
            PortData.copy(plan) { if (touched.compareAndSet(false, true)) File(src, "a.bin").setLastModified(5_000) }
        }
        assertEquals("old", File(target, "a.bin").readText())
        assertTrue(target.listFiles()!!.none { it.name.endsWith(".part") })
        PortData.copy(plan)
        assertEquals("NEW!", File(target, "a.bin").readText())
    }

    @Test fun foldersZipsAndFileNamesComeFromTheInstructions() {
        val port = PortCatalog.fromRecompa(JSONObject(updates), listOf("arm64-v8a")).single()
        val (a, b) = port.needs
        assertEquals("Android/data/io.x.pvz/files", a.path)
        assertEquals(PortCatalog.PathSource.INSTRUCTIONS, a.pathSource)
        assertEquals(listOf("main.pak", "properties"), a.names)
        assertFalse(a.wantsZip)
        assertNull(b.path)
        assertTrue(b.wantsZip)
        assertTrue(b.zipOk)
        assertEquals("thor/x", PortCatalog.pathInText("Copy it to `/sdcard/thor/x` and `/sdcard/thor/x/`."))
        assertNull(PortCatalog.pathInText("Copy it to `/sdcard/a` or `/sdcard/b`."))
    }

    @Test fun decompBuddysFolderFillsARecompaNeedWithoutOne() {
        val recompa = PortCatalog.fromRecompa(JSONObject(recompa), listOf("arm64-v8a"))
        val balatro = recompa[1]
        val buddy = balatro.copy(id = "db:bal", sources = listOf("decomp-buddy"),
            needs = listOf(PortCatalog.DataNeed("db0", "x", "", PortCatalog.Delivery.SHARED_FOLDER, "Balatro/game", null, true, PortCatalog.PathSource.DECOMP_BUDDY)))
        val merged = PortCatalog.merge(recompa, listOf(buddy)).first { it.id == "balatro" }
        assertEquals("Balatro/game", merged.needs.single().path)
        assertEquals(PortCatalog.PathSource.DECOMP_BUDDY, merged.needs.single().pathSource)
        // Buddy's Steam app id fills in when Recompa names none; Recompa's own stays when it does.
        val withId = PortCatalog.merge(recompa.map { if (it.id == "balatro") it.copy(steamAppIds = emptySet()) else it },
            listOf(buddy.copy(steamAppIds = setOf("2379780")))).first { it.id == "balatro" }
        assertEquals(setOf("2379780"), withId.steamAppIds)
        val own = PortCatalog.merge(recompa.map { if (it.id == "balatro") it.copy(steamAppIds = setOf("1")) else it },
            listOf(buddy.copy(steamAppIds = setOf("2379780")))).first { it.id == "balatro" }
        assertEquals(setOf("1"), own.steamAppIds)
    }

    @Test fun copiesOnlyWhatTheInstructionsName() {
        val src = tmp.newFolder("pvz")
        File(src, "properties").mkdirs()
        File(src, "properties/a.xml").writeText("a")
        File(src, "main.pak").writeText("pak")
        File(src, "PlantsVsZombies.exe").writeText("exe")
        val port = PortCatalog.fromRecompa(JSONObject(updates), listOf("arm64-v8a")).single()
        val need = port.needs[0]
        assertEquals(listOf("main.pak", "properties"), PortData.present(src, need.names))
        val target = File(tmp.newFolder("out"), "t")
        PortData.copy(PortData.plan(port, need, src, target, PortData.Shape.FOLDER, listOf("main.pak", "properties")))
        assertEquals("pak", File(target, "main.pak").readText())
        assertEquals("a", File(target, "properties/a.xml").readText())
        assertFalse(File(target, "PlantsVsZombies.exe").exists())
    }

    @Test fun theBuildAPortNeedsComesFromItsInstructions() {
        assertEquals("macos", PortCatalog.osIn("You need the files from your own copy of Cyberpunk 2077 **for macOS**."))
        assertEquals("linux", PortCatalog.osIn("Hollow Knight: Silksong from Steam (Linux version)"))
        assertEquals("linux", PortCatalog.osIn("RimWorld for Linux (Steam or GOG)"))
        assertNull(PortCatalog.osIn("Copy your PC installation to the nfsu1 folder."))
        // This catalog's own "Windows version" stands; the other catalog's "macOS version" fills in only when it's silent.
        fun need(text: String) = PortCatalog.DataNeed("d", "Game files", text, PortCatalog.Delivery.SHARED_FOLDER, null, null, true)
        assertNull(need("Use the Windows version of the game.").withHint("macOS version (2.5)").os)
        assertEquals("macos", need("Copy the game folder.").withHint("macOS version (2.5)").os)
    }

    @Test fun theVersionAPortNamesPicksItsBranch() {
        val b = listOf(
            PortsState.SteamBranch("public", "", 1), PortsState.SteamBranch("1_5_12459", "", 2),
            PortsState.SteamBranch("1_5_12620", "", 3), PortsState.SteamBranch("2_5_old", "Patch 2.5", 4), PortsState.SteamBranch("2_51_old", "", 5),
        )
        assertEquals("1_5_12620", PortsState.branchFor("version 1.5.12620 (\"Voidheart\")", b))
        // A longer version that starts the same is another build.
        assertEquals("1_5_12620", PortsState.branchFor("version 1.5.12620", listOf(PortsState.SteamBranch("1_5_12620_1", "", 9)) + b))
        assertEquals("2_5_old", PortsState.branchFor("version 2.5", listOf(PortsState.SteamBranch("1_2_5", "", 10)) + b))
        assertEquals("beta_2_5", PortsState.branchFor("version 2.5", listOf(PortsState.SteamBranch("beta_2_5", "", 11))))
        assertEquals("2_5_old", PortsState.branchFor("macOS game folder (version 2.5)", b))
        assertNull(PortsState.branchFor("version 3.1", b))
        assertEquals("1_5_12620", PortsState.branchFor("Requires version 1.5.12620.", b))
        assertNull(PortsState.branchFor("Cyberpunk 2077", b))
    }

    @Test fun aPlansDocumentWithTrailingDataIsRejected() {
        try {
            PortCatalog.androidPlans(StringReader(buddyPlans + "{\"bad\":"))
            throw AssertionError("expected an error")
        } catch (_: Exception) {
        }
    }

    @Test fun steamIdsComeFromStoreLinksAndAppNumbers() {
        assertEquals(setOf("10150"), PortCatalog.steamIdsIn("You need PC Prototype (Steam, app 10150, build 19788432)."))
        assertEquals(setOf("480490"), PortCatalog.steamIdsIn("Your own PC copy of the base game (Steam App ID 480490), Danielle build."))
        assertEquals(setOf("382900"), PortCatalog.steamIdsIn("FINAL FANTASY VI (PC, Steam 2015, app 382900)"))
        assertEquals(setOf("517790"), PortCatalog.steamIdsIn("see https://store.steampowered.com/app/517790/Caesar_3/"))
        assertTrue(PortCatalog.steamIdsIn("Copy the app folder 1234 times").isEmpty())
    }

    @Test fun recompSteamMatchesUseTheCatalogAppIdInsteadOfSameTitle() {
        val feed = JSONObject("""
            {"ports":[{"id":"pc-decomp-pr-2k17","name":"Prey","game":"Prey","original_platform":"pc","type":"recomp",
              "steam":{"appid":480490,"installdir":"Prey"},
              "forks":[{"repo":"phys-winner/pc_decomp_pr_2k17","release":{"tag":"v0.2-dev","asset":{"url":"https://example.invalid/prey.apk"}}}]}]}
        """.trimIndent())
        val prey = PortCatalog.fromRecompa(feed, listOf("arm64-v8a")).single()
        val wrongInstalled = PortMatch.Copy(Store.STEAM, "3970", "Prey", tmp.newFolder(), null)
        val rightOwned = PortMatch.Copy(Store.STEAM, "480490", "Prey", null, null)
        assertEquals(setOf("480490"), prey.steamAppIds)
        assertTrue(PortMatch.find(prey, listOf(wrongInstalled)).isEmpty())
        val match = PortMatch.find(prey, listOf(wrongInstalled, rightOwned)).single()
        assertEquals(rightOwned, match.copy)
        assertEquals(PortMatch.How.EXACT, match.how)
    }

    @Test fun invalidStructuredSteamIdStillLetsInstructionsSupplyAnId() {
        val feed = JSONObject(recompa)
        feed.getJSONArray("ports").getJSONObject(0).put("steam", JSONObject().put("appid", "0"))
        val sonic = PortCatalog.fromRecompa(feed, listOf("arm64-v8a")).first()
        assertEquals(setOf("200940"), sonic.steamAppIds)
    }

    @Test fun titlesFollowDecompBuddysRules() {
        assertTrue(PortMatch.sameGame("Fallout 2", "Fallout 2: A Post Nuclear Role Playing Game"))
        assertFalse(PortMatch.sameGame("Fallout", "Fallout 2"))
        assertTrue(PortMatch.sameGame("Civilization II", "Sid Meier's Civilization II"))
        assertTrue(PortMatch.sameGame("Diablo", "Diablo + Hellfire".substringBefore(" +")))
        assertTrue(PortMatch.sameGame("Batman: Arkham City", "Batman™: Arkham City - Game of the Year Edition"))
        assertFalse(PortMatch.sameGame("Doom", "Doom Eternal"))
        // Another subtitle is another game; an edition's name or a tagline is not.
        assertFalse(PortMatch.sameGame("Fallout", "Fallout: New Vegas"))
        assertFalse(PortMatch.sameGame("Half-Life", "Half-Life: Alyx"))
        assertFalse(PortMatch.sameGame("Deus Ex", "Deus Ex: Mankind Divided™"))
        assertFalse(PortMatch.sameGame("Call of Duty", "Call of Duty: Infinite Warfare"))
        assertTrue(PortMatch.sameGame("Deus Ex", "Deus Ex: Game of the Year Edition"))
        assertTrue(PortMatch.sameGame("Fallout", "Fallout: A Post Nuclear Role Playing Game"))
        assertTrue(PortMatch.sameGame("Mafia II", "Mafia II: Definitive Edition"))
        assertFalse(PortMatch.sameGame("The Elder Scrolls IV: Oblivion", "The Elder Scrolls IV: Oblivion Remastered"))
        assertTrue(PortMatch.sameGame("The Elder Scrolls IV: Oblivion", "The Elder Scrolls IV: Oblivion Game of the Year Edition (2009)"))
        // Punctuation doesn't matter.
        assertTrue(PortMatch.sameGame("The Sims: Legacy Collection", "The Sims™ Legacy Collection"))
    }

    @Test fun aSteamIdInTheCatalogDecidesSteamMatches() {
        val sonic = ports()[0]
        fun copy(store: Store, id: String, title: String) = PortMatch.Copy(store, id, title, null, null)
        assertEquals(PortMatch.How.EXACT, PortMatch.how(sonic, copy(Store.STEAM, "200940", "Sonic CD")))
        assertNull(PortMatch.how(sonic, copy(Store.STEAM, "1", "Sonic CD")))
        assertEquals(PortMatch.How.TITLE, PortMatch.how(sonic, copy(Store.GOG, "5", "Sonic CD")))
        // Steam's DOOM (2016) shares the classic's name; a port of the classic names no id, so the title alone can't place it.
        val doom = sonic.copy(name = "DOOM", game = "DOOM", aliases = emptyList(), steamAppIds = emptySet())
        assertNull(PortMatch.how(doom, copy(Store.STEAM, "379720", "DOOM")))
        assertEquals(PortMatch.How.TITLE, PortMatch.how(doom, copy(Store.STEAM, "2280", "DOOM")))
    }

    @Test fun aPortThatRunsOneStoresBuildSaysWhich() {
        val sonic = ports()[0]
        fun need(text: String) = PortCatalog.DataNeed("d", "Game files", text, PortCatalog.Delivery.SHARED_FOLDER, null, null, true)
        // CyPort's fork build runs both stores (PortCatalog.withForkOverrides), so its page offers either.
        assertNull(PortCatalog.storeOnly(sonic.copy(id = "cyport"), null))
        assertNull(PortCatalog.storeOnly(sonic.copy(id = "cyport"), need("Cyberpunk 2077 for Mac, GOG version 2.3.1.")))
        val cyport = PortCatalog.withForkOverrides(listOf(sonic.copy(id = "cyport"), sonic)).first()
        assertEquals(listOf("xXJSONDeruloXx/cyport-android"), cyport.apks.map { it.repo })
        assertEquals("com.cyport.android", cyport.apks.single().pkg)
        // Upstream's CyPort on the same package reads as the old key: uninstall first.
        assertEquals(PortApk.Trust.OLD_KEY, PortApk.trust(null, cyport.apks, "com.cyport.android",
            listOf("e78570dbbb2ea64edaf784d258ea8ae52072dbe53e64f53d13229b7df271f3bd")))
        assertEquals(sonic.apks, PortCatalog.withForkOverrides(listOf(sonic)).single().apks)
        assertEquals(Store.GOG, PortCatalog.storeOnly(sonic, need("Cyberpunk 2077 for macOS, version 2.5 (GOG).")))
        assertEquals(Store.STEAM, PortCatalog.storeOnly(sonic, need("Use the Steam version of the game.")))
        assertNull(PortCatalog.storeOnly(sonic, need("Your copy from GOG or Steam works.")))
        assertNull(PortCatalog.storeOnly(sonic, need("Use the Steam or GOG version of the game.")))
        assertEquals(Store.GOG, PortCatalog.storeOnly(sonic, need("Use the GOG version, not Steam.")))
        assertNull(PortCatalog.storeOnly(sonic, need("Use the Steam version or GOG.")))
        assertNull(PortCatalog.storeOnly(sonic, need("Use the GOG release or the Steam one.")))
        assertNull(PortCatalog.storeOnly(sonic, need("Copy the game folder.")))
        assertNull(PortCatalog.storeOnly(sonic, need("GOG version 2.3.1; the Steam Mac version 2.5.0 also works.")))
        assertEquals(Store.STEAM, PortCatalog.storeOnly(sonic, need("Use the Steam Linux build.")))
    }

    @Test fun recompsJobsSayWhatTheyDoInDownloads() {
        fun entry(id: String, origin: String?) = com.droiddeck.launcher.stores.download.DownloadEntry(store = Store.STEAM, id = id, name = "x", origin = origin)
        assertEquals(com.droiddeck.launcher.stores.download.DownloadVerb.COPY, entry("recomps-data-pvz", "recomps:pvz").verb)
        assertEquals(com.droiddeck.launcher.stores.download.DownloadVerb.FETCH, entry("recomps-store-pvz", "recomps:pvz").verb)
        assertEquals(com.droiddeck.launcher.stores.download.DownloadVerb.INSTALL, entry("recomps-apk-pvz", "recomps:pvz").verb)
        assertEquals(com.droiddeck.launcher.stores.download.DownloadVerb.INSTALL, entry("recomps-data-pvz", null).verb)
    }

    @Test fun installedCopiesRankBeforeOwnedOnes() {
        val diablo = ports()[2]
        val folder = tmp.newFolder("diablo")
        val found = PortMatch.find(diablo, listOf(
            PortMatch.Copy(Store.GOG, "1", "Diablo", null, null),
            PortMatch.Copy(Store.GOG, "1", "Diablo", folder, null),
            PortMatch.Copy(Store.STEAM, "2", "Diablo IV", null, null),
        ))
        assertEquals(2, found.size)
        assertTrue(found[0].installed)
        assertFalse(found[1].installed)
    }

    @Test fun matchingAThousandOwnedGamesIsQuick() {
        val all = ports()
        val many = (0 until 3000).map { PortMatch.Copy(Store.GOG, "$it", "Some Game $it: The Sequel", null, null) } +
            PortMatch.Copy(Store.GOG, "x", "Diablo + Hellfire", null, null) + PortMatch.Copy(Store.STEAM, "200940", "Sonic CD", null, null)
        val bigCatalog = (0 until 400).map { i -> all[i % all.size].copy(id = "p$i", game = "Port $i", name = "Port $i", aliases = emptyList(), steamAppIds = emptySet()) } + all
        val start = System.nanoTime()
        val index = PortMatch.Index(many)
        val found = bigCatalog.associate { it.id to PortMatch.find(it, index) }.filterValues { it.isNotEmpty() }
        assertTrue("took ${(System.nanoTime() - start) / 1_000_000} ms", System.nanoTime() - start < 5_000_000_000L)
        assertEquals(setOf("sonic-cd"), found.keys)
        assertEquals(PortMatch.How.EXACT, found.getValue("sonic-cd").single().how)
    }

    @Test fun locateFindsANamedFileWithoutCase() {
        val root = tmp.newFolder("game")
        File(root, "Data/Sub").mkdirs()
        File(root, "Data/Sub/diabdat.mpq").writeText("x")
        assertEquals(File(root, "Data/Sub/diabdat.mpq"), PortMatch.locate(root, "DIABDAT.MPQ"))
        assertNull(PortMatch.locate(root, "missing.bin"))
    }

    @Test fun copiesTheWholeFolderOrJustTheFileItNeeds() {
        val src = tmp.newFolder("src")
        File(src, "RSDK").mkdirs()
        File(src, "RSDK/Data.rsdk").writeText("data")
        File(src, "readme.txt").writeText("hi")
        val sonic = ports()[0]
        val root = tmp.newFolder("sdcard")
        val target = PortData.defaultTarget(sonic, sonic.needs[0], root)
        assertEquals(File(root, "RSDK/v3"), target)
        val only = PortData.plan(sonic, sonic.needs[0], src, target, PortData.Shape.FOLDER)
        assertEquals(File(target, "Data.rsdk"), PortData.copy(only))
        assertEquals("data", File(target, "Data.rsdk").readText())
        assertFalse(File(target, "readme.txt").exists())

        val diablo = ports()[2]
        val whole = PortData.plan(diablo, null, src, File(root, "whole"), PortData.Shape.FOLDER)
        PortData.copy(whole)
        assertEquals("hi", File(root, "whole/readme.txt").readText())
        assertEquals("data", File(root, "whole/RSDK/Data.rsdk").readText())
    }

    @Test fun zipsTheGameForPortsThatImportArchives() {
        val src = tmp.newFolder("bal")
        File(src, "Balatro.exe").writeText("exe")
        File(src, "sub").mkdirs()
        File(src, "sub/a.txt").writeText("a")
        val balatro = ports()[1]
        val root = tmp.newFolder("out")
        val target = PortData.defaultTarget(balatro, balatro.needs[0], root)
        assertEquals(File(root, "Download/DroidDeckPorts/Balatro"), target)
        val out = PortData.copy(PortData.plan(balatro, balatro.needs[0], src, target, PortData.Shape.ZIP))
        assertEquals(File(root, "Download/DroidDeckPorts/Balatro.zip"), out)
        ZipFile(out).use { z -> assertEquals(listOf("Balatro.exe", "sub/a.txt"), z.entries().asSequence().map { it.name }.toList()) }
    }

    @Test fun otherAppsPrivateFoldersAreRecognised() {
        assertTrue(PortData.isPrivateAppFolder("Android/data/org.x/files"))
        assertTrue(PortData.isPrivateAppFolder("/android/obb/org.x"))
        assertFalse(PortData.isPrivateAppFolder("Android/media/org.x"))
        assertFalse(PortData.isPrivateAppFolder("RSDK/v3"))
        assertEquals("org.x", PortData.packageOfPrivateFolder("Android/data/org.x/files"))
        assertEquals("Bad Name", PortData.safeName("Bad: Name?"))
    }

    @Test fun privateMediaAndPublicFoldersFollowAndroidsRules() {
        val root = tmp.newFolder("storage")
        File(root, "Android/data/org.x").mkdirs()
        File(root, "Games").mkdirs()
        val data = File(root, "Android/data/org.x/files")
        assertFalse(PortData.canWrite(data, root, 34, ownerInstalled = true))
        assertFalse(PortData.canWrite(data, root, 29, ownerInstalled = false))
        assertTrue(PortData.canWrite(data, root, 29, ownerInstalled = true))
        assertTrue(PortData.canWrite(File(root, "Android/media/org.x/mw2"), root, 34))
        assertTrue(PortData.canWrite(File(root, "Games/New/Folder"), root, 34))
        assertEquals(PortData.Kind.APP_MEDIA, PortData.kindOf("Android/media/dev.iw4j.iw4l/mw2/"))
        assertEquals(PortData.Kind.APP_PRIVATE, PortData.kindOf("Android/obb/com.x/base"))
        assertEquals(PortData.Kind.PUBLIC, PortData.kindOf("RSDK/v3"))
        assertEquals("dev.iw4j.iw4l", PortData.packageOfFolder("Android/media/dev.iw4j.iw4l/mw2"))
        assertNull(PortData.packageOfFolder("Games/Android/x"))
    }

    @Test fun aMissingRequestedFileStopsTheCopy() {
        val src = tmp.newFolder("nodata")
        File(src, "readme.txt").writeText("x")
        val sonic = ports()[0]
        try {
            PortData.plan(sonic, sonic.needs[0], src, tmp.newFolder("t1"), PortData.Shape.FOLDER)
            throw AssertionError("expected MissingFile")
        } catch (e: PortData.MissingFile) {
            assertEquals("Data.rsdk", e.name)
        }
    }

    @Test fun overlappingFoldersAreRefused() {
        val game = tmp.newFolder("Game")
        File(game, "A").mkdirs()
        File(game, "A/a.bin").writeText("12345")
        assertTrue(PortData.overlaps(File(game, "A"), game))
        assertTrue(PortData.overlaps(game, File(game, "A/out")))
        assertFalse(PortData.overlaps(File(game, "A"), File(game, "B")))
        assertFalse(PortData.overlaps(File(tmp.root, "Gam"), game))
        try {
            PortData.copy(PortData.Plan(File(game, "A"), game, PortData.Shape.FOLDER))
            throw AssertionError("expected Overlap")
        } catch (_: PortData.Overlap) {
        }
        assertEquals("12345", File(game, "A/a.bin").readText())
    }

    @Test fun aLinkInTheTargetCannotCarryACopyOutside() {
        val src = tmp.newFolder("lsrc")
        File(src, "sub").mkdirs()
        File(src, "sub/a.bin").writeText("x")
        val outside = tmp.newFolder("outside")
        val target = tmp.newFolder("ltarget")
        java.nio.file.Files.createSymbolicLink(File(target, "sub").toPath(), outside.toPath())
        try {
            PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER))
            throw AssertionError("expected IOException")
        } catch (_: java.io.IOException) {
        }
        assertFalse(File(outside, "a.bin").exists())
        // A missing folder beneath the link must not be created outside either.
        val deeper = tmp.newFolder("lsrc2")
        File(deeper, "sub/new").mkdirs()
        File(deeper, "sub/new/b.bin").writeText("y")
        try {
            PortData.copy(PortData.Plan(deeper, target, PortData.Shape.FOLDER))
            throw AssertionError("expected IOException")
        } catch (_: java.io.IOException) {
        }
        assertFalse(File(outside, "new").exists())
        assertNull(PortCatalog.safePath("/sdcard/elsewhere"))
    }

    @Test fun locateDoesNotSearchLinkedFoldersOutside() {
        val src = tmp.newFolder("game2")
        val outside = tmp.newFolder("elsewhere")
        File(outside, "DIABDAT.MPQ").writeText("x")
        java.nio.file.Files.createSymbolicLink(File(src, "link").toPath(), outside.toPath())
        assertNull(PortMatch.locate(src, "DIABDAT.MPQ"))
        assertNull(PortMatch.locate(src, "link/DIABDAT.MPQ"))
    }

    @Test fun aZipSelectorThatMatchesNothingFails() {
        val zip = File(tmp.root, "r.zip")
        java.util.zip.ZipOutputStream(zip.outputStream()).use { z ->
            listOf("x86/a-x86.apk", "arm/a-arm.apk").forEach { z.putNextEntry(java.util.zip.ZipEntry(it)); z.write(it.toByteArray()); z.closeEntry() }
        }
        assertEquals("arm/a-arm.apk", PortApk.unzipApk(zip, Regex("arm"), File(tmp.root, "o1.apk")).readText())
        assertEquals("x86/a-x86.apk", PortApk.unzipApk(zip, null, File(tmp.root, "o2.apk")).readText())
        try {
            PortApk.unzipApk(zip, Regex("riscv"), File(tmp.root, "o3.apk"))
            throw AssertionError("expected IOException")
        } catch (_: java.io.IOException) {
        }
    }

    @Test fun cpuCheck() {
        assertTrue(PortApk.fits(emptySet(), listOf("arm64-v8a")))
        assertTrue(PortApk.fits(setOf("arm64-v8a", "x86_64"), listOf("arm64-v8a")))
        assertFalse(PortApk.fits(setOf("armeabi-v7a"), listOf("arm64-v8a")))
    }

    @Test fun markdownBecomesPlainText() {
        assertEquals("Copy Balatro.exe from Steam (see link (https://x))", plainText("Copy `Balatro.exe` from **Steam** (see [link](https://x))"))
    }

    @Test fun yourGamesComeFirst() {
        val all = ports()
        val folder = tmp.newFolder("g")
        val rows = listOf(
            PortRow(all[0], emptyList(), null),
            PortRow(all[1], listOf(PortMatch.Found(PortMatch.Copy(Store.STEAM, "1", "Balatro", null, null), PortMatch.How.TITLE)), null),
            PortRow(all[2], listOf(PortMatch.Found(PortMatch.Copy(Store.GOG, "1", "Diablo", folder, null), PortMatch.How.TITLE)), null),
        )
        assertEquals(listOf("db:devx", "balatro", "sonic-cd"), visiblePorts(rows, "", PortFilter.ALL).map { it.port.id })
        assertEquals(listOf("db:devx", "balatro"), visiblePorts(rows, "", PortFilter.YOURS).map { it.port.id })
        assertEquals(listOf("sonic-cd"), visiblePorts(rows, "sonic", PortFilter.ALL).map { it.port.id })
        // The sort menu's orders.
        val byName = visiblePorts(rows, "", PortFilter.ALL, com.droiddeck.launcher.ui.PortSort.TITLE_ASC).map { it.port.name.lowercase() }
        assertEquals(byName.sorted(), byName)
        assertEquals(byName.reversed(), visiblePorts(rows, "", PortFilter.ALL, com.droiddeck.launcher.ui.PortSort.TITLE_DESC).map { it.port.name.lowercase() })
        val popular = visiblePorts(rows, "", PortFilter.ALL, com.droiddeck.launcher.ui.PortSort.POPULAR).map { it.port.downloads }
        assertEquals(popular.sortedDescending(), popular)
    }

    @Test fun yourGamesAreTheOnesStillToSetUp() {
        val all = ports()
        val owned = listOf(PortMatch.Found(PortMatch.Copy(Store.STEAM, "1", "Balatro", null, null), PortMatch.How.TITLE))
        val rows = listOf(
            PortRow(all[1], owned, PortApk.Installed("com.example.balatro", "1.0", null, null)),
            PortRow(all[2], owned, null),
        )
        assertEquals(listOf(all[2].id), visiblePorts(rows, "", PortFilter.YOURS).map { it.port.id })
        assertEquals(listOf(all[1].id), visiblePorts(rows, "", PortFilter.INSTALLED).map { it.port.id })
    }

    private fun savedRows(entries: List<DownloadEntry>): JSONArray {
        assertTrue(SavedQueue.save(entries)!!.get())
        return JSONArray(File(RuntimeEnvironment.getApplication().filesDir, "store-queue.json").readText())
    }

    @Test fun aRecompsStoreDownloadIsSavedForTheNextStartWithItsTarget() {
        val app = RuntimeEnvironment.getApplication()
        val port = ports().first { it.id == "sonic-cd" }
        val target = tmp.newFolder("gta")
        val job = PortsState.storeJob(port, port.needs.first(), target, "Sonic CD (Steam)", 4096).put("appId", 200940).put("os", "windows").put("branch", "public")
        val entry = DownloadEntry(Store.STEAM, PortsState.jobId(port.id, PortsState.JobKind.STORE), "Sonic CD (Steam)", state = DownloadState.PAUSED)
        SavedQueue.rememberJob(app, entry.key, job)
        val back = SavedQueue.rowOf(savedRows(listOf(entry)).getJSONObject(0))
        assertEquals(entry.key, back.key)
        assertTrue(back.paused)
        assertNull(back.item)
        assertEquals(target.path, back.job!!.getString("target"))
        assertEquals(PortsState.deliveryKey(port.id, port.needs.first()), back.job!!.getString("delivery"))
        assertEquals(200940, back.job!!.getInt("appId"))
        assertEquals(4096L, back.job!!.getLong("bytes"))
        assertEquals(0, savedRows(listOf(entry.copy(state = DownloadState.CANCELLED))).length())
    }

    @Test fun aStoreInstallStillRestoresAsItsCatalogItem() {
        val app = RuntimeEnvironment.getApplication()
        val item = CatalogItem(Store.GOG, "1207658924", "Some Game", null, owned = true, sizeBytes = 10)
        val root = tmp.newFolder("library")
        SavedQueue.remember(app, item, root)
        val back = SavedQueue.rowOf(savedRows(listOf(DownloadEntry(Store.GOG, item.id, item.title))).getJSONObject(0))
        assertEquals("gog:1207658924", back.key)
        assertNull(back.job)
        assertEquals(item.id, back.item!!.id)
        assertEquals(root.absolutePath, back.root!!.absolutePath)
        assertFalse(back.paused)
    }

    @Test fun aFolderBeingWrittenNeverReadsAsDeliveredUntilItsJobFinishes() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val target = tmp.newFolder("partial-target")
        val other = tmp.newFolder("other-target")
        File(target, "x.rpf").writeText("half")
        val key = PortsState.deliveryKey("partial-port", null)
        PortsState.markDelivered(app, key, target.path)
        looper.idle()
        assertTrue(PortsState.deliveredAny("partial-port"))
        PortsState.markPartial(app, target.path)
        looper.idle()
        assertTrue(PortsState.isPartial(target.path))
        assertFalse(PortsState.isPartial(other.path))
        assertFalse(PortsState.deliveredAny("partial-port"))
        assertTrue(File(app.filesDir, "ports/partial.json").readText().contains(target.name))
        PortsState.markDelivered(app, key, target.path)
        looper.idle()
        assertFalse(PortsState.isPartial(target.path))
        assertTrue(PortsState.deliveredAny("partial-port"))
    }

    @Test fun aCompletedSingleFileDoesNotUnblockItsPartialParent() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val folder = tmp.newFolder("paused-export")
        val old = folder.resolve("half.bin").apply { writeText("half") }
        val data = folder.resolve("Data.rsdk").apply { writeText("complete") }
        val key = PortsState.deliveryKey("single-file", null)
        PortsState.markPartial(app, folder.path)
        PortsState.markDelivered(app, key, data.path)
        looper.idle()
        assertTrue(PortsState.isPartial(folder.path))
        assertTrue(PortsState.isPartial(old.path))
        assertFalse(PortsState.isPartial(data.path))
        assertTrue(PortsState.deliveredAny("single-file"))

        PortsState.loadPartial(app, prune = true)
        looper.idle()
        assertFalse(PortsState.isPartial(data.path))
        PortsState.markPartial(app, folder.path)
        looper.idle()
        assertTrue(PortsState.isPartial(data.path))
        assertFalse(PortsState.deliveredAny("single-file"))
    }

    @Test fun gameFileDiscoveryChecksTheMatchedFileNotItsScanRoot() {
        val root = tmp.newFolder("scan-root")
        val nested = File(root, "a").apply { mkdir() }
        val file = File(nested, "Data.rsdk").apply { writeText("partial") }
        val need = PortCatalog.fromRecompa(JSONObject(recompa), listOf("arm64-v8a")).first { it.id == "sonic-cd" }.needs.single()
        val pending = PortPartial.begin(emptySet(), nested.path)
        assertFalse(PortMatch.holdsGame(root, need) { PortPartial.isPartial(pending, it) })
        val pausedParent = PortPartial.begin(emptySet(), root.path)
        val completeFile = PortPartial.finish(pausedParent, file.path)
        assertTrue(PortMatch.holdsGame(root, need) { PortPartial.isPartial(completeFile, it) })
        assertFalse(PortMatch.holdsGame(root, null) { PortPartial.isPartial(completeFile, it) })
        File(root, "b").apply { mkdir() }.resolve(file.name).writeText("complete")
        assertTrue(PortMatch.holdsGame(root, need) { PortPartial.isPartial(pending, it) })
    }

    @Test fun unnamedDiscoveryNeedsACompletedFileOutsidePartialSubtrees() {
        val root = tmp.newFolder("unnamed-scan")
        val sub = root.resolve("container/export").apply { mkdirs() }
        val half = sub.resolve("half.bin").apply { writeText("half") }
        root.resolve(".droiddeck-gog").apply { mkdir() }.resolve("manifest.json").writeText("{}")
        root.resolve("empty").mkdir()
        val pending = PortPartial.begin(emptySet(), sub.path)
        assertFalse(PortMatch.holdsGame(root, null) { PortPartial.isPartial(pending, it) })
        assertFalse(PortMatch.holdsGame(root, null) { it == half.path })
        val done = PortPartial.finish(pending, sub.path, folder = true)
        assertTrue(PortMatch.holdsGame(root, null) { PortPartial.isPartial(done, it) })
        root.resolve("container/complete.bin").writeText("valid")
        assertTrue(PortMatch.holdsGame(root, null) { PortPartial.isPartial(pending, it) })
    }

    @Test fun aCompletedNestedFolderIsReadyUntilAnOverlappingWrite() {
        val root = tmp.newFolder("paused-parent").path
        val nested = "$root/export"
        val incoming = "$nested/sub"
        val sibling = "$root/unrelated"
        val child = "$nested/Data.rsdk"
        val paused = PortPartial.begin(emptySet(), root)
        val fileReady = PortPartial.finish(paused, child)
        assertTrue(PortPartial.isPartial(fileReady, "$child/descendant"))
        val writing = PortPartial.begin(fileReady, nested)
        assertTrue(PortPartial.isPartial(writing, child))
        val done = PortPartial.finish(writing, nested, folder = true)
        assertFalse(PortPartial.isPartial(done, nested))
        assertFalse(PortPartial.isPartial(done, child))
        assertFalse(PortPartial.isPartial(PortPartial.prune(done) { true }, child))
        val pendingNested = PortPartial.begin(paused, incoming)
        val completeParent = PortPartial.finish(PortPartial.begin(pendingNested, nested), nested, folder = true)
        assertTrue(PortPartial.isPartial(completeParent, "$incoming/incomplete.bin"))
        assertFalse(PortPartial.isPartial(completeParent, child))
        assertTrue(PortPartial.isPartial(done, root))
        assertTrue(PortPartial.isPartial(done, sibling))
        assertTrue(PortPartial.isPartial(PortPartial.begin(done, incoming), nested))
        assertTrue(PortPartial.isPartial(PortPartial.begin(done, root), nested))
        assertFalse(PortPartial.isPartial(PortPartial.begin(done, sibling), nested))
    }

    @Test fun aPartialMarkThatCannotReplaceItsTargetStopsTheCopy() {
        val app = RuntimeEnvironment.getApplication()
        val ports = File(app.filesDir, "ports")
        val aside = File(app.filesDir, "ports-unpublished-aside")
        if (ports.exists()) assertTrue(ports.renameTo(aside))
        val src = tmp.newFolder("unpublished-src")
        File(src, "a.bin").writeText("new")
        val target = tmp.newFolder("unpublished-target")
        File(target, "a.bin").writeText("old")
        try {
            val obstacle = File(ports, "partial.json")
            assertTrue(obstacle.mkdirs())
            File(obstacle, "keep").writeText("not a file")
            assertThrows(java.io.IOException::class.java) {
                PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER),
                    starting = { PortsState.markPartial(app, target.path) })
            }
        } finally {
            ports.deleteRecursively()
            if (aside.exists()) assertTrue(aside.renameTo(ports))
        }
        assertEquals("old", File(target, "a.bin").readText())
    }

    private fun partialOnDisk(app: android.content.Context): Set<String> =
        JSONArray(File(app.filesDir, "ports/partial.json").readText()).let { a -> (0 until a.length()).map(a::getString).toSet() }

    @Test fun aMarkThatCannotBeSavedStopsTheCopyBeforeItTouchesTheFolder() {
        val app = RuntimeEnvironment.getApplication()
        val ports = File(app.filesDir, "ports")
        val aside = File(app.filesDir, "ports-aside")
        if (ports.exists()) assertTrue(ports.renameTo(aside))
        val src = tmp.newFolder("unsaved-src")
        File(src, "a.bin").writeText("new")
        val target = tmp.newFolder("unsaved-target")
        File(target, "a.bin").writeText("old")
        try {
            ports.writeText("not a folder")
            assertThrows(java.io.IOException::class.java) {
                PortData.copy(PortData.Plan(src, target, PortData.Shape.FOLDER), starting = { PortsState.markPartial(app, target.path) })
            }
        } finally {
            ports.delete()
            if (aside.exists()) assertTrue(aside.renameTo(ports))
        }
        assertEquals("old", File(target, "a.bin").readText())
    }

    @Test fun aCopyRefusedBeforeItWritesLeavesNoMark() {
        val game = tmp.newFolder("Whole")
        File(game, "A").mkdirs()
        File(game, "A/a.bin").writeText("12345")
        var starts = 0
        assertThrows(PortData.Overlap::class.java) {
            PortData.copy(PortData.Plan(File(game, "A"), game, PortData.Shape.FOLDER), starting = { starts++ })
        }
        assertThrows(java.io.IOException::class.java) {
            PortData.copy(PortData.Plan(tmp.newFolder("empty-src"), tmp.newFolder("empty-target"), PortData.Shape.FOLDER), starting = { starts++ })
        }
        val delivered = tmp.newFolder("already-delivered")
        val original = File(delivered, "a.bin").apply { writeText("original") }
        assertThrows(InterruptedException::class.java) {
            PortData.copy(PortData.Plan(File(game, "A"), delivered, PortData.Shape.FOLDER),
                cancelled = { true }, starting = { starts++ })
        }
        assertEquals("original", original.readText())
        assertEquals(0, starts)
        val fresh = File(tmp.root, "fresh-target")
        var existedAtStart: Boolean? = null
        PortData.copy(PortData.Plan(File(game, "A"), fresh, PortData.Shape.FOLDER), starting = { starts++; existedAtStart = fresh.exists() })
        assertEquals(1, starts)
        assertEquals(false, existedAtStart)
        assertEquals("12345", File(fresh, "a.bin").readText())
    }

    @Test fun theRefreshPruneKeepsMarksOfRunningJobsAndOfHalfWrittenFolders() {
        val app = RuntimeEnvironment.getApplication()
        val notYet = File(tmp.root, "not-created-yet")
        val gone = File(tmp.root, "removed-after-cancel")
        val half = tmp.newFolder("half-written")
        PortsState.markPartial(app, gone.path)
        PortsState.markPartial(app, half.path)
        var whileRunning = emptySet<String>()
        PortsState.exclusive(app, "prune-port", listOf(notYet), object : DownloadQueue.DownloadJob {
            override fun run(handle: DownloadQueue.JobHandle): String? {
                PortsState.markPartial(app, notYet.path)
                PortsState.loadPartial(app, prune = true)
                whileRunning = partialOnDisk(app)
                return null
            }

            override fun cancel(deleteFiles: Boolean) {}
        }).run(DownloadQueue.JobHandle("prune-port", java.util.concurrent.atomic.AtomicBoolean()))
        assertTrue(notYet.absolutePath in whileRunning)
        assertTrue(half.absolutePath in whileRunning)
        assertFalse(gone.absolutePath in whileRunning)
        PortsState.loadPartial(app, prune = true)
        assertFalse(notYet.absolutePath in partialOnDisk(app))
        assertTrue(half.absolutePath in partialOnDisk(app))
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test fun savedMarksLoadWithoutAllFilesAccessAndArePrunedOnlyWithIt() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val unseen = File(tmp.root, "unseen-delivered")
        val key = PortsState.deliveryKey("unseen-port", null)
        PortsState.markDelivered(app, key, unseen.path)
        looper.idle()
        val saved = runCatching { partialOnDisk(app) }.getOrDefault(emptySet()) + unseen.absolutePath
        File(app.filesDir, "ports").mkdirs()
        File(app.filesDir, "ports/partial.json").writeText(JSONArray(saved.toList()).toString())
        assertTrue(PortsState.deliveredAny("unseen-port"))
        PortsState.loadPartial(app, prune = false)
        looper.idle()
        assertTrue(PortsState.isPartial(unseen.path))
        assertFalse(PortsState.deliveredAny("unseen-port"))
        assertTrue(unseen.absolutePath in partialOnDisk(app))
        PortsState.loadPartial(app, prune = true)
        looper.idle()
        assertFalse(PortsState.isPartial(unseen.path))
        assertFalse(unseen.absolutePath in partialOnDisk(app))
        assertTrue(PortsState.deliveredAny("unseen-port"))
    }

    @Test fun aGogDownloadThatFailsBeforeWritingLeavesTheFolderUnmarked() {
        val app = RuntimeEnvironment.getApplication()
        val folder = tmp.newFolder("gog-delivered")
        File(folder, "game.exe").writeText("whole")
        val item = CatalogItem(Store.GOG, "1207658924", "Some Game", null, owned = true, sizeBytes = 10)
        var starts = 0
        assertThrows(Exception::class.java) {
            com.droiddeck.launcher.stores.gog.GogExportJob(app, item, folder) { starts++ }
                .run(DownloadQueue.JobHandle("gog-unsigned", java.util.concurrent.atomic.AtomicBoolean()))
        }
        assertEquals(0, starts)
        assertEquals(listOf("game.exe"), folder.list()!!.toList())
        assertEquals("whole", File(folder, "game.exe").readText())
    }

    @Test fun savedRowsNotYetRestoredSurviveASaveMadeDuringTheRestore() {
        val app = RuntimeEnvironment.getApplication()
        val port = ports().first { it.id == "sonic-cd" }
        fun row(id: String) = JSONObject().put("paused", true).put("key", "${Store.STEAM.id}:$id")
            .put("job", PortsState.storeJob(port, null, tmp.newFolder(id), id, 1).put("appId", 1).put("os", "windows").put("branch", "public"))
        val first = row("restored-first")
        val second = row("restored-second")
        val third = row("restored-third")
        SavedQueue.hold(listOf(first, second, third).map { it to SavedQueue.rowOf(it) })
        val entry = DownloadEntry(Store.STEAM, "restored-first", "first", state = DownloadState.PAUSED)
        SavedQueue.rememberJob(app, entry.key, first.getJSONObject("job"))
        SavedQueue.settle("${Store.STEAM.id}:restored-third")
        fun keys() = savedRows(listOf(entry)).let { a -> (0 until a.length()).map { SavedQueue.rowOf(a.getJSONObject(it)).key } }
        assertEquals(listOf(entry.key, "${Store.STEAM.id}:restored-second"), keys())
        assertTrue(SavedQueue.rowOf(savedRows(listOf(entry)).getJSONObject(1)).paused)
        SavedQueue.settle("${Store.STEAM.id}:restored-second")
        assertEquals(listOf(entry.key), keys())
    }

    @Test fun aFileRecordedInsideAFolderBeingWrittenIsNotDelivered() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val target = tmp.newFolder("rsdk-target")
        val sibling = tmp.newFolder("rsdk-target-2")
        val file = File(target, "Data.rsdk").apply { writeText("whole") }
        val key = PortsState.deliveryKey("nested-port", null)
        PortsState.markDelivered(app, key, file.path)
        PortsState.markPartial(app, target.path)
        looper.idle()
        assertTrue(PortsState.isPartial(file.path))
        assertFalse(PortsState.isPartial(File(sibling, "Data.rsdk").path))
        assertFalse(PortsState.deliveredAny("nested-port"))
        PortsState.markDelivered(app, key, target.path)
        looper.idle()
        assertFalse(PortsState.isPartial(file.path))
        assertTrue(PortsState.deliveredAny("nested-port"))
    }

    @Test fun aFinishedFolderStaysUnmarkedWhenItsMarkCannotBeRemovedAndIsRemovedOnALaterSave() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val target = tmp.newFolder("unsaved-removal")
        val key = PortsState.deliveryKey("unsaved-removal-port", null)
        PortsState.markPartial(app, target.path)
        val blocker = File(app.filesDir, "ports/partial.json.new")
        try {
            assertTrue(File(blocker, "busy").apply { parentFile!!.mkdirs() }.createNewFile())
            PortsState.markDelivered(app, key, target.path)
            looper.idle()
            assertTrue(target.absolutePath in partialOnDisk(app))
            assertFalse(PortsState.isPartial(target.path))
            assertTrue(PortsState.deliveredAny("unsaved-removal-port"))
            PortsState.loadPartial(app, prune = false)
            looper.idle()
            assertFalse(PortsState.isPartial(target.path))
        } finally {
            blocker.deleteRecursively()
        }
        PortsState.loadPartial(app, prune = false)
        looper.idle()
        assertFalse(target.absolutePath in partialOnDisk(app))
        assertFalse(PortsState.isPartial(target.path))
        PortsState.markPartial(app, target.path)
        looper.idle()
        assertTrue(PortsState.isPartial(target.path))
        PortsState.markDelivered(app, key, target.path)
        looper.idle()
    }

    @Test fun aRejectedMarkKeepsTheUnsavedRemovalsOfFinishedFolders() {
        val app = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        val first = tmp.newFolder("rejected-mark-a")
        val second = tmp.newFolder("rejected-mark-b")
        val key = PortsState.deliveryKey("rejected-mark-port", null)
        PortsState.markPartial(app, first.path)
        PortsState.markPartial(app, second.path)
        val blocker = File(app.filesDir, "ports/partial.json.new")
        try {
            assertTrue(File(blocker, "busy").apply { parentFile!!.mkdirs() }.createNewFile())
            PortsState.markDelivered(app, key, first.path)
            PortsState.markDelivered(app, PortsState.deliveryKey("rejected-mark-port-2", null), second.path)
            looper.idle()
            assertThrows(Exception::class.java) { PortsState.markPartial(app, first.path) }
            PortsState.loadPartial(app, prune = true)
            looper.idle()
            assertFalse(PortsState.isPartial(first.path))
            assertFalse(PortsState.isPartial(second.path))
            assertTrue(PortsState.deliveredAny("rejected-mark-port"))
        } finally {
            blocker.deleteRecursively()
        }
        PortsState.loadPartial(app, prune = false)
        looper.idle()
        assertFalse(first.absolutePath in partialOnDisk(app))
        assertFalse(second.absolutePath in partialOnDisk(app))
    }

    @Test fun aGogDownloadIntoAnEmptyFolderIsMarkedBeforeTheInstallerTouchesIt() {
        val app = RuntimeEnvironment.getApplication()
        val item = CatalogItem(Store.GOG, "1207658924", "Some Game", null, owned = true, sizeBytes = 10)
        for (folder in listOf(File(tmp.root, "gog-missing"), tmp.newFolder("gog-empty"))) {
            var starts = 0
            var existed: Boolean? = null
            assertThrows(Exception::class.java) {
                com.droiddeck.launcher.stores.gog.GogExportJob(app, item, folder) { starts++; existed = folder.list()?.isNotEmpty() == true }
                    .run(DownloadQueue.JobHandle("gog-fresh", java.util.concurrent.atomic.AtomicBoolean()))
            }
            assertEquals(1, starts)
            assertEquals(false, existed)
        }
    }
}
