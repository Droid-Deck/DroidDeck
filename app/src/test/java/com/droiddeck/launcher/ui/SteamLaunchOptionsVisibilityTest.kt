package com.droiddeck.launcher.ui

import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.Store
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SteamLaunchOptionsVisibilityTest {
    private fun game(library: String = "main", source: String = Library.SOURCE_STEAM, files: File? = File("/games/test")) =
        Library.SteamGame(42, "Test game", null, library, source = source, gameFiles = files)

    @Test fun nativeSteamGamesExposeLaunchOptionsOutsideShortcutPicking() {
        assertTrue(canEditSteamLaunchOptions(game(), shortcutPicker = false))
    }

    @Test fun pickerAddedAndStoreGamesDoNotExposeSteamLaunchOptions() {
        assertFalse(canEditSteamLaunchOptions(game(), shortcutPicker = true))
        assertFalse(canEditSteamLaunchOptions(game(library = Library.ADDED), shortcutPicker = false))
        assertFalse(canEditSteamLaunchOptions(game(source = "gog"), shortcutPicker = false))
    }

    @Test fun directLaunchStoreGamesExposeStoreLaunchOptionsOutsideShortcutPicking() {
        for (store in listOf(Store.GOG, Store.EPIC, Store.EA, Store.XBOX, Store.ITCH, Store.AMAZON, Store.GAMEJOLT, Store.HUMBLE)) {
            assertTrue(store.id, canEditStoreLaunchOptions(game(library = Library.ADDED, source = store.id), shortcutPicker = false))
            assertFalse(store.id, canEditStoreLaunchOptions(game(library = Library.ADDED, source = store.id), shortcutPicker = true))
        }
    }

    @Test fun launcherBackedStoresPlainAddedAndMissingFolderDoNotExposeStoreLaunchOptions() {
        for (store in listOf(Store.UBISOFT, Store.ROCKSTAR, Store.BATTLENET, Store.STEAM)) {
            assertFalse(store.id, canEditStoreLaunchOptions(game(library = Library.ADDED, source = store.id), shortcutPicker = false))
        }
        assertFalse(canEditStoreLaunchOptions(game(library = Library.ADDED, source = Library.ADDED), shortcutPicker = false))
        assertFalse(canEditStoreLaunchOptions(game(library = Library.ADDED, source = Store.GOG.id, files = null), shortcutPicker = false))
    }
}
