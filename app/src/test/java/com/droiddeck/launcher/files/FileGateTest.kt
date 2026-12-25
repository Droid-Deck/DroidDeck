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
}
