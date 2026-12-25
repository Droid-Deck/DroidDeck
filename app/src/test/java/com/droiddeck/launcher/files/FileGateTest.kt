package com.droiddeck.launcher.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileGateTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun `another app's closed folder is not opened for a sender`() {
        val closed = object : File("closed") { override fun isDirectory() = true; override fun list(): Array<String>? = null }
        val open = object : File("open") { override fun isDirectory() = true; override fun list(): Array<String> = emptyArray() }
        assertEquals(FileFault.NO_ACCESS, FileFault.of(runCatching { FileGate.refuseClosed(closed) { true } }.exceptionOrNull()!!))
        FileGate.refuseClosed(open) { true }
        FileGate.refuseClosed(closed) { false }
    }

    @Test fun `files sent as plain paths are ignored, because this app can read more than the sender`() {
        val own = Uri.fromFile(File(context.filesDir, "account.json"))
        val fine = Uri.parse("content://com.example.photos/1")
        assertTrue(FileGate.incoming(context, Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, own)).isEmpty())
        assertEquals(listOf(fine), FileGate.incoming(context, Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(own, fine))))
    }

    @Test fun `another app cannot open this app's own files by path`() {
        val own = File(context.filesDir, "account.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val opened = runCatching { FileGate.resolve(context, Uri.fromFile(own)) }
        assertEquals(FileFault.NO_ACCESS, FileFault.of(opened.exceptionOrNull()!!))
    }

    @Test fun `another app cannot reach private files through this app's own providers`() {
        for (authority in listOf("files", "documents", "logs", "agent").map { context.packageName + "." + it } + ("0@" + context.packageName + ".files")) {
            val uri = Uri.parse("content://" + authority + "/files/data/account.json")
            assertTrue(FileGate.incoming(context, Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri)).isEmpty())
            assertEquals(FileFault.NO_ACCESS, FileFault.of(runCatching { FileGate.resolve(context, uri) }.exceptionOrNull()!!))
        }
    }

    @Test fun `system folder links become paths`() {
        val base = "content://com.android.externalstorage.documents/"
        assertEquals("/storage/emulated/0/Download/ROMs", FileGate.path(Uri.parse(base + "document/primary%3ADownload%2FROMs")))
        assertEquals("/storage/1234-5678/Games", FileGate.path(Uri.parse(base + "tree/1234-5678%3AGames")))
        assertEquals("/storage/emulated/0/Download/a.zip", FileGate.path(Uri.parse(base + "tree/primary%3ADownload/document/primary%3ADownload%2Fa.zip")))
        assertNull(FileGate.path(Uri.parse("content://com.example.photos/document/primary%3ADownload")))
    }

    @Test fun `an app that asks for pictures is only offered pictures`() {
        val pictures = PickRequest(false, emptyList(), null, listOf("image/*")) {}
        assertTrue(pictures.accepts("Shot.PNG"))
        assertFalse(pictures.accepts("notes.txt"))
        assertTrue(PickRequest(false, emptyList(), null, listOf("*/*")) {}.accepts("notes.txt"))
        assertTrue(PickRequest(false, listOf("zip"), null) {}.accepts("mods.zip"))
        assertFalse(PickRequest(false, listOf("zip"), null) {}.accepts("mods.txt"))
    }

    @Test fun `a file from another app stops before it fills the storage`() {
        val copy = File(context.cacheDir, "copy")
        val gigabyte = 1024L * 1024 * 1024
        assertEquals("small", FileGate.keep("small".byteInputStream(), copy, -1) { gigabyte }.readText())
        assertEquals(FileFault.NO_SPACE, FileFault.of(runCatching { FileGate.keep("x".byteInputStream(), copy, 2 * gigabyte) { gigabyte } }.exceptionOrNull()!!))
        var left = gigabyte
        val endless = object : java.io.InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { left -= 64L * 1024 * 1024; return len }
        }
        assertEquals(FileFault.NO_SPACE, FileFault.of(runCatching { FileGate.keep(endless, copy, -1) { left } }.exceptionOrNull()!!))
    }

    @Test fun `leaving stops a copy that is still coming in`() {
        val copy = File(context.cacheDir, "left")
        var reads = 0
        val endless = object : java.io.InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { reads++; return len }
        }
        val end = runCatching { FileGate.keep(endless, copy, -1, { reads >= 3 }) { Long.MAX_VALUE } }
        assertTrue(end.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals(3, reads)
    }

    @Test fun `an archive kept under another name is still opened as one`() {
        assertFalse(FileGate.opensAlike("mods.zip", File("/storage/emulated/0/Download/blob.bin")))
        assertTrue(FileGate.opensAlike("mods.zip", File("/storage/emulated/0/Download/1.zip")))
        assertFalse(FileGate.opensAlike("mods.tar.gz", File("/storage/emulated/0/Download/blob.gz")))
        assertTrue(FileGate.opensAlike("mods.tar.gz", File("/storage/emulated/0/Download/blob.tgz")))
        assertTrue(FileGate.opensAlike("notes.txt", File("/storage/emulated/0/Download/blob.bin")))
    }

    @Test fun `archives can be looked into for anything but a program`() {
        fun shows(name: String, folders: Boolean, vararg extensions: String) =
            PickRequest(folders, extensions.toList(), null) {}.shows(FileEntry(File("/d/$name"), name, false, 1, 1))
        assertTrue(shows("covers.zip", false, "png"))
        assertFalse(shows("notes.txt", false, "png"))
        assertFalse(shows("game.zip", false, "exe"))
        assertFalse(shows("game.zip", true))
        assertFalse(PickRequest(false, listOf("png"), null) {}.accepts("covers.zip"))
    }

    @Test fun `copies of files kept elsewhere are told apart, so the editor does not save into them`() {
        val opened = OpenedCopies.folder(File(context.cacheDir, OpenedCopies.HOME))
        assertTrue(OpenedCopies.isCopy(context, File(opened, "deep/notes.txt")))
        assertFalse(OpenedCopies.isCopy(context, File(context.filesDir, "opened/notes.txt")))
        assertFalse(OpenedCopies.isCopy(context, File(context.cacheDir, "notes.txt")))
    }
}
