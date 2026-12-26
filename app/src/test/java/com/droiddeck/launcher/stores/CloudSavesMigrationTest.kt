package com.droiddeck.launcher.stores

import com.droiddeck.launcher.stores.epic.EpicPrefs
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class CloudSavesMigrationTest {
    private val dir = Files.createTempDirectory("cloud-migrate").toFile()
    private fun entry(bytes: ByteArray) = CloudPlan.Entry(CloudSaves.md5(bytes), null, 1000L)
    private val app get() = RuntimeEnvironment.getApplication()
    private fun stubCloud() = object : CloudTransport {
        override fun list() = emptyList<CloudFile>()
        override fun get(file: CloudFile): Pair<ByteArray, Long> = throw java.io.IOException("unused in this test")
        override fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long>) = emptyMap<String, Long>()
    }

    private fun nested(name: String, path: String, text: String): File =
        File(dir, "$name/$path").apply { parentFile?.mkdirs(); writeText(text) }

    @Test fun movesOnlyFilesTheOldBaselineOwns() {
        val a = "old save".toByteArray()
        val game = "game wrote this".toByteArray()
        nested("saves", "a.dat", String(a))
        nested("saves", "game.dat", String(game))
        val base = mapOf("saves/a.dat" to entry(a))
        val result = CloudSaves.migrateNested(dir, "saves", base)!!
        assertEquals(1, result.moved)
        assertEquals(0, result.cleaned)
        assertEquals(String(a), File(dir, "a.dat").readText())
        assertEquals(String(game), File(dir, "saves/game.dat").readText())
        assertTrue("saves/a.dat" !in result.baseline)
        assertEquals(entry(a), result.baseline["a.dat"])
    }

    @Test fun anIdenticalLeftoverIsRemovedAndItsBaselineKeyRewritten() {
        val a = "old save".toByteArray()
        File(dir, "a.dat").writeText(String(a))
        nested("saves", "a.dat", String(a))
        val result = CloudSaves.migrateNested(dir, "saves", mapOf("saves/a.dat" to entry(a)))!!
        assertEquals(0, result.moved)
        assertEquals(1, result.cleaned)
        assertFalse(File(dir, "saves").exists())
        assertEquals(entry(a), result.baseline["a.dat"])
        assertTrue("saves/a.dat" !in result.baseline)
    }

    @Test fun aDifferentDestinationKeepsTheGameFileAndTheBaseline() {
        val a = "old save".toByteArray()
        File(dir, "a.dat").writeText("newer game save")
        nested("saves", "a.dat", String(a))
        val base = mapOf("saves/a.dat" to entry(a))
        val result = CloudSaves.migrateNested(dir, "saves", base)!!
        assertEquals(0, result.moved)
        assertEquals(0, result.cleaned)
        assertEquals("newer game save", File(dir, "a.dat").readText())
        assertEquals(String(a), File(dir, "saves/a.dat").readText())
        assertEquals(base, result.baseline)
    }

    @Test fun aSymlinkedAncestorIsNotMigrated() {
        val outside = Files.createTempDirectory("cloud-outside").toFile()
        File(outside, "a.dat").writeText("outside")
        File(dir, "saves").mkdirs()
        Files.createSymbolicLink(File(dir, "saves/link").toPath(), outside.toPath())
        val result = CloudSaves.migrateNested(dir, "saves",
            mapOf("saves/link/a.dat" to entry("outside".toByteArray())))!!
        assertEquals(0, result.moved)
        assertEquals(0, result.cleaned)
        assertTrue(File(outside, "a.dat").isFile)
    }

    @Test fun aLocationNameThatCanLeaveTheFolderIsRefused() {
        nested("saves", "a.dat", "x")
        assertNull(CloudSaves.migrateNested(dir, "../saves", emptyMap()))
        assertNull(CloudSaves.migrateNested(dir, "..", emptyMap()))
        assertNull(CloudSaves.migrateNested(dir, "saves/..", emptyMap()))
    }

    private fun manifestBytes(tag: String): ByteArray =
        byteArrayOf(0x0c, 0xc0.toByte(), 0xbe.toByte(), 0x44) + tag.toByteArray()

    private fun chunkBytes(tag: String): ByteArray =
        byteArrayOf(0xa2.toByte(), 0x3a, 0xfe.toByte(), 0xb1.toByte()) + tag.toByteArray()

    private fun nestedBytes(name: String, path: String, bytes: ByteArray): File =
        File(dir, "$name/$path").apply { parentFile?.mkdirs(); writeBytes(bytes) }

    private fun epicBaselineBytes(vararg keys: Pair<String, ByteArray>): Map<String, CloudPlan.Entry> =
        keys.associate { (k, v) -> k to entry(v) }

    @Test fun anEpicManifestLayoutIsDeletedFromTheSaveFolderAndTheBaseline() {
        val gameId = "g${System.nanoTime()}"
        val m = manifestBytes("m")
        val c = chunkBytes("c")
        nestedBytes("manifests", "a.manifest", m)
        nestedBytes("ChunksV4", "ab/c0.chunk", c)
        File(dir, "slot0.sav").writeText("save")
        val base = epicBaselineBytes("manifests/a.manifest" to m, "ChunksV4/ab/c0.chunk" to c, "slot0.sav" to "save".toByteArray())
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId", CloudPlan.toJson(base)).apply()
        assertNull(CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud()))
        assertFalse(File(dir, "manifests").exists())
        assertFalse(File(dir, "ChunksV4").exists())
        assertTrue(File(dir, "slot0.sav").isFile)
        val after = CloudSaves.baseline(app, Store.EPIC, gameId)!!
        assertEquals(setOf("slot0.sav"), after.keys)
        assertEquals(entry("save".toByteArray()), after.getValue("slot0.sav"))
        assertEquals(1, EpicPrefs.get(app).getInt("cloud_epic_layout_$gameId", 0))
    }

    @Test fun aFolderThatCannotBeDeletedLeavesTheEpicMigrationForTheNextTry() {
        val gameId = "g${System.nanoTime()}"
        val m = manifestBytes("m")
        val c = chunkBytes("c")
        nestedBytes("manifests", "a.manifest", m)
        nestedBytes("ChunksV4", "ab/c0.chunk", c)
        val chunks = File(dir, "ChunksV4")
        val base = epicBaselineBytes("ChunksV4/ab/c0.chunk" to c, "keep.sav" to "k".toByteArray())
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId", CloudPlan.toJson(base)).apply()
        chunks.setWritable(false)
        Assume.assumeFalse(chunks.canWrite())
        try {
            val res = CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud())
            assertEquals("failed", res?.result)
            assertEquals("delete-failed", res?.reason)
            assertEquals(0, EpicPrefs.get(app).getInt("cloud_epic_layout_$gameId", 0))
            assertEquals(base, CloudSaves.baseline(app, Store.EPIC, gameId))
            assertTrue(chunks.isDirectory)
        } finally {
            chunks.setWritable(true)
        }
        val skipped = CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud(), claim = { false })
        assertEquals("skipped", skipped?.result)
        assertEquals("launch-moved-on", skipped?.reason)
        assertTrue(chunks.isDirectory)
        assertEquals(0, EpicPrefs.get(app).getInt("cloud_epic_layout_$gameId", 0))
        assertEquals(base, CloudSaves.baseline(app, Store.EPIC, gameId))
        assertNull(CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud()))
        assertFalse(chunks.exists())
        assertEquals(1, EpicPrefs.get(app).getInt("cloud_epic_layout_$gameId", 0))
        assertEquals(setOf("keep.sav"), CloudSaves.baseline(app, Store.EPIC, gameId)?.keys)

        val gameId2 = "g${System.nanoTime()}"
        val saves = File(dir, "Saves").apply { mkdirs() }
        val missingBase = epicBaselineBytes("Saves/slot.chunk" to chunkBytes("gone"))
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId2", CloudPlan.toJson(missingBase)).apply()
        assertNull(CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId2, dir, stubCloud()))
        assertTrue(saves.isDirectory)
        assertEquals(missingBase, CloudSaves.baseline(app, Store.EPIC, gameId2))
    }

    @Test fun epicMigrationKeepsGameFilesInTheSameDirectoryAsBookkeeping() {
        val gameId = "g${System.nanoTime()}"
        val m = manifestBytes("m")
        val fakeManifest = "not-an-egl-manifest".toByteArray()
        val trackedSave = "tracked-save".toByteArray()
        nestedBytes("manifests", "launcher.manifest", m)
        val savedInManifestDir = nestedBytes("manifests", "game-tracked.sav", trackedSave)
        val fake = nestedBytes("manifests", "fake.manifest", fakeManifest)
        val untracked = nested("manifests", "game.sav", "progress")
        val edited = nestedBytes("manifests", "edited.manifest", manifestBytes("edited"))
        val base = epicBaselineBytes(
            "manifests/launcher.manifest" to m,
            "manifests/game-tracked.sav" to trackedSave,
            "manifests/fake.manifest" to fakeManifest,
            "manifests/edited.manifest" to manifestBytes("old"),
        )
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId", CloudPlan.toJson(base)).apply()
        assertNull(CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud()))
        assertFalse(File(dir, "manifests/launcher.manifest").exists())
        assertEquals("tracked-save", savedInManifestDir.readText())
        assertEquals("not-an-egl-manifest", fake.readText())
        assertEquals("progress", untracked.readText())
        assertTrue(edited.isFile)
        val after = CloudSaves.baseline(app, Store.EPIC, gameId)!!
        assertEquals(setOf("manifests/game-tracked.sav", "manifests/fake.manifest", "manifests/edited.manifest"), after.keys)
    }

    @Test fun epicMigrationRefusedByLaunchClaimLeavesFilesAndBaselineUntouched() {
        val gameId = "g${System.nanoTime()}"
        val m = manifestBytes("m")
        val file = nestedBytes("manifests", "a.manifest", m)
        val base = epicBaselineBytes("manifests/a.manifest" to m)
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId", CloudPlan.toJson(base)).apply()
        val res = CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud(), claim = { false })
        assertEquals("skipped", res?.result)
        assertEquals("launch-moved-on", res?.reason)
        assertTrue(file.isFile)
        assertEquals(0, EpicPrefs.get(app).getInt("cloud_epic_layout_$gameId", 0))
        assertEquals(base, CloudSaves.baseline(app, Store.EPIC, gameId))
    }

    @Test fun epicMigrationReplacesCorruptBackupAndAbortsWhenSourceChangesBeforeBackup() {
        val gameId = "g${System.nanoTime()}"
        val m = manifestBytes("good-manifest")
        val good = nestedBytes("manifests", "good.manifest", m)
        val base = epicBaselineBytes("manifests/good.manifest" to m)
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId", CloudPlan.toJson(base)).apply()
        val backup = File(app.filesDir, "stores/cloud-backups/epic-$gameId/epic-migrate/manifests/good.manifest")
        backup.parentFile!!.mkdirs()
        backup.writeText("partial")
        assertNull(CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud()))
        assertFalse(good.exists())
        assertTrue(backup.readBytes().contentEquals(m))
        assertTrue(CloudSaves.baseline(app, Store.EPIC, gameId)!!.isEmpty())

        val gameId2 = "g${System.nanoTime()}"
        val changed = nestedBytes("manifests", "changed.manifest", manifestBytes("before"))
        val base2 = epicBaselineBytes("manifests/changed.manifest" to manifestBytes("before"))
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId2", CloudPlan.toJson(base2)).apply()
        val res = CloudSaves.migrateEpicManifest(
            app, Store.EPIC, gameId2, dir, stubCloud(),
            claim = { changed.writeBytes(manifestBytes("after")); true },
        )
        assertEquals("failed", res?.result)
        assertEquals("backup-failed", res?.reason)
        assertTrue(changed.isFile)
        assertEquals(base2, CloudSaves.baseline(app, Store.EPIC, gameId2))
    }

    @Test fun epicMigrationBacksUpTmpAndBaseNamesWithoutCollision() {
        val gameId = "g${System.nanoTime()}"
        val tmpChunk = chunkBytes("from-tmp")
        val baseChunk = chunkBytes("from-base")
        val tmpFile = nestedBytes("Chunks", "a.tmp", tmpChunk)
        val baseFile = nestedBytes("Chunks", "a", baseChunk)
        val base = epicBaselineBytes("Chunks/a.tmp" to tmpChunk, "Chunks/a" to baseChunk)
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId", CloudPlan.toJson(base)).apply()
        assertNull(CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, stubCloud()))
        assertFalse(tmpFile.exists())
        assertFalse(baseFile.exists())
        val backupDir = File(app.filesDir, "stores/cloud-backups/epic-$gameId/epic-migrate/Chunks")
        assertTrue(File(backupDir, "a.tmp").readBytes().contentEquals(tmpChunk))
        assertTrue(File(backupDir, "a").readBytes().contentEquals(baseChunk))
        assertTrue(CloudSaves.baseline(app, Store.EPIC, gameId)!!.isEmpty())
    }

    @Test fun downWithMigratesBeforeRethrowingManifestModeException() {
        val gameId = "g${System.nanoTime()}"
        val m = manifestBytes("manifest-mode")
        val file = nestedBytes("manifests", "a.manifest", m)
        val base = epicBaselineBytes("manifests/a.manifest" to m)
        EpicPrefs.get(app).edit().putString("cloud_baseline_$gameId", CloudPlan.toJson(base)).apply()
        val manifestCloud = object : CloudTransport {
            override fun list(): List<CloudFile> = throw com.droiddeck.launcher.stores.epic.ManifestModeException()
            override fun get(file: CloudFile): Pair<ByteArray, Long> = error("unused")
            override fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long>): Map<String, Long> = error("unused")
        }
        var migrated = false
        val caught = runCatching {
            CloudSaves.downWith(
                app, Store.EPIC, gameId, dir, manifestCloud, force = false,
                migrate = { check ->
                    migrated = true
                    CloudSaves.migrateEpicManifest(app, Store.EPIC, gameId, dir, manifestCloud, check)
                },
            )
        }.exceptionOrNull()
        assertTrue(caught is com.droiddeck.launcher.stores.epic.ManifestModeException)
        assertTrue(migrated)
        assertFalse(file.exists())
        assertEquals(1, EpicPrefs.get(app).getInt("cloud_epic_layout_$gameId", 0))
        assertTrue(CloudSaves.baseline(app, Store.EPIC, gameId)!!.isEmpty())
    }

    @Test fun epicMigrationRejectsSymlinkedBackupsAndParentDirectories() {
        val fileGameId = "g${System.nanoTime()}"
        val chunk = chunkBytes("link-file")
        val original = nestedBytes("Chunks", "a.chunk", chunk)
        val fileBase = epicBaselineBytes("Chunks/a.chunk" to chunk)
        EpicPrefs.get(app).edit().putString("cloud_baseline_$fileGameId", CloudPlan.toJson(fileBase)).apply()
        val fileBackup = File(app.filesDir, "stores/cloud-backups/epic-$fileGameId/epic-migrate/Chunks/a.chunk")
        fileBackup.parentFile!!.mkdirs()
        java.nio.file.Files.createSymbolicLink(fileBackup.toPath(), original.toPath())
        val fileRes = CloudSaves.migrateEpicManifest(app, Store.EPIC, fileGameId, dir, stubCloud())
        assertEquals("failed", fileRes?.result)
        assertEquals("backup-failed", fileRes?.reason)
        assertTrue(original.isFile)
        assertEquals(0, EpicPrefs.get(app).getInt("cloud_epic_layout_$fileGameId", 0))
        assertEquals(fileBase, CloudSaves.baseline(app, Store.EPIC, fileGameId))

        val dirGameId = "g${System.nanoTime()}"
        val dirChunk = chunkBytes("link-dir")
        val dirOriginal = nestedBytes("ChunksV4", "b.chunk", dirChunk)
        val dirBase = epicBaselineBytes("ChunksV4/b.chunk" to dirChunk)
        EpicPrefs.get(app).edit().putString("cloud_baseline_$dirGameId", CloudPlan.toJson(dirBase)).apply()
        val dirBackupRoot = File(app.filesDir, "stores/cloud-backups/epic-$dirGameId/epic-migrate")
        dirBackupRoot.mkdirs()
        java.nio.file.Files.createSymbolicLink(File(dirBackupRoot, "ChunksV4").toPath(), dirOriginal.parentFile!!.toPath())
        val dirRes = CloudSaves.migrateEpicManifest(app, Store.EPIC, dirGameId, dir, stubCloud())
        assertEquals("failed", dirRes?.result)
        assertEquals("backup-failed", dirRes?.reason)
        assertTrue(dirOriginal.isFile)
        assertEquals(0, EpicPrefs.get(app).getInt("cloud_epic_layout_$dirGameId", 0))
        assertEquals(dirBase, CloudSaves.baseline(app, Store.EPIC, dirGameId))

        val goneGameId = "g${System.nanoTime()}"
        val goneChunk = chunkBytes("gone-link")
        val copyOutside = File(app.filesDir, "outside-$goneGameId.chunk").apply { writeBytes(goneChunk) }
        val goneDir = File(dir, "Saves").apply { mkdirs() }
        val goneBase = epicBaselineBytes("Saves/slot.chunk" to goneChunk)
        EpicPrefs.get(app).edit().putString("cloud_baseline_$goneGameId", CloudPlan.toJson(goneBase)).apply()
        val goneBackup = File(app.filesDir, "stores/cloud-backups/epic-$goneGameId/epic-migrate/Saves/slot.chunk")
        goneBackup.parentFile!!.mkdirs()
        java.nio.file.Files.createSymbolicLink(goneBackup.toPath(), copyOutside.toPath())
        assertNull(CloudSaves.migrateEpicManifest(app, Store.EPIC, goneGameId, dir, stubCloud()))
        assertTrue(goneDir.isDirectory)
        assertEquals(goneBase, CloudSaves.baseline(app, Store.EPIC, goneGameId))
    }
}
