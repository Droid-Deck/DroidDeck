package com.droiddeck.launcher.session

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

class DeniedAppImageTest {
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout(10, TimeUnit.SECONDS)

    @Test fun theImageIsWhereTheNoticeLeads() {
        val notice = File(folder.root, "appimage-denied-1-1.notice")
        Files.createSymbolicLink(notice.toPath(), Paths.get("/root/Games/My App.AppImage"))
        assertEquals("/root/Games/My App.AppImage", SessionService.deniedAppImage(notice))
    }

    @Test fun aLongNameLeavesRoomForTheReason() {
        assertEquals("My App.AppImage", SessionService.toastName("/root/Games/My App.AppImage"))
        assertEquals("A .AppImage", SessionService.toastName("/root/A\n\r\n\u2028.AppImage"))
        assertEquals("A-very-long…h64.AppImage", SessionService.toastName("/root/A-very-long-name-1.2.3-aarch64.AppImage"))
        assertEquals("123.AppImage", SessionService.toastName("0123456789\uD83D\uDE00-long-name-123.AppImage").substringAfter('…'))
        assertEquals("0123456789", SessionService.toastName("0123456789\uD83D\uDE00-long-name-123.AppImage").substringBefore('…'))
    }

    @Test fun anythingElseIsNoNoticeAndIsNotWaitedFor() {
        val fifo = File(folder.root, "fifo")
        assertEquals(0, ProcessBuilder("mkfifo", fifo.path).start().waitFor())
        assertNull(SessionService.deniedAppImage(fifo))
        assertNull(SessionService.deniedAppImage(folder.newFile()))
        assertNull(SessionService.deniedAppImage(File(folder.root, "missing")))
    }
}
