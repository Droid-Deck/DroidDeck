package com.droiddeck.launcher.stores.steam

import android.app.Application
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SteamBackendCatalogTest {
    @Test fun steamHasOneStoreIdentityAndResolvesThePreviousBetaId() {
        assertEquals(1, Store.entries.count { it.id == Store.STEAM.id })
        assertSame(Store.STEAM, Store.byId("steam-account"))
    }

    @Test fun ownedAndSteamClientLibrariesAreCombinedWithoutDuplicateApps() {
        val owned = CatalogItem(Store.STEAM, "620", "Portal 2", "owned-hero")
        val ownedOnly = CatalogItem(Store.STEAM, "550", "A game owned on Steam", "owned-only-hero")
        val installed = CatalogItem(Store.STEAM, "620", "Portal 2 from client", "client-header")
        val anotherInstalled = CatalogItem(Store.STEAM, "440", "Team Fortress 2", "client-header")

        val combined = combineSteamCatalog(listOf(owned, ownedOnly), listOf(installed, anotherInstalled))

        assertEquals(listOf("550", "620", "440"), combined.map { it.id })
        assertSame(installed, combined.first { it.id == "620" })
        assertEquals(1, combined.count { it.id == "620" })
    }

    @Test fun steamCatalogRowsAreResetWhenTheSelectedAccountChanges() {
        assertEquals(false, steamCatalogAccountMatches("account-a", "account-a", "account-b"))
        assertEquals(false, steamCatalogAccountMatches(null, "account-a", "account-b"))
        assertEquals(false, steamCatalogAccountMatches("account-a", null, null))
        assertEquals(true, steamCatalogAccountMatches("account-a", "account-a", "account-a"))
        assertEquals(true, steamCatalogAccountMatches(null, null, "account-b"))
        assertEquals(false, steamCatalogSelectionMatches("account-a", null, null, "account-b"))
        assertEquals(true, steamCatalogSelectionMatches("account-a", "account-a", "account-a", "account-a"))
        assertEquals(true, steamCatalogSelectionMatches(null, null, null, null))
        assertEquals(false, steamAccountChangeShouldForgetCache(null, "account-a"))
        assertEquals(false, steamAccountChangeShouldForgetCache("account-a", "account-a"))
        assertEquals(true, steamAccountChangeShouldForgetCache("account-a", "account-b"))
        assertEquals(true, steamAccountChangeShouldForgetCache("account-a", null))
    }

    @Test fun nativeInstallerRequiresTheSteamEngineToBeSignedIntoTheSelectedAccount() {
        assertEquals(true, steamNativeInstallAvailable(false, "account-a", "account-a"))
        assertEquals(false, steamNativeInstallAvailable(true, "account-a", "account-a"))
        assertEquals(false, steamNativeInstallAvailable(false, "account-a", "account-b"))
        assertEquals(false, steamNativeInstallAvailable(false, "account-a", null))
        assertEquals(false, steamNativeInstallAvailable(false, null, "account-a"))
    }

    @Test fun aSteamEngineSessionForThePreviousAccountIsResetOnSelectionChange() {
        assertEquals(true, steamEngineShouldResetForAccountChange("account-a", "account-b", "account-a"))
        assertEquals(true, steamEngineShouldResetForAccountChange(null, "account-b", "account-a"))
        assertEquals(false, steamEngineShouldResetForAccountChange("account-a", "account-b", "account-b"))
        assertEquals(false, steamEngineShouldResetForAccountChange("account-a", "account-b", null))
        assertEquals(false, steamEngineShouldResetForAccountChange("account-a", "account-a", "account-a"))
        assertEquals(true, steamEngineShouldResetForAccountChange(null, "account-b", null, signingIn = true))
        assertEquals(false, steamEngineShouldResetForAccountChange("account-a", "account-a", null, signingIn = true))
    }

    @Test fun aCancelledClientGenerationCannotRestoreClearedRows() {
        assertEquals(true, steamClientCatalogResultCurrent(7, 7))
        assertEquals(false, steamClientCatalogResultCurrent(7, 8))
    }

    @Test fun steamClientResultsMustMatchTheAccountRequestedByTheSync() {
        assertEquals(true, steamLibraryBelongsToAccount("76561198000000001", "76561198000000001"))
        assertEquals(false, steamLibraryBelongsToAccount("76561198000000001", "76561198000000002"))
        assertEquals(false, steamLibraryBelongsToAccount(null, "76561198000000001"))
        assertEquals(false, steamLibraryBelongsToAccount("76561198000000001", null))
    }

    @Test fun nativeLibraryRequestsRequireTheStillStoredSteamAccount() {
        assertEquals(true, steamClientLibraryRequestAuthorized("account-a", "account-a"))
        assertEquals(false, steamClientLibraryRequestAuthorized("account-a", "account-b"))
        assertEquals(false, steamClientLibraryRequestAuthorized("account-a", null))
        assertEquals(false, steamClientLibraryRequestAuthorized(null, "account-a"))
    }

    @Test fun nativeClientResetDoesNotInvalidateAnOwnedRefreshOrRetainAStaleAccountCatalog() {
        assertEquals(12L, steamCatalogRequestAfterClientReset(12L, preserveOwnedRefresh = true))
        assertEquals(13L, steamCatalogRequestAfterClientReset(12L, preserveOwnedRefresh = false))
        assertEquals(true, steamCatalogResultMatchesSelection("account-b", "account-b"))
        assertEquals(false, steamCatalogResultMatchesSelection("account-b", "account-a"))
        assertEquals(false, steamCatalogResultMatchesSelection("account-b", null))
        assertEquals(true, steamPublishedCatalogMatchesSelection("account-b", "account-b"))
        assertEquals(false, steamPublishedCatalogMatchesSelection("account-a", "account-b"))
    }

    @Test fun steamSyncPreparationStopsWhenSupersededOrSigningOut() {
        assertEquals(true, steamSyncPreparationIsCurrent(4, 4, signingOut = false))
        assertEquals(false, steamSyncPreparationIsCurrent(4, 5, signingOut = false))
        assertEquals(false, steamSyncPreparationIsCurrent(4, 4, signingOut = true))
    }

    @Test fun aForcedSteamRefreshSurvivesPreparationSupersession() {
        assertEquals(true, steamSyncForceForPreparation(pendingForce = true, requestedForce = false))
        assertEquals(true, steamSyncForceForPreparation(pendingForce = false, requestedForce = true))
        assertEquals(false, steamSyncForceForPreparation(pendingForce = false, requestedForce = false))
    }

    @Test fun updatingTheClientDisplayNameKeepsTheTransferredWebCookie() {
        val saved = JSONObject().apply {
            put("steam_id", "76561198000000001")
            put("display_name", "Steam · 0001")
            put("steam_login_secure", "76561198000000001%7C%7Csecret")
            put("session_id", "session-token")
        }

        val updated = updateSteamClientAccount(saved, "GuideAhon", "76561198000000001")

        assertEquals("GuideAhon", updated.getString("display_name"))
        assertEquals("76561198000000001%7C%7Csecret", updated.getString("steam_login_secure"))
        assertEquals("session-token", updated.getString("session_id"))
    }
}
