package com.droiddeck.launcher.session

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpscaleComponentNpuIntegrityTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun sameSizeCorruptNpuRuntimeIsNotReady() {
        val file = tmp.newFile("libQnnHtp.so")
        val trusted = "trusted qnn library"
        file.writeText(trusted)
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(trusted.toByteArray()).joinToString("") { "%02x".format(it) }
        val data = UpscaleComponent.DataFile(
            UpscaleComponent.Group.NPU, file.name, "", expected, trusted.length.toLong()
        )

        assertTrue(UpscaleComponent.dataFileReady(file, data))
        file.writeText("trusteD qnn library")
        assertEquals(trusted.length.toLong(), file.length())
        assertFalse(UpscaleComponent.dataFileReady(file, data))
    }
}
