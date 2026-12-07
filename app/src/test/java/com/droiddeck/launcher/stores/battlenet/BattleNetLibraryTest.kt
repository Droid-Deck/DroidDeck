package com.droiddeck.launcher.stores.battlenet

import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BattleNetLibraryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aMissingLibraryLeavesBattleNetsInstallFolderAlone() {
        SessionPrefs.setGameStorage(app, "/storage/0000-0000/Games", "SD card")
        assertTrue(BattleNetClient.library(app).isEmpty())
    }

    @Test fun anAttachedLibraryIsHandedToBattleNet() {
        SessionPrefs.setGameStorage(app, tmp.newFolder("card").path, "SD card")
        assertEquals("--library", BattleNetClient.library(app).firstOrNull())
    }

    @Test fun internalStorageIsHandedToBattleNetWhenItIsTheChoice() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        assertEquals("--library", BattleNetClient.library(app).firstOrNull())
    }
}
