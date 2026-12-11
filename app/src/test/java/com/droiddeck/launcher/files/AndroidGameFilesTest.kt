package com.droiddeck.launcher.files

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidGameFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun intentGrantsOnlyReadOfDroidDeckDocument() {
        val uri = Uri.parse("content://com.droiddeck.launcher.documents/document/a-game")
        val intent = AndroidGameFiles.viewIntent(uri, grantRead = true)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, intent.type)
        assertEquals(uri, intent.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
    }

    @Test fun handoffToSharedStorageDoesNotGrantPermissionsWeDoNotOwn() {
        val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "1234-5678:Games/A Game")
        assertEquals(0, AndroidGameFiles.viewIntent(uri, grantRead = false).flags)
    }

    @Test fun sharedFoldersUseExactPrimaryAndSdDocumentIds() {
        val root = tmp.newFolder("volume")
        val game = File(root, "Games/A Game").apply { mkdirs() }
        assertEquals("primary:Games/A Game", AndroidGameFiles.sharedDocumentId(root, game, "primary"))
        assertEquals("1234-5678:Games/A Game", AndroidGameFiles.sharedDocumentId(root, game, "1234-5678"))
    }

    @Test fun privateSdFoldersAndEscapesStayInDroidDeck() {
        val root = tmp.newFolder("volume")
        val outside = tmp.newFolder("outside")
        val link = Files.createSymbolicLink(root.toPath().resolve("Escape"), outside.toPath()).toFile()
        for (path in listOf("Android/data", "android/OBB", "Android/sandbox")) {
            val game = File(root, "$path/com.droiddeck.launcher/files/Game").apply { mkdirs() }
            assertNull(AndroidGameFiles.sharedDocumentId(root, game, "1234-5678"))
        }
        for (dir in listOf(root, outside, link)) assertNull(AndroidGameFiles.sharedDocumentId(root, dir, "1234-5678"))
    }
}
