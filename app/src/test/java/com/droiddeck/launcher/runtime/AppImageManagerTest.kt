package com.droiddeck.launcher.runtime

import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPhase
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

    @Before fun setUp() { dir = Files.createTempDirectory("appimage").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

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
        val stat = ProcessBuilder("stat", "-Lc", "%s %y", "--", file.path).apply { environment()["TZ"] = "UTC0" }.start()
        val printed = stat.inputStream.bufferedReader().readText().trim()
        assertEquals(0, stat.waitFor())
        assertEquals(printed, AppImageManager.guestState(1234, java.time.Instant.parse("2026-03-04T05:06:07Z").epochSecond, 123456789))
    }

    @Test fun theImageStateDoesNotFollowTheLanguage() {
        val default = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            assertEquals("1234 2026-03-04 05:06:07.000456789 +0000", AppImageManager.guestState(1234, 1772600767, 456789))
        } finally {
            java.util.Locale.setDefault(default)
        }
    }

    @Test fun imageStatesAreComparedAsFarAsBothGo() {
        val guest = "1234 2026-03-04 05:06:07.123456789 +0000"
        assertTrue(AppImageManager.sameState(guest, guest))
        assertTrue(!AppImageManager.sameState(guest, "1234 2026-03-04 05:06:07.123456000 +0000"))
        assertTrue(AppImageManager.sameState(guest, AppImageManager.guestState(1234, 1772600767, null)))
        assertTrue(!AppImageManager.sameState(guest, AppImageManager.guestState(1234, 1772600768, null)))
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

    @Test fun anUpdateStoppedAnywhereIsTheOldReleaseOrTheNewOne() {
        for (moves in 0..4) {
            val dir = File(dir, "stopped$moves")
            val work = File(dir, ".import-1")
            File(dir, "app").mkdirs()
            File(dir, "app/old").createNewFile()
            File(dir, "image.AppImage").writeText("old")
            File(dir, "version").writeText("1")
            File(work, "app").mkdirs()
            File(work, "app/new").createNewFile()
            val image = File(work, "image.AppImage").apply { writeText("new image") }
            File(dir, ".pending").writeText(JSONObject().put("image", "${image.length()} ${image.lastModified()}")
                .put("work", work.name).put("meta", JSONObject(mapOf("version" to "2"))).toString())
            if (moves > 0) assertTrue(image.renameTo(File(dir, "image.AppImage")))
            if (moves > 1) assertTrue(File(dir, "app").renameTo(File(work, "old")))
            if (moves > 2) assertTrue(File(work, "app").renameTo(File(dir, "app")))
            if (moves > 3) assertTrue(work.deleteRecursively())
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
        File(work, "app").mkdirs()
        File(work, "app/new").createNewFile()
        val file = File(work, "image.AppImage").apply { writeText("new image") }
        File(dir, ".pending").writeText(JSONObject().put("image", "${file.length()} ${file.lastModified()}")
            .put("work", work.name).put("meta", JSONObject(mapOf("version" to "2"))).toString())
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
        val work = staged(image = false)
        AppImageManager.settle(dir)
        assertTrue(!File(dir, "app").exists() && File(work, "app/new").exists())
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

    @Test fun anAppThatMayBeRunningIsReplacedLater() {
        val work = staged()
        File(dir, "app").mkdirs()
        File(dir, "app/old").createNewFile()
        assertTrue(File(work, "image.AppImage").renameTo(File(dir, "image.AppImage")))
        SessionState.running = true
        try {
            AppImageManager.settle(dir)
            assertEquals(listOf("old"), File(dir, "app").list()!!.toList())
            assertTrue(File(work, "app/new").exists() && File(dir, ".pending").exists())
            // its programs still run while the session stops
            SessionState.phase = SessionPhase.STOPPING
            SessionState.running = false
            AppImageManager.settle(dir)
            assertEquals(listOf("old"), File(dir, "app").list()!!.toList())
        } finally {
            SessionState.running = false
            SessionState.phase = SessionPhase.IDLE
        }
        AppImageManager.settle(dir)
        assertEquals(listOf("new"), File(dir, "app").list()!!.toList())
        assertEquals("2", File(dir, "version").readText())
    }

    @Test fun anAppTheLauncherUnpackedMeanwhileIsKept() {
        val work = staged()
        assertTrue(File(work, "image.AppImage").renameTo(File(dir, "image.AppImage")))
        File(dir, "app").mkdirs()
        File(dir, "app/.droiddeck-image").writeText(AppImageManager.guestState(File(dir, "image.AppImage"))!!)
        AppImageManager.settle(dir)
        assertEquals(listOf(".droiddeck-image"), File(dir, "app").list()!!.toList())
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
