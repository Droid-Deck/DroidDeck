package com.droiddeck.launcher.stores

import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.gog.GogFiles
import com.droiddeck.launcher.stores.gog.GogInstallRecord
import com.droiddeck.launcher.stores.gog.GogMaintenance
import com.droiddeck.launcher.stores.gog.GogOperation
import com.droiddeck.launcher.stores.ubisoft.MemorySlots
import com.droiddeck.launcher.stores.ubisoft.UbisoftCloud
import com.droiddeck.launcher.stores.ubisoft.UbisoftCloudTransport
import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class CloudSavesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private class Memory : CloudTransport {
        val files = HashMap<String, Pair<ByteArray, Long>>()
        val puts = ArrayList<String>()
        var onGet: (CloudFile) -> Unit = {}
        var raceAfter = Int.MAX_VALUE
        val gone = HashSet<String>()
        override fun deleted(file: CloudFile) = file.md5 == GOG_DELETED_MD5
        override fun list() = files.map { (k, v) -> CloudFile(k, v.second, CloudSaves.md5(v.first)) } + gone.map { CloudFile(it, 5000L, GOG_DELETED_MD5) }
        override fun get(file: CloudFile) = files.getValue(file.name).also { onGet(file) }
        override fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long>): Map<String, Long> {
            val sent = LinkedHashMap<String, Long>()
            for ((k, v) in files) {
                if (sent.size >= raceAfter) throw CloudChanged(sent, files.keys.filter { it !in sent })
                puts += k; this.files[k] = v to 99_000L; sent[k] = 99_000L
            }
            return sent
        }
    }

    private fun dir() = File(app.filesDir, "saves-${System.nanoTime()}").apply { mkdirs() }
    private val id get() = "g${System.nanoTime()}"

    @Test fun aNewOwnerDoesNotSendSavesTheEarlierOwnerLeft() {
        val game = id; val dir = dir()
        val first = Memory().apply { files["slot0.sav"] = "one".toByteArray() to 1000L }
        assertEquals("ok", CloudSaves.steamDown(app, game, dir, 0, first).result)
        File(dir, "slot1.sav").writeText("one too")
        assertEquals("ok", CloudSaves.steamUp(app, game, dir, 0, first).result)
        assertEquals(listOf("slot1.sav"), first.puts)

        val second = Memory().apply { files["slot0.sav"] = "two".toByteArray() to 1000L }
        assertEquals(1, CloudSaves.steamDown(app, game, dir, 1, second).conflicts)
        assertEquals("one", File(dir, "slot0.sav").readText())
        assertEquals(null, CloudSaves.baseline(app, Store.EA, CloudSaves.steamScope(game, dir, 0)))
        CloudSaves.steamUp(app, game, dir, 1, second)
        assertEquals(emptyList<String>(), second.puts)

        File(dir, "slot1.sav").writeText("two played")
        File(dir, "slot2.sav").writeText("two new")
        CloudSaves.steamUp(app, game, dir, 1, second)
        assertEquals(listOf("slot1.sav", "slot2.sav"), second.puts.sorted())
        assertEquals("two", String(second.files.getValue("slot0.sav").first))
    }

    @Test fun anInheritedSaveStaysAConflictWhenTheCloudGetsItsOwnLater() {
        val game = id; val dir = dir(); File(dir, "slot0.sav").writeText("one")
        val cloud = Memory()
        CloudSaves.steamDown(app, game, dir, 1, cloud)
        cloud.files["slot0.sav"] = "two".toByteArray() to 1000L
        assertEquals(1, CloudSaves.steamDown(app, game, dir, 1, cloud).conflicts)
        assertEquals("one", File(dir, "slot0.sav").readText())
        CloudSaves.steamUp(app, game, dir, 1, cloud)
        assertEquals(emptyList<String>(), cloud.puts)
    }

    @Test fun savesTheCloudMarksDeletedAreNotDownloaded() {
        val dir = dir()
        val cloud = Memory().apply {
            files["save1.ess"] = "kept".toByteArray() to 1000L
            gone += listOf("save2.ess", "save3.ess", "save3.skse")
        }
        val r = CloudSaves.downWith(app, Store.GOG, id, dir, cloud, force = true)
        assertEquals("ok", r.result); assertEquals(1, r.files)
        assertEquals(listOf("save1.ess"), dir.list()!!.sorted())
    }

    @Test fun aLocalSaveTheCloudMarksDeletedIsLeftAlone() {
        val dir = dir(); File(dir, "save2.ess").writeText("mine")
        val cloud = Memory().apply { files["save1.ess"] = "kept".toByteArray() to 1000L; gone += "save2.ess" }
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, id, dir, cloud, force = false).result)
        assertEquals("mine", File(dir, "save2.ess").readText())
        assertEquals("kept", File(dir, "save1.ess").readText())
    }

    @Test fun anUnchangedSaveDeletedInTheCloudIsNotSentBackButANewerOneIs() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["save1.ess"] = "a".toByteArray() to 1000L; files["save2.ess"] = "b".toByteArray() to 1000L }
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false).result)
        cloud.files.remove("save2.ess"); cloud.gone += "save2.ess"
        val idle = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("up-to-date", idle.reason)
        assertTrue(cloud.puts.isEmpty())
        File(dir, "save2.ess").writeText("b played again")
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals(listOf("save2.ess"), cloud.puts)
        assertEquals("b played again", String(cloud.files.getValue("save2.ess").first))
        assertEquals(1, r.files)
    }

    @Test fun anUploadBeforeAnyDownloadIsRefused() {
        val dir = dir(); File(dir, "slot0.sav").writeText("fresh profile")
        val cloud = Memory().apply { files["slot0.sav"] = "real save".toByteArray() to 1000L }
        val r = CloudSaves.upWith(app, Store.GOG, id, dir, cloud, force = false)
        assertEquals("skipped", r.result); assertEquals("no-baseline", r.reason)
        assertArrayEquals("real save".toByteArray(), cloud.files.getValue("slot0.sav").first)
    }

    @Test fun afterADownloadALocalChangeGoesUpAndTheCloudCopyIsKeptFirst() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false).result)
        assertEquals("v1", File(dir, "slot0.sav").readText())
        File(dir, "slot0.sav").writeText("v2 played")
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals(1, r.files)
        assertEquals("v2 played", String(cloud.files.getValue("slot0.sav").first))
        val kept = File(app.filesDir, "stores/cloud-backups/gog-$game").listFiles { f -> f.name.startsWith("cloud-") }!!.single()
        assertEquals("v1", File(kept, "slot0.sav").readText())
    }

    @Test fun aFolderAliasNeverHidesTheRealSaveFromARestore() {
        val game = id; val dir = dir()
        File(dir, "SaveData").mkdirs(); File(dir, "SaveData/slot.sav").writeText("local")
        val link = runCatching { java.nio.file.Files.createSymbolicLink(File(dir, "Cache").toPath(), File(dir, "SaveData").toPath()) }
        org.junit.Assume.assumeTrue(link.isSuccess)
        val memory = Memory().apply { files["SaveData/slot.sav"] = "cloud".toByteArray() to 1000L }
        val cloud = object : CloudTransport by memory {
            override fun wants(name: String) = name.startsWith("SaveData/")
        }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = true)
        assertEquals("cloud", File(dir, "SaveData/slot.sav").readText())
        val kept = File(app.filesDir, "stores/cloud-backups/gog-$game").listFiles { f -> f.name.startsWith("local-") }!!.single()
        assertEquals("local", File(kept, "SaveData/slot.sav").readText())
    }

    @Test fun aSaveReachedOnlyThroughAFolderAliasStillGoesUp() {
        val game = id; val dir = dir()
        File(dir, "Actual").mkdirs(); File(dir, "Actual/slot.sav").writeText("played")
        val link = runCatching { java.nio.file.Files.createSymbolicLink(File(dir, "SaveData").toPath(), File(dir, "Actual").toPath()) }
        org.junit.Assume.assumeTrue(link.isSuccess)
        java.nio.file.Files.createSymbolicLink(File(dir, "Actual/loop").toPath(), dir.toPath())
        val memory = Memory()
        val cloud = object : CloudTransport by memory {
            override fun wants(name: String) = name.startsWith("SaveData/")
        }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("uploaded", r.reason)
        assertEquals(listOf("SaveData/slot.sav"), memory.puts)
        assertEquals("played", String(memory.files.getValue("SaveData/slot.sav").first))
    }

    @Test fun onlySelectedSavesCanCollideByCase() {
        val names = listOf("Logs/A.txt", "Logs/a.txt", "SaveGame/1")
        assertFalse(CloudSaves.caseCollision(names) { !it.startsWith("Logs/") })
        assertTrue(CloudSaves.caseCollision(names) { true })
        assertTrue(CloudSaves.caseCollision(listOf("SaveGame/1", "savegame/1")) { it.lowercase().startsWith("savegame/") })
    }

    @Test fun aSavedConflictWhoseSidesNowMatchIsCleared() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        cloud.files["slot0.sav"] = "v2".toByteArray() to 50_000L
        File(dir, "slot0.sav").writeText("v2")
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.sav").apply()
        assertEquals("up-to-date", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false).reason)
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.sav").apply()
        CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
    }

    @Test fun aDownloadTheLaunchStoppedWaitingForWritesNothing() {
        val game = id; val dir = dir()
        File(dir, "slot0.sav").writeText("local")
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        val r = CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = true, claim = { false })
        assertEquals("skipped", r.result); assertEquals("launch-moved-on", r.reason)
        assertEquals("local", File(dir, "slot0.sav").readText())
        assertFalse(File(app.filesDir, "stores/cloud-backups/gog-$game").exists())
        var claimed = 0
        assertEquals("ok", CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = true, claim = { claimed++; true }).result)
        assertEquals(1, claimed); assertEquals("v1", File(dir, "slot0.sav").readText())
    }

    @Test fun aFileChangedOnBothSidesIsLeftForTheUser() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        File(dir, "slot0.sav").writeText("local v2")
        cloud.files["slot0.sav"] = "cloud v2".toByteArray() to 50_000L
        val up = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals(1, up.conflicts)
        assertEquals("cloud v2", String(cloud.files.getValue("slot0.sav").first))
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.GOG, game))
        CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = true)
        assertEquals("local v2", String(cloud.files.getValue("slot0.sav").first))
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
    }

    @Test fun aSlotTheGameRewritesDuringADownloadIsKeptAndNamedAsAConflict() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        cloud.files["slot0.sav"] = "cloud v2".toByteArray() to 50_000L
        cloud.onGet = { File(dir, "slot0.sav").writeText("game wrote") }
        val r = CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("partial", r.result); assertEquals("changed-locally", r.reason); assertEquals(1, r.conflicts)
        assertTrue(r.detail.contains("slot0.sav"))
        assertEquals("game wrote", File(dir, "slot0.sav").readText())
        assertEquals(listOf("slot0.sav"), CloudSaves.conflicts(app, Store.GOG, game))
    }

    @Test fun aCloudNameOutsideTheSaveFolderIsBlockedNotAConflict() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["../escape.sav"] = "x".toByteArray() to 1000L }
        val r = CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("partial", r.result); assertEquals("blocked-path", r.reason); assertEquals(0, r.conflicts)
        assertTrue(r.detail.contains("../escape.sav"))
        assertFalse(File(dir.parentFile, "escape.sav").exists())
        assertTrue(CloudSaves.conflicts(app, Store.GOG, game).isEmpty())
    }

    @Test fun anUploadStoppedByANewerCloudWriteKeepsTheRestAsConflicts() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["a.sav"] = "a1".toByteArray() to 1000L; files["b.sav"] = "b1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        File(dir, "a.sav").writeText("a2"); File(dir, "b.sav").writeText("b2")
        cloud.raceAfter = 1
        val r = CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = false)
        assertEquals("partial", r.result); assertEquals("changed-in-cloud", r.reason); assertEquals(1, r.files)
        val unsent = listOf("a.sav", "b.sav").single { it !in cloud.puts }
        assertEquals(listOf(unsent), CloudSaves.conflicts(app, Store.GOG, game))
    }

    @Test fun aForcedUploadKeepsConflictsForSlotsItDidNotSend() {
        val game = id; val dir = dir()
        val cloud = Memory().apply { files["slot0.sav"] = "v1".toByteArray() to 1000L; files["slot1.sav"] = "w1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.GOG, game, dir, cloud, force = false)
        File(dir, "slot0.sav").writeText("local v2"); File(dir, "slot1.sav").delete()
        cloud.files["slot0.sav"] = "cloud v2".toByteArray() to 50_000L
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.sav\nslot1.sav").apply()
        CloudSaves.upWith(app, Store.GOG, game, dir, cloud, force = true)
        assertEquals("local v2", String(cloud.files.getValue("slot0.sav").first))
        assertEquals(listOf("slot1.sav"), CloudSaves.conflicts(app, Store.GOG, game))
    }

    private fun ubisoftDir(user: String, root: File = File(app.filesDir, "ubi-${System.nanoTime()}")) = File(root, "$user/77").apply { mkdirs() }

    @Test fun aSlotBothSidesSavedAlikeIsNotAConflictWhenTheCloudNamesOnlyAVersion() {
        val game = id; val dir = ubisoftDir("u1")
        val slots = MemorySlots().apply { store("1", MemorySlots.save("a1")) }
        assertEquals("ok", CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false).result)
        File(dir, "1.save").writeBytes(MemorySlots.save("a2"))
        slots.store("1", MemorySlots.save("a2"))
        val down = CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals(0, down.conflicts)
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game, dir).isEmpty())
        val up = CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals("up-to-date", up.reason); assertEquals(0, up.conflicts)
        File(dir, "1.save").writeBytes(MemorySlots.save("a3 local"))
        slots.store("1", MemorySlots.save("a3 cloud"))
        assertEquals(1, CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false).conflicts)
    }

    @Test fun aNewUbisoftSaveWithAnEmptyIdentifierIsStampedAndUploaded() {
        val game = id; val dir = ubisoftDir("u1")
        val slots = MemorySlots().apply { store("1", MemorySlots.save("a1")) }
        CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        File(dir, "2.save").writeBytes("UBISAVE0".toByteArray() + ByteArray(32) + "fresh slot".toByteArray())
        File(dir, "3.save").writeBytes("UBISAVE0".toByteArray() + "not-an-identifier-but-not-empty!".toByteArray())
        val up = CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals("uploaded", up.reason)
        val stamped = UbisoftCloud.mark(File(dir, "2.save").readBytes())
        assertTrue(stamped != null)
        assertEquals("fresh slot", String(File(dir, "2.save").readBytes().copyOfRange(40, 50)))
        assertEquals(stamped, UbisoftCloud.mark(slots.data.getValue("2")))
        assertFalse("3" in slots.data)
        assertEquals("not-an-identifier-but-not-empty!", String(File(dir, "3.save").readBytes().copyOfRange(8, 40)))
    }

    @Test fun aSlotCommittedBeforeALaterOneFailsReachesTheBaseline() {
        val game = id; val dir = ubisoftDir("u1")
        val slots = MemorySlots().apply { store("1", MemorySlots.save("a1")); store("2", MemorySlots.save("b1")) }
        CloudSaves.downWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        File(dir, "1.save").writeBytes(MemorySlots.save("a2")); File(dir, "2.save").writeBytes(MemorySlots.save("b2"))
        slots.uploadsLeft = 1
        assertTrue(runCatching { CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false) }
            .exceptionOrNull() is java.io.IOException)
        val base = CloudSaves.baseline(app, Store.UBISOFT, CloudSaves.scope(Store.UBISOFT, game, dir))!!
        val sent = listOf("1", "2").single { slots.data.getValue(it).contentEquals(MemorySlots.save(if (it == "1") "a2" else "b2")) }
        val kept = if (sent == "1") "2" else "1"
        assertEquals(CloudSaves.md5(File(dir, "$sent.save")), base.getValue("$sent.save").localMd5)
        assertEquals(CloudSaves.md5(MemorySlots.save(if (kept == "1") "a1" else "b1")), base.getValue("$kept.save").localMd5)
        slots.uploadsLeft = Int.MAX_VALUE
        val r = CloudSaves.upWith(app, Store.UBISOFT, game, dir, UbisoftCloudTransport(slots, "u1"), force = false)
        assertEquals("ok", r.result); assertEquals(1, r.files); assertEquals(0, r.conflicts)
    }

    @Test fun ubisoftConflictsBelongToTheAccountAndProductThatHadThem() {
        val game = id; val root = File(app.filesDir, "ubi-${System.nanoTime()}")
        val a = ubisoftDir("uA", root); val b = ubisoftDir("uB", root)
        val cloudB = Memory().apply { files["slot0.save"] = "b1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.UBISOFT, game, b, cloudB, force = false)
        File(b, "slot0.save").writeText("b local")
        val cloudA = Memory().apply { files["slot0.save"] = "a1".toByteArray() to 1000L }
        CloudSaves.downWith(app, Store.UBISOFT, game, a, cloudA, force = false)
        File(a, "slot0.save").writeText("a local")
        cloudA.files["slot0.save"] = "a2".toByteArray() to 50_000L
        assertEquals(1, CloudSaves.downWith(app, Store.UBISOFT, game, a, cloudA, force = false).conflicts)
        assertEquals(listOf("slot0.save"), CloudSaves.conflicts(app, Store.UBISOFT, game, a))
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game, b).isEmpty())
        CloudSaves.downWith(app, Store.UBISOFT, game, b, cloudB, force = true)
        assertEquals("b local", File(b, "slot0.save").readText())
        com.droiddeck.launcher.stores.epic.EpicPrefs.get(app).edit().putString("cloud_conflicts_$game", "slot0.save").apply()
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game, ubisoftDir("uC", root)).isEmpty())
        assertTrue(CloudSaves.conflicts(app, Store.UBISOFT, game).isEmpty())
    }

    @Test fun aUbisoftGameAddedFromAnotherFolderIsFoundForCloudSaves() {
        val game = id
        val folder = File(app.filesDir, "Elsewhere/Anno-$game").apply { mkdirs() }
        File(folder, "Anno.exe").writeText("MZ")
        StoreGameSidecar(Store.UBISOFT, game, "Anno", "Anno.exe", extra = mapOf("productId" to "77")).write(folder)
        com.droiddeck.launcher.session.SessionPrefs.followStoreGame(app, "ubisoft:$game", folder.path) { true }
        assertEquals("not-signed-in", CloudSaves.status(app, Store.UBISOFT, game).reason)
    }

    @Test fun aDirtyMarkStaysUntilAnUploadGoesThroughOrIsSkippedForGood() {
        val gameId = "1207664643"
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "ELDERBORN-mark").apply { mkdirs() }
        File(folder, "ELDERBORN.exe").writeText("MZ")
        StoreGameSidecar(Store.GOG, gameId, "ELDERBORN", "ELDERBORN.exe").write(folder)
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit().putString("cloud_template_$gameId", "<?SAVED_GAMES?>/ELDERBORN").apply()
        CloudSaves.markDirty(app, Store.GOG, gameId)
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        val first = CloudSaves.uploadDirty(app, Store.GOG, gameId, "session-end")!!
        assertEquals("no-prefix", first.reason)
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        CloudSaves.uploadAllDirty(app, "recovery", running = true)
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        com.droiddeck.launcher.stores.gog.GogPrefs.get(app).edit()
            .putString("cloud_template_$gameId", "none")
            .putLong("cloud_template_at_$gameId", System.currentTimeMillis())
            .apply()
        assertEquals("no-cloud-saves", CloudSaves.uploadDirty(app, Store.GOG, gameId, "exit")!!.reason)
        assertTrue(CloudSaves.dirty(app).none { it.second == gameId })
        assertEquals(null, CloudSaves.uploadDirty(app, Store.GOG, gameId, "session-end"))
    }

    @Test fun aPendingUploadFollowsItsBuildThroughAnInterruptedSwitch() {
        val gameId = "1207664644"
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "Switched").apply { mkdirs() }
        val sidecar = StoreGameSidecar(Store.GOG, gameId, "Switched", "game.exe")
        fun pending() = CloudSaves.dirty(app).contains(Store.GOG to gameId)
        CloudSaves.markDirty(app, Store.GOG, gameId)
        sidecar.copy(state = StoreGameSidecar.STATE_UPDATING).write(folder)
        assertEquals("not-installed", CloudSaves.uploadDirty(app, Store.GOG, gameId, "session-end")!!.reason)
        assertTrue(pending())
        CloudSaves.beforeBuildSwitch(app, Store.GOG, gameId, "windows")
        assertFalse(pending())
        CloudSaves.afterBuildSwitch(app, Store.GOG, gameId, "osx")
        assertFalse(pending())
        CloudSaves.afterBuildSwitch(app, Store.GOG, gameId, "windows")
        assertTrue(pending())
        folder.deleteRecursively()
        CloudSaves.uploadDirty(app, Store.GOG, gameId, "session-end")
        assertFalse(pending())
    }

    @Test fun aRecordThatFinishesUpdatingDuringTheSyncKeepsItsPendingUpload() {
        val gameId = "1207664645"
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "Finishing").apply { mkdirs() }
        val sidecar = StoreGameSidecar(Store.GOG, gameId, "Finishing", "game.exe")
        sidecar.copy(state = StoreGameSidecar.STATE_UPDATING).write(folder)
        CloudSaves.markDirty(app, Store.GOG, gameId)
        val before = org.robolectric.shadows.ShadowLog.stream
        org.robolectric.shadows.ShadowLog.stream = object : java.io.PrintStream(java.io.ByteArrayOutputStream()) {
            override fun println(x: String?) { if (x.orEmpty().contains("not-installed")) sidecar.write(folder) }
        }
        try {
            assertEquals("not-installed", CloudSaves.uploadDirty(app, Store.GOG, gameId, "session-end")!!.reason)
        } finally {
            org.robolectric.shadows.ShadowLog.stream = before
        }
        assertEquals(StoreGameSidecar.STATE_INSTALLED, StoreGameSidecar.read(folder)!!.state)
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        folder.deleteRecursively()
    }

    @Test fun aWindowsSyncGoesByTheOneRecordItReadFirst() {
        val gameId = "1207664646"
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "Swapped").apply { mkdirs() }
        val windows = StoreGameSidecar(Store.GOG, gameId, "Swapped", "game.exe")
        windows.write(folder)
        val prefs = com.droiddeck.launcher.stores.gog.GogPrefs.get(app)
        // The two builds differ in what is cached for them, so the outcome shows which record was used.
        prefs.edit().putString("cloud_template_$gameId", "<?SAVED_GAMES?>/Swapped")
            .putString("cloud_template_$gameId@mac", "none").putLong("cloud_template_at_$gameId@mac", System.currentTimeMillis()).apply()
        // The macOS build takes the folder right after the sync has read the Windows record.
        var lookups = 0
        var perLookup = Int.MAX_VALUE
        val context = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getFilesDir(): File {
                if (lookups++ == perLookup) windows.copy(extra = mapOf(StoreGameSidecar.PLATFORM to StoreGameSidecar.MAC)).write(folder)
                return super.getFilesDir()
            }
        }
        StoreInstallRoot.gameFolders(context)
        perLookup = lookups
        lookups = 0
        val result = CloudSaves.upload(context, Store.GOG, gameId)
        assertTrue(StoreGameSidecar.read(folder)!!.isMac)
        assertEquals("no-prefix", result.reason)
        assertEquals(0, prefs.getInt("cloud_layout_$gameId", 0))
        folder.deleteRecursively()
    }

    @Test fun aPublishedSwitchHandsItsSavesOverWithoutAskingGog() {
        val gameId = "1207664647"
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "Published").apply { mkdirs() }
        val before = com.droiddeck.launcher.stores.gog.GogInstallRecord(gameId, "depot", build = "1")
        val target = com.droiddeck.launcher.stores.gog.GogInstallRecord(gameId, "depot", build = "2", os = "osx")
        target.write(folder)
        val sidecar = StoreGameSidecar(Store.GOG, gameId, "Published", "game.exe", extra = mapOf(StoreGameSidecar.PLATFORM to StoreGameSidecar.MAC))
        sidecar.write(folder)
        val journal = com.droiddeck.launcher.stores.gog.GogFiles.journal(folder)
        com.droiddeck.launcher.stores.gog.GogFiles.write(journal, org.json.JSONObject().put("schema", 1).put("folder", folder.canonicalPath)
            .put("operation", "SWITCH").put("before", before.json()).put("target", target.json())
            .put("sidecar", sidecar.copy(extra = emptyMap()).toJson()).put("phase", "applying"))
        CloudSaves.markDirty(app, Store.GOG, gameId)
        CloudSaves.beforeBuildSwitch(app, Store.GOG, gameId, "osx")
        // No GOG account here: asking it for any build would fail.
        com.droiddeck.launcher.stores.gog.GogMaintenance.restore(app, com.droiddeck.launcher.stores.CatalogItem(Store.GOG, gameId, "Published", "",
            extra = mapOf(com.droiddeck.launcher.stores.gog.GogMaintenance.FOLDER to folder.canonicalPath)))
        val end = System.currentTimeMillis() + 20_000
        while (journal.exists() && System.currentTimeMillis() < end) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertFalse(journal.exists())
        assertTrue(CloudSaves.dirty(app).contains(Store.GOG to gameId))
        assertEquals("2", com.droiddeck.launcher.stores.gog.GogInstallRecord.read(folder)!!.build)
        folder.deleteRecursively()
    }

    private fun settle(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!done() && System.currentTimeMillis() < end) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue(done())
    }

    /** A switch of [gameId] from Windows to macOS as the queue gets it, with a program of the old build on disk. */
    private fun switching(gameId: String, published: Boolean): Pair<File, CatalogItem> {
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "Switch-$gameId").apply { mkdirs() }
        val program = org.json.JSONObject().put("path", "game.exe").put("size", 2).put("md5", CloudSaves.md5("MZ".toByteArray()))
        File(folder, "game.exe").writeText("MZ")
        val before = GogInstallRecord(gameId, "depot", build = "1", files = org.json.JSONArray().put(program))
        val target = GogInstallRecord(gameId, "depot", build = "2", os = "osx")
        val mac = StoreGameSidecar(Store.GOG, gameId, "Switch", "game.exe", extra = mapOf(StoreGameSidecar.PLATFORM to StoreGameSidecar.MAC))
        val sidecar = if (published) mac else mac.copy(extra = emptyMap())
        sidecar.write(folder)
        (if (published) target else before).write(folder)
        GogFiles.write(GogFiles.journal(folder), org.json.JSONObject().put("schema", 1).put("folder", folder.canonicalPath)
            .put("operation", "SWITCH").put("before", before.json()).put("target", target.json())
            .put("sidecar", sidecar.copy(extra = emptyMap()).toJson()).put("phase", "download"))
        return folder to CatalogItem(Store.GOG, gameId, "Switch", "", extra = mapOf(GogMaintenance.FOLDER to folder.canonicalPath))
    }

    /** The app with a disk that takes no more marks. */
    private fun unwritableMarks() = object : android.content.ContextWrapper(app) {
        override fun getApplicationContext() = this
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val real = super.getSharedPreferences(name, mode)
            if (name != "stores.cloud") return real
            return object : android.content.SharedPreferences by real {
                override fun edit(): android.content.SharedPreferences.Editor = real.edit().let { editor ->
                    object : android.content.SharedPreferences.Editor by editor {
                        override fun commit() = false
                        override fun apply() {}
                    }
                }
            }
        }
    }

    @Test fun aSwitchKeepsItsJournalUntilSteamConfirmsTheShortcut() {
        val (folder, item) = switching("1207664648", published = true)
        val journal = GogFiles.journal(folder)
        val move = GogMaintenance.moveShortcut
        try {
            var asked = false
            GogMaintenance.moveShortcut = { _, _, _ -> asked = true; false }
            GogMaintenance.restore(app, item)
            settle { asked && !DownloadQueue.isActive("gog:1207664648") }
            assertTrue(journal.exists())
            GogMaintenance.moveShortcut = { _, _, _ -> true }
            GogMaintenance.restore(app, item)
            settle { !journal.exists() }
            assertFalse(journal.exists())
        } finally {
            GogMaintenance.moveShortcut = move
            folder.deleteRecursively()
        }
    }

    @Test fun aSwitchWhoseSavesCannotBeMovedOnDiskStopsWithItsJournal() {
        val (folder, item) = switching("1207664649", published = true)
        assertFalse(CloudSaves.afterBuildSwitch(unwritableMarks(), Store.GOG, item.id, "osx"))
        GogMaintenance.restore(unwritableMarks(), item)
        settle { !DownloadQueue.isActive("gog:1207664649") }
        assertTrue(GogFiles.journal(folder).exists())
        folder.deleteRecursively()
    }

    @Test fun nothingOfTheOldBuildIsRemovedWhenTheSavesCannotBeSetAsideOrTheNewOneCannotFit() {
        for ((gameId, context, size) in listOf(Triple("1207664650", unwritableMarks(), 1L), Triple("1207664651", app, 1L shl 60))) {
            val (folder, _) = switching(gameId, published = false)
            val journal = GogFiles.read(GogFiles.journal(folder))!!
            val target = GogInstallRecord.parse(journal.getJSONObject("target"))
                .copy(files = org.json.JSONArray().put(org.json.JSONObject().put("path", "Game").put("size", size)))
            val game = InstalledStoreGame(StoreGameSidecar.read(folder)!!, folder)
            GogMaintenance.enqueue(context, game, GogMaintenance.Proposal(folder.canonicalFile,
                GogInstallRecord.parse(journal.getJSONObject("before")), target, GogOperation.SWITCH, 0L, 0L, removeFirst = true))
            settle { !DownloadQueue.isActive("gog:$gameId") }
            assertTrue(File(folder, "game.exe").isFile)
            assertTrue(GogFiles.journal(folder).exists())
            folder.deleteRecursively()
        }
    }

    @Test fun aNegativeCloudTemplateIsRetriedAfterADay() {
        val now = 1_000_000L
        assertTrue(CloudSaves.noneTemplateIsCurrent(now, now + 60_000L))
        assertFalse(CloudSaves.noneTemplateIsCurrent(now, now + CloudSaves.TEMPLATE_NONE_TTL_MS))
        assertFalse(CloudSaves.noneTemplateIsCurrent(0L, now))
    }

    @Test fun aFirstLaunchWithoutAPrefixIsDeferredNotBlocked() {
        val deferred = ArrayList<Runnable>()
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "ELDERBORN").apply { mkdirs() }
        File(folder, "ELDERBORN.exe").writeText("MZ")
        StoreGameSidecar(Store.GOG, "1207664643", "ELDERBORN", "ELDERBORN.exe").write(folder)
        assertEquals("deferred", CloudSaves.downloadOrDefer(app, Store.GOG, "1207664643", Executor { deferred += it }).result)
        assertEquals(1, deferred.size)
        // The macOS build took its place meanwhile: the download asked for by the Windows launch must not reach it.
        StoreGameSidecar(Store.GOG, "1207664643", "ELDERBORN", "ELDERBORN.app/Contents/MacOS/ELDERBORN",
            extra = mapOf(StoreGameSidecar.PLATFORM to StoreGameSidecar.MAC)).write(folder)
        val started = System.currentTimeMillis()
        deferred.single().run()
        assertTrue(System.currentTimeMillis() - started < 30_000)
    }
}
