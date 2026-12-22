package com.droiddeck.launcher.runtime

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
@Config(sdk = [34], manifest = Config.NONE)
class LinuxRuntimeSharedStorageTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun enabledSharedStorageHasBothPaths() {
        val context = RuntimeEnvironment.getApplication()
        val storage = files.newFolder("device-storage")
        val guest = "${storage.path}:/root/Storage"
        val alias = "${storage.path}:/sdcard"
        val binds = LinuxRuntime.binds(context, null, null, storage, listOf(guest))

        assertTrue(storage.path in binds)
        assertTrue(binds.indexOf(guest) in 0 until binds.indexOf(alias))
    }

    @Test fun disabledOrMissingStorageDoesNotCreateTheAlias() {
        val context = RuntimeEnvironment.getApplication()
        val folder = files.newFolder("selected-folder")
        val selected = "${folder.path}:/root/Selected"
        for (storage in listOf(null, File(folder, "missing"))) {
            val binds = LinuxRuntime.binds(context, null, null, storage, listOf(selected))
            assertTrue(selected in binds)
            assertFalse(binds.any { it == "/sdcard" || it.endsWith(":/sdcard") })
        }
    }
}
