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
        fun stage(path: String): String {
            val file = File(root, path)
            file.parentFile!!.mkdirs()
            file.writeText(path)
            return "$path\t${file.length()} ${file.lastModified()} ${file.canExecute()}"
        }
        val driver = stage("usr/local/lib/droiddeck-vr/droiddeck/bin/linuxarm64/driver_droiddeck.so")
        val layer = stage("usr/local/lib/droiddeck-vr/layer/libVkLayer_droiddeck_vr.so")
        val scripts = listOf("droiddeck-agent", "droiddeck-steamvr", "droiddeck-steamvr-settings")
            .map { stage("usr/local/bin/$it") }.joinToString("\n")
        ledger.writeText("$identity\n$scripts")
        assertTrue(SessionFiles.xrGuestReady(app, root, requireClockReaders = false))
        for (missing in listOf("$identity\n$scripts\n$driver", "$identity\n$scripts\n$layer", "old\n$scripts\n$driver\n$layer")) {
            ledger.writeText(missing)
            assertFalse(SessionFiles.xrGuestReady(app, root))
        }
        ledger.writeText("$identity\n$scripts\n$driver\n$layer")
        assertTrue(SessionFiles.xrGuestReady(app, root))
        val helper = File(root, "usr/local/bin/droiddeck-steamvr")
        helper.appendText("old")
        val request = File(root, "xr-request").apply { writeText("100") }
        fun poll(retry: Long? = null) = QuestSteamVrLaunch.claimRequest(root, retry, ready = {
            SessionFiles.xrGuestReady(app, root, requireClockReaders = false)
        })
        assertTrue(poll() == null)
        assertFalse(request.exists())
        val retry = QuestSteamVrLaunch.takeRetryOffer(root)
        assertTrue(retry == 100L)
        assertFalse(SessionFiles.xrGuestReady(app, root, requireClockReaders = false))
        assertFalse(SessionFiles.xrGuestReady(app, root))
        ledger.writeText("$identity\n$scripts\n$driver\n$layer\n" + stage("usr/local/bin/droiddeck-steamvr"))
        assertTrue(SessionFiles.xrGuestReady(app, root))
        assertTrue(poll() == null)
        assertTrue(poll(retry) == 100L)
        assertFalse(request.exists())
        File(root, "usr/local/lib/droiddeck-vr/layer/libVkLayer_droiddeck_vr.so").appendText("changed")
        assertFalse(SessionFiles.xrGuestReady(app, root))
    }
}
