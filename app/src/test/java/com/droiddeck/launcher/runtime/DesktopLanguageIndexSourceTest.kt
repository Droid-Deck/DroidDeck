package com.droiddeck.launcher.runtime

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.Downloader
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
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
@Config(sdk = [33], application = Application::class)
class DesktopLanguageIndexSourceTest {
    private val base = "https://github.com/Droid-Deck/desktop/releases/download/t/"
    private val tunnels = CopyOnWriteArrayList<String>()
    private lateinit var context: Context
    private lateinit var proxy: ServerSocket

    @Before fun setUp() {
        proxy = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        Thread {
            try {
                while (!proxy.isClosed) {
                    proxy.accept().use { socket ->
                        val line = socket.getInputStream().bufferedReader().readLine() ?: return@use
                        tunnels += line.removePrefix("CONNECT ").substringBefore(':')
                        socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        context = ApplicationProvider.getApplicationContext()
        DownloadSource.init(context)
        DownloadSource.setMode(context, DownloadSource.MODE_MIRROR)
    }

    private fun tunnelsDuring(block: () -> Unit): List<String> {
        // Observe only this synchronous fetch, not downloads still running on another thread.
        val caller = Thread.currentThread()
        val previous = ProxySelector.getDefault()
        val local = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.localPort))
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = if (Thread.currentThread() === caller) {
                listOf(local)
            } else {
                previous?.select(uri) ?: listOf(Proxy.NO_PROXY)
            }

            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {
                if (Thread.currentThread() !== caller) previous?.connectFailed(uri, sa, ioe)
            }
        })
        tunnels.clear()
        try {
            block()
        } finally {
            ProxySelector.setDefault(previous)
        }
        return tunnels.toList()
    }

    @After fun tearDown() {
        DownloadSource.setMode(context, DownloadSource.MODE_AUTO)
        proxy.close()
    }

    @Test fun mirrorModeWouldOtherwiseSendTheIndexThroughAMirror() {
        val seen = tunnelsDuring { Downloader.downloadString(base + "desktop-kde.i18n.txt") }
        assertTrue(seen.toString(), seen.any { host -> DownloadSource.MIRRORS.any { it.host == host } })
    }

    @Test fun indexIsFetchedOnlyFromGithubInMirrorMode() {
        val seen = tunnelsDuring { assertNull(DesktopLanguage.fetchIndex(base, "desktop-kde")) }
        assertEquals(listOf("github.com"), seen)
    }
}
