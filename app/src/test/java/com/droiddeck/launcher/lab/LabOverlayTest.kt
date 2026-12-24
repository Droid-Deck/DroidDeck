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
    private lateinit var install: File
    private lateinit var images: File
    private val injected = mutableListOf<File>()
    private val originalInject = LabOverlay.injectDex
    private val originalResources = LabOverlay.openResources

    @Before fun prepare() {
        app = RuntimeEnvironment.getApplication()
        install = File(app.filesDir, "install").apply { deleteRecursively(); mkdirs() }
        images = File(app.cacheDir, "oat_primary").apply { deleteRecursively() }
        app.applicationInfo.sourceDir = File(install, "base.apk").path
        app.applicationInfo.nativeLibraryDir = File(install, "lib/arm64").path
        root = LabOverlay.root(app).apply { deleteRecursively(); mkdirs() }
        LabOverlay.injectDex = { _, apk -> injected += apk }
        LabOverlay.openResources = { null }
    }

    @After fun restore() {
        LabOverlay.injectDex = originalInject
        LabOverlay.openResources = originalResources
        root.deleteRecursively()
        install.deleteRecursively()
        images.deleteRecursively()
    }

    private fun image(oat: File) = File(oat, "arm64/base.art").apply {
        parentFile!!.mkdirs()
        writeText("art")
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

    @Test fun anInstalledAppImagePausesTheBuildEvenWhereItsFolderCannotBeListed() {
        stage("active")
        val oat = File(install, "oat")
        image(oat)
        assertTrue(oat.setReadable(false))
        LabOverlay.load(app, mainProcess = true)
        oat.setReadable(true)
        assertNull(LabOverlay.active)
        assertEquals(LabOverlay.SKIPPED_APP_IMAGE, LabOverlay.skipped)
        assertEquals(emptyList<File>(), injected)
        assertTrue(LabOverlay.needsRecompile(app))
    }

    @Test fun aRuntimeAppImagePausesTheBuildAndNeedsNoRecompile() {
        stage("active")
        val image = image(images)
        LabOverlay.load(app, mainProcess = true)
        assertNull(LabOverlay.active)
        assertEquals(LabOverlay.SKIPPED_APP_IMAGE, LabOverlay.skipped)
        assertFalse(LabOverlay.needsRecompile(app))
        assertTrue(image.isFile)
        LabOverlay.preventRuntimeImage(app)
        LabOverlay.load(app, mainProcess = true)
        assertNotNull(LabOverlay.active)
    }

    @Test fun noRuntimeAppImageCanBeWrittenWhileABuildIsInUse() {
        stage("active")
        LabOverlay.load(app, mainProcess = true)
        assertNotNull(LabOverlay.active)
        assertTrue(images.isFile)
        File(root, "active").deleteRecursively()
        LabOverlay.load(app, mainProcess = true)
        assertFalse(images.exists())
    }

    @Test fun aRuntimeAppImageStaysWithoutABuild() {
        val image = image(images)
        LabOverlay.load(app, mainProcess = true)
        assertTrue(image.isFile)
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
