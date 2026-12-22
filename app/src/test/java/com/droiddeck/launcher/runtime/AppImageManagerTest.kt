package com.droiddeck.launcher.runtime

import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.session.SessionState
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AppImageManagerTest {
    private lateinit var dir: File

    @Before fun setUp() {
        dir = Files.createTempDirectory("appimage").toFile()
        FileLock.take = ::hold
    }

    @After fun tearDown() { dir.deleteRecursively() }

    /** The lock the guest's scripts take, held by another program for the test: the app's own needs its native library. */
    private fun hold(file: File, shared: Boolean = false): java.io.Closeable? {
        val holder = ProcessBuilder("flock", if (shared) "-sn" else "-xn", file.path, "-c", "echo held; read x").start()
        if (holder.inputStream.bufferedReader().readLine() != "held") return null
        return java.io.Closeable { holder.outputStream.close(); holder.waitFor() }
    }

    private fun hold(file: File) = hold(file, false)

    private fun link(dir: File) = Files.readSymbolicLink(File(dir, "app").toPath()).toString()

    private fun versions(dir: File) = dir.list()!!.filter { it.startsWith("app-") }

    /** An import as the app keeps it, in the runtime of [context]. */
    private fun imported(context: android.content.Context, id: String, text: String = "old"): File {
        val dir = File(LinuxRuntime.rootDir(context), "opt/appimages/user/$id")
        File(dir, "app-1").mkdirs()
        File(dir, "app-1/AppRun").writeText(text)
        Files.createSymbolicLink(File(dir, "app").toPath(), java.nio.file.Paths.get("app-1"))
        File(dir, "image.AppImage").writeText(text)
        File(dir, "app-1/.droiddeck-image").writeText(AppImageManager.guestState(File(dir, "image.AppImage"))!!)
        File(dir, "name").writeText(id)
        File(dir, ".instance").writeText("instance-$id")
        return dir
    }

    private fun inRuntime(test: (android.content.Context) -> Unit) {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        try { test(context) } finally { LinuxRuntime.rootDir(context).deleteRecursively() }
    }

    private fun duringASession(test: () -> Unit) {
        SessionState.running = true
        try { test() } finally { SessionState.running = false }
    }

    private fun image(machine: Int, type: Int = 2, magic: Boolean = true): File {
        val b = ByteArray(64)
        b[0] = 0x7f; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        if (magic) { b[8] = 'A'.code.toByte(); b[9] = 'I'.code.toByte(); b[10] = type.toByte() }
        b[18] = (machine and 0xff).toByte(); b[19] = (machine shr 8).toByte()
        return File(dir, "x.AppImage").apply { writeBytes(b) }
    }

    @Test fun theImageStateIsWhatTheGuestRecords() {
        val file = File(dir, "image.AppImage").apply { writeBytes(ByteArray(1234)) }
        Files.setLastModifiedTime(file.toPath(), java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-03-04T05:06:07.123456789Z")))
        val stat = ProcessBuilder("stat", "-Lc", "%s %y %i", "--", file.path).apply { environment()["TZ"] = "UTC0" }.start()
        val printed = stat.inputStream.bufferedReader().readText().trim()
        assertEquals(0, stat.waitFor())
        assertEquals(printed, AppImageManager.guestState(1234, java.time.Instant.parse("2026-03-04T05:06:07Z").epochSecond, 123456789,
            Files.getAttribute(file.toPath(), "unix:ino") as Long))
    }

    @Test fun theImageStateDoesNotFollowTheLanguage() {
        val default = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            assertEquals("1234 2026-03-04 05:06:07.000456789 +0000 42", AppImageManager.guestState(1234, 1772600767, 456789, 42))
        } finally {
            java.util.Locale.setDefault(default)
        }
    }

    @Test fun imageStatesAreComparedAsFarAsBothGo() {
        val guest = "1234 2026-03-04 05:06:07.123456789 +0000 42"
        assertTrue(AppImageManager.sameState(guest, guest))
        assertTrue(!AppImageManager.sameState(guest, "1234 2026-03-04 05:06:07.123456000 +0000 42"))
        assertTrue(AppImageManager.sameState(guest, AppImageManager.guestState(1234, 1772600767, null, 42)))
        assertTrue(!AppImageManager.sameState(guest, AppImageManager.guestState(1234, 1772600767, null, 43)))
        assertTrue(!AppImageManager.sameState(guest, AppImageManager.guestState(1234, 1772600768, null, 42)))
        assertTrue(!AppImageManager.sameState(null, null))
    }

    @Test fun anUnpackedImageTakesThePlaceOfTheOneBefore() {
        val work = File(dir, ".import-1")
        File(dir, "app").mkdirs()
        File(dir, "app/old").createNewFile()
        File(work, "app").mkdirs()
        File(work, "app/new").createNewFile()
        File(work, "image.AppImage").writeText("new")
        File(work, "app/.droiddeck-image").writeText("state")
        assertTrue(AppImageManager.putInPlace(work, dir))
        assertEquals(listOf(".droiddeck-image", "new"), File(dir, "app").list()!!.sorted())
        assertEquals("new", File(dir, "image.AppImage").readText())
        assertEquals("state", File(dir, "app/.droiddeck-image").readText())
        assertNull(AppImageManager.replacedImage(dir))
    }

    @Test fun anImageThatCannotBePutInPlaceLeavesTheOneBefore() {
        val work = File(dir, ".import-1")
        File(dir, "app").mkdirs()
        File(dir, "app/old").createNewFile()
        File(dir, "image.AppImage").writeText("old")
        File(work, "app").mkdirs()
        assertTrue(!AppImageManager.putInPlace(work, dir))
        assertEquals(listOf("old"), File(dir, "app").list()!!.toList())
        assertEquals("old", File(dir, "image.AppImage").readText())
    }

    @Test fun anUpdateThatDoesNotBecomeTheCurrentAppIsNotDone() {
        val work = File(dir, ".import-1")
        File(dir, "app-1").mkdirs()
        Files.createSymbolicLink(File(dir, "app").toPath(), java.nio.file.Paths.get("app-1"))
        File(dir, "image.AppImage").writeText("old")
        File(work, "app/new").mkdirs()
        File(work, "image.AppImage").writeText("new")
        // a folder in the new link's place: it cannot be made
        val blocked = File(dir, ".app.new/x").apply { mkdirs() }
        assertTrue(!AppImageManager.putInPlace(work, dir))
        assertEquals("app-1", File(dir, "app").canonicalFile.name)
        assertTrue(File(dir, ".pending").exists())
        blocked.parentFile!!.deleteRecursively()
        AppImageManager.settle(dir)
        assertEquals(listOf("new"), File(dir, "app").list()!!.toList())
        assertTrue(!File(dir, ".pending").exists())
    }

    @Test fun anUpdateStoppedAnywhereIsTheOldReleaseOrTheNewOne() {
        for (moves in 0..3) {
            val dir = File(dir, "stopped$moves")
            val work = File(dir, ".import-1")
            File(dir, "app-1").mkdirs()
            File(dir, "app-1/old").createNewFile()
            Files.createSymbolicLink(File(dir, "app").toPath(), java.nio.file.Paths.get("app-1"))
            File(dir, "image.AppImage").writeText("old")
            File(dir, "version").writeText("1")
            File(dir, "app-2").mkdirs()
            File(dir, "app-2/new").createNewFile()
            work.mkdirs()
            val image = File(work, "image.AppImage").apply { writeText("new image") }
            File(dir, ".pending").writeText(JSONObject().put("image", "${image.length()} ${image.lastModified()}")
                .put("work", work.name).put("version", "app-2").put("meta", JSONObject(mapOf("version" to "2"))).toString())
            if (moves > 0) assertTrue(image.renameTo(File(dir, "image.AppImage")))
            if (moves > 1) Files.createSymbolicLink(File(dir, ".app.new").toPath(), java.nio.file.Paths.get("app-2"))
            if (moves > 2) assertTrue(File(dir, ".app.new").renameTo(File(dir, "app")))
            AppImageManager.settle(dir)
            val updated = moves > 0
            assertEquals("$moves", if (updated) "2" else "1", File(dir, "version").readText())
            assertEquals("$moves", if (updated) "new image" else "old", File(dir, "image.AppImage").readText())
            assertEquals("$moves", listOf(if (updated) "new" else "old"), File(dir, "app").list()!!.toList())
            assertTrue("$moves", !work.exists() && !File(dir, ".pending").exists())
            if (updated) assertNull("$moves", AppImageManager.replacedImage(dir))
        }
    }

    private fun staged(image: Boolean = true): File {
        val work = File(dir, ".import-1")
        work.mkdirs()
        File(dir, "app-new").mkdirs()
        File(dir, "app-new/new").createNewFile()
        val file = File(work, "image.AppImage").apply { writeText("new image") }
        File(dir, ".pending").writeText(JSONObject().put("image", "${file.length()} ${file.lastModified()}")
            .put("work", work.name).put("version", "app-new").put("meta", JSONObject(mapOf("version" to "2"))).toString())
        if (!image) assertTrue(file.delete())
        return work
    }

    @Test fun aFirstImportStoppedBeforeItsImageIsCompleted() {
        val work = staged()
        AppImageManager.settle(dir)
        assertEquals("new image", File(dir, "image.AppImage").readText())
        assertEquals(listOf("new"), File(dir, "app").list()!!.toList())
        assertEquals("2", File(dir, "version").readText())
        assertTrue(!work.exists() && !File(dir, ".pending").exists())
    }

    @Test fun aFirstImportWithoutItsImageIsNotShown() {
        staged(image = false)
        AppImageManager.settle(dir)
        assertTrue(!File(dir, "app").exists())
    }

    @Test fun anImportStoppedBeforeItsMenuEntryIsCompletedWithoutChangingItsIcon() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        val dir = File(root, "opt/appimages/user/app-1")
        val entry = File(root, "usr/local/share/applications/droiddeck-appimage-app-1.desktop")
        entry.parentFile!!.mkdirs()
        File(dir, "app").mkdirs()
        File(dir, "app/AppRun").createNewFile()
        File(dir, "app/tool.desktop").writeText("[Desktop Entry]\nName=Tool\nComment=Does it\n")
        File(dir, "image.AppImage").writeText("image")
        File(dir, "icon.png").writeText("chosen")
        try {
            assertEquals(listOf("Tool"), AppImageManager.list(context).map { it.name })
            assertTrue(entry.readText().contains("\nName=Tool\n"))
            assertEquals("chosen", File(dir, "icon.png").readText())
            // a name given since is kept
            File(dir, "name").writeText("Mine")
            assertTrue(entry.delete())
            assertEquals(listOf("Mine"), AppImageManager.list(context).map { it.name })
            assertTrue(!entry.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun anImportWithoutItsMenuEntryIsCompletedLater() = inRuntime { context ->
        val dir = imported(context, "tool")
        assertTrue(File(dir, "name").delete())
        val entry = File(LinuxRuntime.rootDir(context), "usr/local/share/applications/droiddeck-appimage-tool.desktop")
        // a folder in its place: the entry cannot be written
        File(entry, "x").mkdirs()
        AppImageManager.list(context)
        assertTrue(!File(dir, "name").exists())
        entry.deleteRecursively()
        AppImageManager.list(context)
        assertTrue(entry.isFile && File(dir, "name").exists())
    }

    @Test fun aReplacedVersionStaysWhileSomethingRunsFromIt() = inRuntime { context ->
        val dir = imported(context, "tool")
        File(dir, "app-2").mkdirs()
        File(dir, "app-2/AppRun").writeText("new")
        assertTrue(File(dir, "app").delete())
        Files.createSymbolicLink(File(dir, "app").toPath(), java.nio.file.Paths.get("app-2"))
        val running = hold(File(dir, "app-1"), shared = true)!!
        AppImageManager.list(context)
        assertEquals("old", File(dir, "app-1/AppRun").readText())
        running.close()
        duringASession { AppImageManager.list(context) }
        assertEquals("old", File(dir, "app-1/AppRun").readText())
        AppImageManager.list(context)
        assertEquals(listOf("app-2"), versions(dir))
    }

    @Test fun whatAFrozenSessionMayNeedStaysUntilItIsDiscarded() = inRuntime { context ->
        val dir = imported(context, "tool")
        val gone = imported(context, "gone")
        File(dir, "app-2").mkdirs()
        File(dir, "app-2/AppRun").writeText("new")
        assertTrue(File(dir, "app").delete())
        Files.createSymbolicLink(File(dir, "app").toPath(), java.nio.file.Paths.get("app-2"))
        val slot = File(SessionSnapshots.hostDir(context), "f1").apply { mkdirs() }
        File(slot, "set").writeText("x")
        File(slot, "meta.json").writeText(
            JSONObject().put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT).put("savedAt", 1L).toString())
        assertTrue(AppImageManager.remove(context, "gone", "instance-gone"))
        assertEquals(listOf("tool"), AppImageManager.list(context).map { it.id })
        assertEquals("old", File(dir, "app-1/AppRun").readText())
        assertEquals("old", File(gone, "app-1/AppRun").readText())
        assertTrue(SessionSnapshots.purge(context, "f1"))
        val base = SessionSnapshots.hostDir(context)
        SessionSnapshots.beginSave(base, "f2")
        try { AppImageManager.list(context) } finally { SessionSnapshots.endSave(base, "f2") }
        assertTrue(File(dir, "app-1").exists() && gone.exists())
        AppImageManager.list(context)
        assertEquals(listOf("app-2"), versions(dir))
        assertTrue(!gone.exists())
    }

    @Test fun nothingIsTouchedWhileTheLauncherWorksInTheFolder() = inRuntime { context ->
        val dir = imported(context, "tool")
        File(dir, ".unpack.abc").mkdirs()
        hold(File(dir, ".lock"))!!.use {
            assertEquals(listOf("tool"), AppImageManager.list(context).map { it.name })
            assertTrue(File(dir, ".unpack.abc").exists())
        }
        AppImageManager.list(context)
        assertTrue(!File(dir, ".unpack.abc").exists())
    }

    @Test fun aRemovedAppsFilesStayUntilNothingRunsFromThem() = inRuntime { context ->
        val dir = imported(context, "tool")
        val running = hold(File(dir, "app-1"), shared = true)!!
        assertTrue(AppImageManager.remove(context, "tool", "instance-tool"))
        assertEquals(emptyList<String>(), AppImageManager.list(context).map { it.id })
        assertEquals("old", File(dir, "app-1/AppRun").readText())
        running.close()
        AppImageManager.list(context)
        assertTrue(!dir.exists())
        assertEquals(emptyList<String>(), dir.parentFile!!.list()!!.toList())
    }

    @Test fun aRemovalThatWasStoppedIsCompletedNotUndone() = inRuntime { context ->
        val dir = imported(context, "tool")
        assertTrue(File(dir, "name").delete())
        File(dir, ".removed").createNewFile()
        val aside = File(dir.parentFile, ".removed-1").apply { mkdirs() }
        assertEquals(0, AppImageManager.list(context).size)
        assertTrue(!dir.exists() && !aside.exists())
    }

    @Test fun whatAStoppedImportLeftIsDeleted() = inRuntime { context ->
        val dir = imported(context, "tool")
        File(dir, ".import-1/app").mkdirs()
        val first = File(dir.parentFile, "first").apply { mkdirs() }
        File(first, ".instance").writeText("x")
        File(first, ".import-2/app").mkdirs()
        val moved = File(dir.parentFile, "moved").apply { mkdirs() }
        File(moved, ".instance").writeText("y")
        File(moved, ".import-3").mkdirs()
        File(moved, "app-3").mkdirs()
        File(moved, "app-3/AppRun").writeText("new")
        AppImageManager.list(context)
        assertTrue(!File(dir, ".import-1").exists() && !first.exists() && !moved.exists() && dir.exists())
    }

    @Test fun anAppFromBeforeVersionsBecomesOne() {
        File(dir, "app").mkdirs()
        File(dir, "app/AppRun").writeText("old")
        // nothing changes until another version takes its place: an earlier DroidDeck starts app/AppRun
        AppImageManager.settle(dir)
        assertEquals(emptyList<String>(), versions(dir))
        val work = File(dir, ".import-1")
        File(work, "app").mkdirs()
        File(work, "app/AppRun").writeText("new")
        File(work, "image.AppImage").writeText("new")
        assertTrue(AppImageManager.putInPlace(work, dir))
        assertEquals(2, versions(dir).size)
        assertEquals("new", File(dir, "app/AppRun").readText())
        // stopped between the two moves
        assertTrue(File(dir, "app").renameTo(File(dir, ".app.new")))
        AppImageManager.settle(dir)
        assertEquals("new", File(dir, "app/AppRun").readText())
    }

    @Test fun anAppFromBeforeVersionsIsThereAllTheWhileItBecomesOne() {
        File(dir, "app").mkdirs()
        File(dir, "app/AppRun").writeText("old")
        Files.createSymbolicLink(File(dir, "app-left").toPath(), java.nio.file.Paths.get("app-left"))
        val work = File(dir, ".import-1")
        File(work, "app").mkdirs()
        File(work, "app/AppRun").writeText("new")
        File(work, "image.AppImage").writeText("new")
        val exchange = FileExchange.exchange
        var exchanged = 0
        try {
            FileExchange.exchange = { a, b ->
                assertEquals("old", File(dir, "app/AppRun").readText())
                val done = ProcessBuilder("python3", "-c", "import ctypes, sys, os\n" +
                    "sys.exit(ctypes.CDLL(None).renameat2(-100, os.fsencode(sys.argv[1]), -100, os.fsencode(sys.argv[2]), 2) != 0)",
                    a.path, b.path).start().waitFor() == 0
                assertTrue(done && Files.isSymbolicLink(a.toPath()))
                assertEquals("old", File(dir, "app/AppRun").readText())
                exchanged++
                done
            }
            assertTrue(AppImageManager.putInPlace(work, dir))
        } finally {
            FileExchange.exchange = exchange
        }
        assertEquals(1, exchanged)
        assertEquals("new", File(dir, "app/AppRun").readText())
        assertEquals(2, versions(dir).size)
        assertTrue(versions(dir).all { File(dir, "$it/AppRun").isFile })
    }

    @Test fun aCopiedFolderIsNotAnsweredWithAnAppImage() = inRuntime { context ->
        val path = "/root/Tool.AppImage"
        val file = File(dir, "Tool.AppImage").apply { writeText("old") }
        val key = AppImageManager.importKey(path, file)!!
        val earlier = imported(context, "earlier")
        File(earlier, "desktop-import").writeText("before\n$path")
        assertTrue(File(earlier, ".instance").setLastModified(1_000_000))
        File(imported(context, "tool"), "desktop-import").writeText("$key\n$path")
        assertNull(UserApps.desktopImport(context, key, path, file, folder = true))
        assertTrue(!File(earlier, ".removed").exists() && File(earlier, "app").exists())
        assertEquals("/opt/appimages/user/tool", UserApps.desktopImport(context, key, path, file, folder = false))
    }

    @Test fun theDesktopsImportOfAnOlderFileGoesOnceTheNewOneIsThere() = inRuntime { context ->
        val path = "/root/Tool.AppImage"
        val file = File(dir, "Tool.AppImage").apply { writeText("old") }
        val oldKey = AppImageManager.importKey(path, file)!!
        val old = imported(context, "old")
        File(old, "desktop-import").writeText("$oldKey\n$path")
        file.writeText("newer")
        val newKey = AppImageManager.importKey(path, file)!!
        assertNull(AppImageManager.desktopImport(context, newKey, path, file))
        assertEquals(listOf("old"), AppImageManager.list(context).map { it.id })
        assertTrue(File(old, ".instance").setLastModified(1_000_000))
        val new = imported(context, "new")
        File(new, "desktop-import").writeText("$newKey\n$path")
        // the older import, when it ends last, does not take the newer one away
        assertEquals("old", AppImageManager.desktopImport(context, oldKey, path, file))
        assertTrue(new.exists() && !File(new, ".removed").exists())
        duringASession { assertEquals("new", AppImageManager.desktopImport(context, newKey, path, file)) }
        assertEquals("old", File(old, "app-1/AppRun").readText())
        assertEquals(listOf("new"), AppImageManager.list(context).map { it.id })
        assertTrue(!old.exists())
    }

    @Test fun anImportOfAnOlderFileMadeLateLeavesTheNewerOne() = inRuntime { context ->
        val path = "/root/Tool.AppImage"
        val file = File(dir, "Tool.AppImage").apply { writeText("old") }
        val oldKey = AppImageManager.importKey(path, file)!!
        file.writeText("newer")
        val new = imported(context, "new")
        File(new, "desktop-import").writeText("${AppImageManager.importKey(path, file)}\n$path")
        assertTrue(File(new, ".instance").setLastModified(1_000_000))
        File(imported(context, "old"), "desktop-import").writeText("$oldKey\n$path")
        assertEquals("old", AppImageManager.desktopImport(context, oldKey, path, file))
        assertEquals(listOf("new", "old"), AppImageManager.list(context).map { it.id }.sorted())
    }

    @Test fun theDesktopAndDroidDeckGiveAnImageTheSameKey() {
        // hashlib.sha1("%s\0%d\0%d" % (path, st_size, st_mtime_ns)) in droiddeck-open
        assertEquals("2146cba68fce1ae8", AppImageManager.importKey("/root/Tool.AppImage", 1, 1_700_000_000, 123_456_789))
    }

    @Test fun onlyARemovalOfTheAppItselfCountsAsOne() = inRuntime { context ->
        imported(context, "tool")
        val app = UserApps.list(context).single { it.key == "appimage:tool" }
        var removed = 0
        assertTrue(AppImageManager.remove(context, "tool", "another") { removed++ })
        assertEquals(0, removed)
        assertNull(UserApps.remove(context, app, { removed++ }) { _, _ -> })
        assertEquals(1, removed)
    }

    @Test fun anUpdateLeavesTheRecordOfOneThatIsNotCompleteYet() = inRuntime { context ->
        val dir = imported(context, "tool")
        org.robolectric.shadows.ShadowStatFs.registerStats(dir.path, 1000, 1000, 1000)
        val work = File(dir, ".import-1")
        File(work, "app").mkdirs()
        File(work, "app/AppRun").writeText("first")
        File(work, "image.AppImage").writeText("first")
        // a folder in its place: the version cannot be written
        File(dir, "version/x").mkdirs()
        assertTrue(AppImageManager.putInPlace(work, dir, mapOf("version" to "2")))
        val record = File(dir, ".pending").readText()
        val instance = AppImageManager.instance(dir)
        val problem = AppImageManager.replace(context, "tool", instance, image(183), mapOf("version" to "3"), AppImageManager.imageState(dir),
            unpack = { into ->
                File(into, "app").mkdirs()
                File(into, "app/AppRun").writeText("second")
                File(into, "image.AppImage").writeText("second")
                null
            }) {}
        assertTrue(problem != null)
        assertEquals(record, File(dir, ".pending").readText())
        assertTrue(File(dir, "version").deleteRecursively())
        AppImageManager.list(context)
        assertEquals("2", File(dir, "version").readText())
    }

    @Test fun anEditDoesNotBringARemovedAppBack() = inRuntime { context ->
        val dir = imported(context, "tool")
        val app = UserApps.list(context).single { it.key == "appimage:tool" }
        assertNull(UserApps.edit(context, app, "Mine", null))
        assertEquals("Mine", File(dir, "name").readText())
        AppImageManager.remove(context, "tool", app.instance)
        assertEquals(context.getString(R.string.appimg_gone), UserApps.edit(context, app, "Again", null))
        assertTrue(!dir.exists())
    }

    @Test fun aDeletedVersionLeavesTheListOfItsPrograms() = inRuntime { context ->
        val dir = imported(context, "tool")
        File(dir, "app-0").mkdirs()
        File(dir, "app-0/.droiddeck-programs").writeText("AppRun\nbin/tool\n")
        AppImageManager.list(context)
        assertEquals("AppRun\nbin/tool\n", File(dir, ".programs/app-0").readText())
        // a Steam shortcut to one of its programs gets the current version's
        assertEquals("old", File(dir, "app-0/AppRun").readText())
        assertEquals("app", Files.readSymbolicLink(File(dir, "app-0").toPath()).toString())
        // also when the process ended in between
        assertTrue(File(dir, "app-0").delete())
        AppImageManager.list(context)
        AppImageManager.list(context)
        assertEquals("old", File(dir, "app-0/AppRun").readText())
        assertEquals("old", File(dir, "app-1/AppRun").readText())
        // no more once the app is removed
        val running = hold(File(dir, "app-1"), shared = true)!!
        assertTrue(AppImageManager.remove(context, "tool", "instance-tool"))
        assertTrue(!File(dir, "app-0/AppRun").exists())
        assertEquals("old", File(dir, "app-1/AppRun").readText())
        running.close()
        AppImageManager.list(context)
        assertTrue(!dir.exists())
    }

    @Test fun anUpdateOfAnAppFromBeforeVersionsIsNotCompletedWhileASessionMayHaveItsFiles() = inRuntime { context ->
        val dir = imported(context, "tool")
        assertTrue(File(dir, "app").delete() && File(dir, "app-1").renameTo(File(dir, "app")))
        File(dir, "app-2").mkdirs()
        File(dir, "app-2/AppRun").writeText("new")
        val image = File(dir, "image.AppImage").apply { writeText("new image") }
        File(dir, ".pending").writeText(JSONObject().put("image", "${image.length()} ${image.lastModified()}")
            .put("work", ".import-1").put("version", "app-2").put("meta", JSONObject(mapOf("version" to "2"))).toString())
        val untouched = {
            AppImageManager.list(context)
            assertTrue(File(dir, "app").isDirectory && !Files.isSymbolicLink(File(dir, "app").toPath()))
            assertEquals("old", File(dir, "app/AppRun").readText())
            assertTrue(File(dir, ".pending").exists() && File(dir, "app-2").exists())
        }
        duringASession { untouched() }
        val base = SessionSnapshots.hostDir(context)
        SessionSnapshots.beginSave(base, "f2")
        try { untouched() } finally { SessionSnapshots.endSave(base, "f2") }
        AppImageManager.list(context)
        assertEquals("new", File(dir, "app/AppRun").readText())
        assertEquals("2", File(dir, "version").readText())
        assertTrue(!File(dir, ".pending").exists())
    }

    @Test fun nothingIsDeletedOnceASessionStarts() = inRuntime { context ->
        for (removed in listOf(false, true)) {
            val dir = imported(context, "tool$removed")
            File(dir, "app-0").mkdirs()
            File(dir, "app-0/helper").writeText("x")
            if (removed) assertTrue(File(dir, "app").renameTo(File(dir, ".removed")))
            val listing = Thread { AppImageManager.list(context) }
            try {
                synchronized(SessionState.startLock) {
                    listing.start()
                    val until = System.currentTimeMillis() + 10_000
                    while (listing.state != Thread.State.BLOCKED && listing.isAlive && System.currentTimeMillis() < until) Thread.sleep(5)
                    SessionState.running = true
                }
                listing.join(10_000)
                assertTrue(!Files.isSymbolicLink(File(dir, "app-0").toPath()))
                assertEquals("x", File(dir, "app-0/helper").readText())
            } finally {
                SessionState.running = false
            }
            AppImageManager.list(context)
            assertTrue(!File(dir, "app-0/helper").exists())
        }
    }

    @Test fun aReleaseTheAppPutThereItselfIsRecordedWholeOrNotAtAll() = inRuntime { context ->
        val dir = imported(context, "tool")
        val meta = linkedMapOf("github-tag" to "2", "github-published" to "later")
        fun recorded() = meta.keys.map { name -> File(dir, name).takeIf { it.isFile }?.readText() }
        val image = File(dir, "image.AppImage")
        val before = AppImageManager.stamp(image)!!
        image.writeText("newer yet")
        assertTrue(!AppImageManager.recordRelease(dir, before, meta))
        assertEquals(listOf(null, null), recorded())
        assertTrue(!File(dir, ".pending").exists())

        val blocked = File(dir, "github-published/x").apply { mkdirs() }
        assertTrue(!AppImageManager.recordRelease(dir, AppImageManager.stamp(image)!!, meta))
        blocked.parentFile!!.deleteRecursively()
        File(dir, "github-published").writeText("earlier")
        AppImageManager.settle(dir)
        assertEquals(listOf("2", "later"), recorded())
        assertNull(AppImageManager.replacedImage(dir))
        assertTrue(!File(dir, ".pending").exists())
    }

    @Test fun aReleaseThatIsNotRecordedWholeIsNotShown() = inRuntime { context ->
        val dir = imported(context, "tool")
        val image = File(dir, "image.AppImage")
        File(dir, "github-tag").writeText("1")
        val blocked = File(dir, "github-published/x").apply { mkdirs() }
        assertTrue(!AppImageManager.recordRelease(dir, AppImageManager.stamp(image)!!, linkedMapOf("github-tag" to "2", "github-published" to "later")))
        assertEquals("1", AppImageManager.recorded(dir, "github-tag")["github-tag"])
        assertEquals("1", UserApps.list(context).single { it.key == "appimage:tool" }.version)
        // the app puts another image there before it is completed
        image.writeText("newer yet")
        AppImageManager.settle(dir)
        assertEquals("1", File(dir, "github-tag").readText())
        assertTrue(!File(dir, ".pending").exists())
        assertTrue(blocked.exists())
    }

    @Test fun anImageOfTheSameSizeAndTimeIsStillAnother() = inRuntime { context ->
        val dir = imported(context, "tool")
        val image = File(dir, "image.AppImage")
        assertTrue(AppImageManager.recordRelease(dir, AppImageManager.stamp(image)!!, mapOf("github-tag" to "1")))
        assertNull(AppImageManager.replacedImage(dir))
        val other = File(dir, "other").apply { writeText("new"); setLastModified(image.lastModified()) }
        // as recorded before the number of the file was
        File(dir, "image.installed").writeText("${image.length()} ${image.lastModified()}")
        assertNull(AppImageManager.replacedImage(dir))
        assertTrue(AppImageManager.recordRelease(dir, AppImageManager.stamp(image)!!, mapOf("github-tag" to "1")))
        assertTrue(other.renameTo(image))
        assertEquals(image, AppImageManager.replacedImage(dir))
    }

    @Test fun anUpdateThatIsOnlySavedIsNotSaidToHaveFailed() = inRuntime { context ->
        val dir = imported(context, "tool")
        org.robolectric.shadows.ShadowStatFs.registerStats(dir.path, 1000, 1000, 1000)
        // in the way of the link to the new version
        File(dir, ".app.new/x").mkdirs()
        val problem = AppImageManager.replace(context, "tool", "instance-tool", image(183), mapOf("github-tag" to "2"), AppImageManager.imageState(dir),
            unpack = { into ->
                File(into, "app").mkdirs()
                File(into, "app/AppRun").writeText("new")
                File(into, "image.AppImage").writeText("new")
                null
            }) {}
        assertEquals(context.getString(R.string.appimg_update_unfinished), problem)
        assertEquals("old", File(dir, "app/AppRun").readText())
        assertTrue(File(dir, ".app.new").deleteRecursively())
        AppImageManager.list(context)
        assertEquals("new", File(dir, "app/AppRun").readText())
        assertEquals("2", File(dir, "github-tag").readText())
    }

    @Test fun anUpdateWhoseReleaseIsNotRecordedIsNotDoneYet() = inRuntime { context ->
        val dir = imported(context, "tool")
        org.robolectric.shadows.ShadowStatFs.registerStats(dir.path, 1000, 1000, 1000)
        File(dir, "github-tag/x").mkdirs()
        val problem = AppImageManager.replace(context, "tool", "instance-tool", image(183), mapOf("github-tag" to "2"), AppImageManager.imageState(dir),
            unpack = { into ->
                File(into, "app").mkdirs()
                File(into, "app/AppRun").writeText("new")
                File(into, "image.AppImage").writeText("new")
                null
            }) {}
        assertEquals("new", File(dir, "app/AppRun").readText())
        assertEquals(context.getString(R.string.appimg_update_unfinished), problem)
        assertTrue(File(dir, "github-tag").deleteRecursively())
        AppImageManager.list(context)
        assertEquals("2", File(dir, "github-tag").readText())
    }

    @Test fun aMigrationInstallsNoOtherReleaseThanTheAppHas() = inRuntime { context ->
        val dir = imported(context, "tool")
        fun release(tag: String) = UserApps.Release(tag, "", "a.AppImage", "https://example.com/a.AppImage")
        fun other(tag: String) = try {
            UserApps.requireInstalled(UserApps.list(context).single { it.key == "appimage:tool" }, release(tag))
            null
        } catch (e: UserApps.OtherRelease) {
            e.found.release.tag
        }
        assertEquals("1", other("1"))
        File(dir, "github-tag").writeText("1")
        assertNull(other("1"))
        assertEquals("2", other("2"))
    }

    @Test fun aReleaseIsNotRecordedOverOneThatCannotBeRead() = inRuntime { context ->
        val dir = imported(context, "tool")
        // a link to itself: neither read nor known to be missing
        val tag = File(dir, "github-tag").toPath()
        Files.createSymbolicLink(tag, java.nio.file.Paths.get("github-tag"))
        assertTrue(!AppImageManager.recordRelease(dir, AppImageManager.stamp(File(dir, "image.AppImage"))!!, mapOf("github-tag" to "2")))
        val work = File(dir, ".import-1")
        File(work, "app").mkdirs()
        File(work, "image.AppImage").writeText("new")
        assertTrue(!AppImageManager.putInPlace(work, dir, mapOf("github-tag" to "2")))
        assertEquals("old", File(dir, "image.AppImage").readText())
        assertTrue(Files.isSymbolicLink(tag) && !File(dir, ".pending").exists())
    }

    /** Whether DroidDeck from before versions lists the app in [dir], and starts it. */
    private fun isSeenByAnEarlierOne(dir: File) = File(dir, "app/AppRun").let { it.exists() || Files.isSymbolicLink(it.toPath()) }

    @Test fun aRemovedAppInUseIsNoneToAnEarlierDroidDeck() = inRuntime { context ->
        val dir = imported(context, "tool")
        val old = imported(context, "old")
        File(old, "app").delete()
        assertTrue(File(old, "app-1").renameTo(File(old, "app")))
        duringASession {
            for (app in listOf(dir, old)) {
                assertTrue(isSeenByAnEarlierOne(app))
                Files.createSymbolicLink(File(app, ".import-of-instance-${app.name}").toPath(), java.nio.file.Paths.get("."))
                assertTrue(AppImageManager.remove(context, app.name, "instance-${app.name}"))
                assertTrue(!isSeenByAnEarlierOne(app))
                assertTrue(app.list()!!.none { it.startsWith(".import-of-") })
            }
            assertEquals("old", File(dir, "app-1/AppRun").readText())
            assertEquals(emptyList<String>(), AppImageManager.list(context).map { it.id })
            AppImageManager.settle(dir)
            assertTrue(!isSeenByAnEarlierOne(dir))
        }
        AppImageManager.list(context)
        assertTrue(!dir.exists() && !old.exists())
    }

    @Test fun anAppFromBeforeVersionsIsNotRemovedFromAFrozenSession() = inRuntime { context ->
        val dir = imported(context, "tool")
        File(dir, "app").delete()
        assertTrue(File(dir, "app-1").renameTo(File(dir, "app")))
        val base = SessionSnapshots.hostDir(context)
        SessionSnapshots.beginSave(base, "f2")
        try {
            assertTrue(!AppImageManager.remove(context, "tool", "instance-tool"))
            assertEquals("old", File(dir, "app/AppRun").readText())
            assertEquals(listOf("tool"), AppImageManager.list(context).map { it.id })
        } finally {
            SessionSnapshots.endSave(base, "f2")
        }
        assertTrue(AppImageManager.remove(context, "tool", "instance-tool"))
        assertTrue(!dir.exists())
    }

    @Test fun anUpdateInstallsNoOtherReleaseThanTheOnePicked() = inRuntime { context ->
        imported(context, "tool")
        val app = UserApps.list(context).single { it.key == "appimage:tool" }
        fun release(tag: String, seen: String?) = UserApps.Release(tag, "2026-01-0$tag", "$tag.AppImage", "https://example.com/$tag.AppImage", seen = seen)
        val now = AppImageManager.imageState(AppImageManager.dir(context, "tool"))
        val found = UserApps.UpdateCheck.Available(release("3", now))
        try {
            // the app changed its image since release 2 was offered
            UserApps.update(context, app, release("2", "before"), { found }) { _, _ -> }
            org.junit.Assert.fail()
        } catch (e: UserApps.OtherRelease) {
            assertEquals(found, e.found)
        }
        // the same release, seen with the image that is there now, is the one that was picked
        assertTrue(release("2", "before").isSame(release("2", now)))
    }

    @Test fun anUpdateLeavesARunningAppAndANewerImageAlone() = inRuntime { context ->
        val dir = imported(context, "tool")
        org.robolectric.shadows.ShadowStatFs.registerStats(dir.path, 1000, 1000, 1000)
        val file = image(183)
        val seen = AppImageManager.imageState(dir)
        fun replace(seen: String?) = AppImageManager.replace(context, "tool", "instance-tool", file, emptyMap(), seen, unpack = { work ->
            File(work, "image.AppImage").writeText("new")
            File(work, "app").mkdirs()
            File(work, "app/AppRun").writeText("new")
            null
        }) { }
        hold(File(dir, "app-1"), shared = true)!!.use {
            assertEquals(context.getString(R.string.appimg_in_use), replace(seen))
        }
        duringASession { assertEquals(context.getString(R.string.appimg_in_use), replace(seen)) }
        assertEquals("old", File(dir, "image.AppImage").readText())
        File(dir, "image.AppImage").writeText("the app's own update")
        try {
            replace(seen)
            org.junit.Assert.fail()
        } catch (e: AppImageManager.ImageChanged) { }
        assertEquals("the app's own update", File(dir, "image.AppImage").readText())
        assertNull(replace(AppImageManager.imageState(dir)))
        assertEquals("new", File(dir, "app/AppRun").readText())
        assertEquals(listOf(link(dir)), versions(dir))
        assertEquals(emptyList<String>(), dir.list()!!.filter { it.startsWith(".import-") })
    }

    @Test fun anAppTheLauncherUnpackedMeanwhileKeepsItsFiles() {
        val work = staged()
        assertTrue(File(work, "image.AppImage").renameTo(File(dir, "image.AppImage")))
        File(dir, "app-1").mkdirs()
        Files.createSymbolicLink(File(dir, "app").toPath(), java.nio.file.Paths.get("app-1"))
        File(dir, "app/.droiddeck-image").writeText(AppImageManager.guestState(File(dir, "image.AppImage"))!!)
        AppImageManager.settle(dir)
        assertEquals("app-new", link(dir))
        assertTrue(File(dir, "app-1/.droiddeck-image").exists())
        assertEquals("2", File(dir, "version").readText())
        assertTrue(!work.exists())
    }

    @Test fun aReleaseThatCannotBeRecordedIsRecordedLater() {
        val work = File(dir, ".import-1")
        File(work, "app").mkdirs()
        File(work, "image.AppImage").writeText("new")
        File(dir, "version").mkdirs()
        assertTrue(AppImageManager.putInPlace(work, dir, mapOf("version" to "2")))
        assertTrue(File(dir, "version").delete())
        AppImageManager.settle(dir)
        assertEquals("2", File(dir, "version").readText())
        assertTrue(!File(dir, ".pending").exists())
    }

    @Test fun anImportKeepsTheInstanceItWasGiven() {
        val first = AppImageManager.instance(dir)
        assertTrue(first != null)
        assertEquals(first, AppImageManager.instance(dir))
    }

    @Test fun anAnswerGivenForAnImportIsNotKeptForALaterOne() {
        val first = AppImageManager.instance(dir)
        assertTrue(AppImageManager.mark(dir, first, "asked"))
        assertTrue(File(dir, "asked").delete())
        File(dir, ".instance").writeText("another")
        assertTrue(!AppImageManager.mark(dir, first, "asked"))
        assertTrue(!File(dir, "asked").exists())
        dir.deleteRecursively()
        assertTrue(!AppImageManager.mark(dir, first, "asked"))
        assertTrue(!dir.exists())
    }

    @Test fun aLaterImportUnderTheSameIdIsAnotherInstance() {
        val first = AppImageManager.instance(dir)
        dir.deleteRecursively()
        dir.mkdirs()
        assertTrue(AppImageManager.instance(dir) != first)
    }

    @Test fun acceptsAnArm64TypeTwoImage() = assertNull(AppImageManager.problem(image(183)))

    @Test fun acceptsAnX86_64ImageForFex() = assertNull(AppImageManager.problem(image(62)))

    @Test fun acceptsAnI386ImageForFex() = assertNull(AppImageManager.problem(image(3)))

    @Test fun refusesOtherProcessors() = assertTrue(AppImageManager.problem(image(40))!!.text == R.string.appimg_wrong_arch)

    @Test fun refusesTypeOne() = assertTrue(AppImageManager.problem(image(183, type = 1))!!.text == R.string.appimg_wrong_type)

    @Test fun refusesAPlainProgram() = assertTrue(AppImageManager.problem(image(183, magic = false))!!.text == R.string.appimg_not_appimage)

    @Test fun refusesSomethingElse() {
        val f = File(dir, "notes.AppImage").apply { writeText("hello, this is not a program at all") }
        assertTrue(AppImageManager.problem(f)!!.text == R.string.appimg_not_linux)
    }

    @Test fun idsAreTidyAndUnique() {
        assertEquals("some-app-1-2-aarch64", AppImageManager.idFor("Some_App-1.2-aarch64.AppImage", emptySet()))
        assertEquals("some-app-2", AppImageManager.idFor("Some App.AppImage", setOf("some-app")))
    }

    @Test fun readsTheMainDesktopGroup() {
        val entry = "[Desktop Entry]\nName=Duck\nName[de]=Ente\nIcon=duck\n[Desktop Action x]\nName=Other\n"
        assertEquals("Duck", AppImageManager.desktopKey(entry, "Name"))
        assertEquals("duck", AppImageManager.desktopKey(entry, "Icon"))
        assertNull(AppImageManager.desktopKey(entry, "Comment"))
    }
}
