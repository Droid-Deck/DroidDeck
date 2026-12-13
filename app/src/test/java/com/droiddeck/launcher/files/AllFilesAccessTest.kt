package com.droiddeck.launcher.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AllFilesAccessTest {
    @Test
    fun androidTenAndOlderNeverAsks() {
        assertFalse(AllFilesAccess.missing(sdk = 29) { false })
    }

    @Test
    fun androidElevenAsksUntilGranted() {
        assertTrue(AllFilesAccess.missing(sdk = 30) { false })
        assertFalse(AllFilesAccess.missing(sdk = 30) { true })
    }

    @Test
    fun newerAndroidAsksUntilGranted() {
        assertTrue(AllFilesAccess.missing(sdk = 35) { false })
        assertFalse(AllFilesAccess.missing(sdk = 35) { true })
    }

    @Test
    fun onlySharedStorageNeedsIt() {
        assertTrue(AllFilesAccess.covers("/storage/emulated/0"))
        assertTrue(AllFilesAccess.covers("/storage/1A2B-3C4D/Games"))
        assertTrue(AllFilesAccess.covers("/sdcard/Download"))
        assertFalse(AllFilesAccess.covers("/storage/emulated/0/Android/data"))
        assertFalse(AllFilesAccess.covers("/storage/1A2B-3C4D/Android/obb"))
        assertTrue(AllFilesAccess.covers("/storage/emulated/0/Android"))
        assertTrue(AllFilesAccess.covers("/storage/emulated/0/Android/database"))
        assertTrue(AllFilesAccess.covers("/storage/emulated/0/Download/Android/data"))
        assertTrue(AllFilesAccess.covers("/storage/1A2B-3C4D/Games/Android/obb/x"))
        assertFalse(AllFilesAccess.covers("/storage/emulated/0/Android/data/com.droiddeck.launcher/files"))
        assertFalse(AllFilesAccess.covers("/storage/1A2B-3C4D/Android/obb/com.droiddeck.launcher"))
        assertFalse(AllFilesAccess.covers("/data/user/0/com.droiddeck.launcher/files"))
    }

    @Test
    fun thePrimaryStorageRootCountsAsSharedStorageWhereverItIsMounted() {
        assertTrue(AllFilesAccess.covers("/mnt/user/0/primary/Download", primary = "/mnt/user/0/primary"))
        assertFalse(AllFilesAccess.covers("/mnt/user/0/primary/Android/data/x", primary = "/mnt/user/0/primary/"))
        assertFalse(AllFilesAccess.covers("/mnt/user/0/primaryish", primary = "/mnt/user/0/primary"))
        assertFalse(AllFilesAccess.covers("/mnt/media_rw/1A2B-3C4D/Games", primary = null))
        assertFalse(AllFilesAccess.covers("/mnt/media_rw/1A2B-3C4D/Games", primary = ""))
    }

    @Test
    fun stateNamesWhatTheReportShows() {
        assertEquals("not needed", AllFilesAccess.state(sdk = 29) { false })
        assertEquals("missing", AllFilesAccess.state(sdk = 34) { false })
        assertEquals("granted", AllFilesAccess.state(sdk = 34) { true })
    }

    @Test
    fun sharedStorageMayHideFilesOnlyWithoutAccess() {
        assertTrue(AllFilesAccess.mayHideFilesIn("/storage/emulated/0", sdk = 34) { false })
        assertTrue(AllFilesAccess.mayHideFilesIn("/storage/1A2B-3C4D/Games", sdk = 34) { false })
        assertFalse(AllFilesAccess.mayHideFilesIn("/storage/emulated/0", sdk = 34) { true })
        assertFalse(AllFilesAccess.mayHideFilesIn("/storage/emulated/0", sdk = 29) { false })
    }

    @Test
    fun appFoldersAndPrivateStorageNeverHideFiles() {
        assertFalse(AllFilesAccess.mayHideFilesIn("/storage/emulated/0/Android/data/com.droiddeck.launcher/files", sdk = 34) { false })
        assertFalse(AllFilesAccess.mayHideFilesIn("/data/user/0/com.droiddeck.launcher/files/Games", sdk = 34) { false })
        assertFalse(AllFilesAccess.mayHideFilesIn("/mnt/media_rw/1A2B-3C4D", sdk = 34) { false })
    }
}
