package com.droiddeck.launcher.session

import android.content.ContextWrapper
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.core.AddonPack
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SessionFilesVrStageTest {
    private val dir = Files.createTempDirectory("session-files-vr").toFile()
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir() = File(dir, "files").apply { mkdirs() }
        override fun getCacheDir() = File(dir, "cache").apply { mkdirs() }
    }

    @After fun cleanup() {
        dir.deleteRecursively()
    }

    @Test fun stageVrPreservesNonVrLedgerReceipts() {
        val root = File(dir, "rootfs").apply { mkdirs() }
        val apk = File(context.applicationInfo.sourceDir)
        val identity = "${apk.path} ${apk.length()} ${apk.lastModified()}"
        val maliReceipt = "usr/local/lib/droiddeck-x11-mesa-26.0.8/libgallium-26.0.8.so\t123 456 true"
        val ledger = File(root, "usr/local/.droiddeck-staged").apply {
            parentFile!!.mkdirs()
            writeText("$identity\n$maliReceipt")
        }

        val vrVersion = BuildConfig.PACK_VR_SHA256.ifEmpty { "test" }
        val vrDir = File(context.filesDir, "addons/vr/$vrVersion").apply { mkdirs() }
        val driver = File(vrDir, "droiddeck/bin/linuxarm64/driver_droiddeck.so").apply {
            parentFile!!.mkdirs()
            writeText("vr-driver")
        }
        File(vrDir, "layer/libVkLayer_droiddeck_vr.so").apply {
            parentFile!!.mkdirs()
            writeText("vr-layer")
        }
        File(vrDir, AddonPack.COMPLETE).writeText(vrVersion)

        SessionFiles.stageVr(context, root)

        val stagedDriver = File(root, "usr/local/lib/droiddeck-vr/droiddeck/bin/linuxarm64/driver_droiddeck.so")
        assertTrue(stagedDriver.isFile)
        assertEquals(driver.readText(), stagedDriver.readText())
        val lines = ledger.readLines()
        assertEquals(identity, lines.first())
        assertTrue("non-VR Mali receipt must survive partial VR staging", maliReceipt in lines)
        assertTrue(lines.any { it.startsWith("usr/local/lib/droiddeck-vr/droiddeck/bin/linuxarm64/driver_droiddeck.so\t") })
    }
}
