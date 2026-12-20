package com.droiddeck.launcher.session

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SessionFilesXrTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun bothClockReadersMustHaveBeenStagedFromTheRunningApk() {
        val app = RuntimeEnvironment.getApplication()
        val root = folder.root
        val apk = File(app.applicationInfo.sourceDir)
        val identity = "${apk.path} ${apk.length()} ${apk.lastModified()}"
        val ledger = File(root, "usr/local/.droiddeck-staged")
        fun stage(name: String): String {
            val path = "usr/local/lib/droiddeck-vr/$name"
            val file = File(root, path)
            file.parentFile!!.mkdirs()
            file.writeText(name)
            return "$path\t${file.length()} ${file.lastModified()} ${file.canExecute()}"
        }
        val driver = stage("droiddeck/bin/linuxarm64/driver_droiddeck.so")
        val layer = stage("layer/libVkLayer_droiddeck_vr.so")
        for (missing in listOf("$identity\n$driver", "$identity\n$layer", "old\n$driver\n$layer")) {
            ledger.writeText(missing)
            assertFalse(SessionFiles.xrGuestReady(app, root))
        }
        ledger.writeText("$identity\n$driver\n$layer")
        assertTrue(SessionFiles.xrGuestReady(app, root))
        File(root, "usr/local/lib/droiddeck-vr/layer/libVkLayer_droiddeck_vr.so").appendText("changed")
        assertFalse(SessionFiles.xrGuestReady(app, root))
    }
}
