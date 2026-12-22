package com.droiddeck.launcher.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.FileUtils
import java.io.File
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DesktopLanguagePackSourceTest {
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var context: Context
    private lateinit var server: ServerSocket
    private lateinit var root: File

    @Before fun setUp() {
        server = ServerSocket(0)
        Thread {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        val line = reader.readLine() ?: return@use
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        requests += line.split(' ')[1]
                        socket.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        context = ApplicationProvider.getApplicationContext()
        DownloadSource.init(context)
        root = LinuxRuntime.rootDir(context)
        val url = "http://127.0.0.1:${server.localPort}/ubuntu-r2/ubuntu-r2-desktop.tar.zst"
        File(root, DesktopPack.INFO).apply { parentFile?.mkdirs() }
            .writeText("""{"tag":"ubuntu-r2-desktop","url":"$url","sha256":"00","size":5}""")
        File(root, "usr/bin/kwin_wayland").apply { parentFile?.mkdirs() }.writeText("kwin")
        File(root, ".droiddeck-pkg-${DesktopCatalog.DESKTOP_ID}").writeText("ubuntu-r2-desktop")
    }

    @After fun tearDown() {
        server.close()
        FileUtils.delete(root)
    }

    @Test fun packedDesktopTakesItsLanguagesFromItsOwnRelease() {
        assertFalse(DesktopLanguage.ensure(context, Locale.forLanguageTag("zh-CN")))
        assertEquals(listOf("/ubuntu-r2/ubuntu-r2-desktop.i18n.txt"), requests.toList())
    }

    @Test fun englishFetchesNothing() {
        assertTrue(DesktopLanguage.ensure(context, Locale.forLanguageTag("en-US")))
        assertTrue(requests.isEmpty())
    }
}
