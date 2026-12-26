package com.droiddeck.launcher.lab

import android.app.Application
import com.droiddeck.launcher.BuildConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class LabOverlayTest {
    private lateinit var app: Application
    private lateinit var root: File
    private val injected = mutableListOf<File>()
    private val originalInject = LabOverlay.injectDex
    private val originalResources = LabOverlay.openResources
    private val originalMaps = LabOverlay.memoryMaps
    private val runtimeImages get() = File(app.dataDir, "cache/oat_primary")

    @Before fun prepare() {
        app = RuntimeEnvironment.getApplication()
        app.applicationInfo.sourceDir = "/data/app/~~test==/com.droiddeck.launcher-test==/base.apk"
        root = LabOverlay.root(app).apply { deleteRecursively(); mkdirs() }
        LabOverlay.injectDex = { _, apk -> injected += apk }
        LabOverlay.openResources = { null }
        runtimeImages.deleteRecursively()
        maps()
    }

    private fun maps(vararg paths: String) {
        LabOverlay.memoryMaps = File(root, "maps").apply {
            writeText(paths.joinToString("") { "70000000-70100000 rw-p 00000000 00:00 0    $it" + System.lineSeparator() })
        }
    }

    /** An installed APK in a folder the test can write; `oat` can be entered but not listed, as on a device. */
    private fun install(): File {
        val folder = File(root, "install").apply { mkdirs() }
        app.applicationInfo.sourceDir = File(folder, "base.apk").invariantSeparatorsPath
        return File(folder, "oat")
    }

    private fun image(folder: File) = File(folder, "arm64/base.art").apply { parentFile!!.mkdirs(); writeText("image") }

    @After fun restore() {
        LabOverlay.injectDex = originalInject
        LabOverlay.openResources = originalResources
        LabOverlay.memoryMaps = originalMaps
        File(root, "install/oat").setReadable(true)
        runtimeImages.deleteRecursively()
        root.deleteRecursively()
    }

    private fun stage(dir: String, commit: String = BuildConfig.SOURCE_COMMIT, apk: String = app.applicationInfo.sourceDir) =
        File(root, dir).apply {
            mkdirs()
            File(this, "overlay.apk").writeText("dex")
            File(this, "overlay.json").writeText("""{"label":"feat/x @ abc1234","baseCommit":"$commit","baseApk":"$apk"}""")
        }

    @Test fun aBuildForThisInstallIsLoaded() {
        stage("active")
        LabOverlay.load(app, mainProcess = true)
        assertEquals("feat/x @ abc1234", LabOverlay.active?.label)
        assertEquals(listOf(File(root, "active/overlay.apk")), injected)
        assertEquals(1, LabOverlay.failedStarts(root))
    }

    @Test fun anInstalledAppImagePausesTheBuildUntilARecompile() {
        val oat = install()
        val image = image(oat)
        oat.setReadable(false)
        stage("active")
        LabOverlay.load(app, mainProcess = true)
        assertNull(LabOverlay.active)
        assertEquals(LabOverlay.SKIPPED_APP_IMAGE, LabOverlay.skipped)
        assertTrue(LabOverlay.needsRecompile(app))
        assertEquals(0, LabOverlay.failedStarts(root))

        image.delete()
        LabOverlay.load(app, mainProcess = true)
        assertFalse(LabOverlay.needsRecompile(app))
        assertNotNull(LabOverlay.active)
    }

    @Test fun artsOwnAppImageIsRemovedAndTheNextStartLoadsTheBuild() {
        install()
        image(runtimeImages)
        stage("active")
        LabOverlay.load(app, mainProcess = true)
        assertNull(LabOverlay.active)
        assertEquals(LabOverlay.SKIPPED_APP_IMAGE, LabOverlay.skipped)
        assertFalse(LabOverlay.needsRecompile(app))
        assertTrue("a plain file keeps ART from writing another image", runtimeImages.isFile)

        LabOverlay.load(app, mainProcess = true)
        assertNotNull(LabOverlay.active)
        assertTrue(runtimeImages.isFile)
    }

    @Test fun anAppImageInMemoryPausesTheBuildAfterItsFileIsGone() {
        val oat = install()
        stage("active")
        for (mapped in listOf("$oat/arm64/base.art", "[anon:dalvik-$oat/arm64/base.art]",
            "/data/user/0/com.droiddeck.launcher/cache/oat_primary/arm64/base.art (deleted)",
            "[anon:dalvik-/data/user/0/com.droiddeck.launcher/cache/oat_primary/arm64/base.art]")) {
            maps(mapped)
            LabOverlay.load(app, mainProcess = true)
            assertEquals(mapped, LabOverlay.SKIPPED_APP_IMAGE, LabOverlay.skipped)
        }
    }

    @Test fun otherImagesDoNotPauseTheBuild() {
        val oat = install()
        maps("[anon:dalvik-/system/framework/arm64/boot.art]", "/apex/com.android.art/javalib/arm64/boot.oat",
            "/data/app/~~x==/com.google.android.webview-y==/oat/arm64/base.art", "$oat/arm64/base.odex")
        stage("active")
        LabOverlay.load(app, mainProcess = true)
        assertNotNull(LabOverlay.active)
    }

    @Test fun artMayWriteItsImageAgainOnceNoBuildIsLeft() {
        runtimeImages.parentFile!!.mkdirs()
        runtimeImages.createNewFile()
        val waiting = stage("next")
        LabOverlay.load(app, mainProcess = false)
        assertTrue(runtimeImages.isFile)

        waiting.deleteRecursively()
        val image = image(File(app.dataDir, "cache/other"))
        LabOverlay.load(app, mainProcess = true)
        assertFalse(runtimeImages.exists())
        assertTrue(image.isFile)
    }

    @Test fun artMayWriteItsImageAgainOnceTheLastBuildIsTurnedOff() {
        for (stageRefused in listOf({ stage("active", commit = "other"); Unit },
            { stage("active"); File(root, "starts").writeText("2") })) {
            stageRefused()
            runtimeImages.parentFile!!.mkdirs()
            runtimeImages.writeText("")
            LabOverlay.load(app, mainProcess = true)
            assertNull(LabOverlay.active)
            assertFalse(runtimeImages.exists())
        }
    }

    @Test fun anAppImageStaysWithoutALabBuild() {
        val image = image(runtimeImages)
        LabOverlay.load(app, mainProcess = true)
        assertTrue(image.isFile)
        assertNull(LabOverlay.skipped)
    }

    @Test fun aStagedBuildIsPromotedAtStart() {
        stage("next")
        File(root, "starts").writeText("2")
        LabOverlay.load(app, mainProcess = true)
        assertFalse(File(root, "next").exists())
        assertNotNull(LabOverlay.active)
        assertEquals(1, LabOverlay.failedStarts(root))
    }

    @Test fun aBuildForAnotherInstallIsTurnedOff() {
        stage("active", commit = "0000000")
        LabOverlay.load(app, mainProcess = true)
        assertNull(LabOverlay.active)
        assertTrue(injected.isEmpty())
        assertFalse(File(root, "active").exists())
        assertEquals("OTHER_INSTALL", File(root, "last-off-reason").readText())
    }

    @Test fun aBuildForAnEarlierInstallOfTheSameCommitIsTurnedOff() {
        stage("active", apk = "/data/app/old/base.apk")
        LabOverlay.load(app, mainProcess = true)
        assertNull(LabOverlay.active)
        assertEquals("OTHER_INSTALL", File(root, "last-off-reason").readText())
    }

    @Test fun aBuildThatKeepsFailingToStartIsTurnedOff() {
        stage("active")
        File(root, "starts").writeText("2")
        LabOverlay.load(app, mainProcess = true)
        assertNull(LabOverlay.active)
        assertEquals("DID_NOT_START", File(root, "last-off-reason").readText())
    }

    @Test fun otherProcessesLoadWithoutCountingStarts() {
        stage("active")
        LabOverlay.load(app, mainProcess = false)
        assertNotNull(LabOverlay.active)
        assertEquals(0, LabOverlay.failedStarts(root))
    }

    @Test fun noBuildMeansNothingIsLoaded() {
        LabOverlay.load(app, mainProcess = true)
        assertNull(LabOverlay.active)
        assertTrue(injected.isEmpty())
        assertFalse(LabOverlay.promoted)
    }

    @Test fun aNewBuildKeepsTheOneItReplaces() {
        stage("active")
        stage("next")
        LabOverlay.load(app, mainProcess = true)
        assertTrue(LabOverlay.promoted)
        val saved = LabOverlay.saved(app).single()
        assertEquals(LabOverlay.Reason.REPLACED, saved.reason)
        assertTrue(saved.usable)
    }

    @Test fun aRefusedBuildIsKeptButNotUsable() {
        stage("active", commit = "0000000")
        LabOverlay.load(app, mainProcess = true)
        val saved = LabOverlay.saved(app).single()
        assertEquals(LabOverlay.Reason.OTHER_INSTALL, saved.reason)
        assertFalse(saved.usable)
    }

    @Test fun aKeptBuildCanBeStagedAgain() {
        stage("active", commit = "0000000")
        LabOverlay.load(app, mainProcess = true)
        stage("active")
        LabOverlay.archive(root, File(root, "active"), LabOverlay.Reason.TURNED_OFF)
        val usable = LabOverlay.saved(app).first { it.usable }
        LabOverlay.stage(app, usable)
        assertNotNull(LabOverlay.pending(app))
        assertEquals(1, LabOverlay.saved(app).size)
        LabOverlay.load(app, mainProcess = true)
        assertTrue(LabOverlay.promoted)
        assertNotNull(LabOverlay.active)
    }

    @Test fun stagingAKeptBuildKeepsTheOneThatWasWaiting() {
        stage("builds/1")
        stage("next")
        File(root, "next/overlay.json").writeText("""{"label":"feat/y @ def5678","baseCommit":"${BuildConfig.SOURCE_COMMIT}","baseApk":"${app.applicationInfo.sourceDir}"}""")
        LabOverlay.stage(app, LabOverlay.saved(app).single())
        assertEquals("feat/x @ abc1234", LabOverlay.pending(app)?.label)
        val kept = LabOverlay.saved(app).single()
        assertEquals("feat/y @ def5678", kept.info?.label)
        assertEquals(LabOverlay.Reason.REPLACED, kept.reason)
    }

    @Test fun onlyTheNewestBuildsAreKept() {
        repeat(15) {
            stage("active")
            LabOverlay.archive(root, File(root, "active"), LabOverlay.Reason.TURNED_OFF)
        }
        assertEquals(12, LabOverlay.saved(app).size)
    }
}
