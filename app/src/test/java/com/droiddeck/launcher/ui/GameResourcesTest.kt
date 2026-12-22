package com.droiddeck.launcher.ui

import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.ea.EaLibrary
import com.droiddeck.launcher.stores.humble.HumbleApi
import com.droiddeck.launcher.stores.humble.HumbleLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.URLDecoder

class GameResourcesTest {
    @Test fun searchesPreserveUnicodeAndEscapeQueryDelimiters() {
        val title = "Ōkami HD & friends + 100% #1?"
        val links = gameResources(" $title ", null)
        assertEquals(3, links.size)
        links.forEach { link ->
            val uri = URI(link.url)
            assertEquals("https", uri.scheme)
            assertEquals(null, uri.fragment)
            assertEquals(title, URLDecoder.decode(uri.rawQuery.substringAfter('='), "UTF-8"))
        }
    }

    @Test fun onlySteamClientGamesGetAppSpecificSteamResources() {
        val steam = Library.SteamGame(292030, "The Witcher 3", null, "/steam")
        val links = gameResources(steam.name, steam)
        val storeLink = links.single { it.label == R.string.stores_view_on }
        assertEquals("Steam", storeLink.labelArg)
        assertEquals("https://store.steampowered.com/app/292030/", storeLink.url)
        assertEquals("https://www.protondb.com/app/292030", links.single { it.label == R.string.game_resource_protondb }.url)
        assertEquals("https://store.steampowered.com/account/remotestorageapp/?appid=292030", links.single { it.label == R.string.game_resource_steam_cloud }.url)
        val others = listOf(
            Library.SteamGame(292030, steam.name, null, Library.ADDED),
            Library.SteamGame(292030, steam.name, null, Library.ADDED, source = Library.ADDED),
            Library.SteamGame(292030, steam.name, null, Library.XBOX_CLOUD, source = "xbox"),
            Library.SteamGame(-1, steam.name, null, "/steam"),
        )
        others.forEach { game ->
            val res = gameResources(game.name, game)
            assertEquals(3, res.size)
            assertTrue(res.none { it.label == R.string.game_resource_protondb || it.label == R.string.game_resource_steam_cloud || it.label == R.string.stores_view_on })
        }
        val gogNumeric = Library.SteamGame(292030, steam.name, null, Library.ADDED, source = "gog", storeId = "1207658924")
        val gogNumericLinks = gameResources(gogNumeric.name, gogNumeric)
        assertTrue(gogNumericLinks.none { it.label == R.string.game_resource_protondb || it.label == R.string.game_resource_steam_cloud || it.label == R.string.stores_view_on })
        val gogSlug = Library.SteamGame(292030, steam.name, null, Library.ADDED, source = "gog", storeId = "the_witcher_3_wild_hunt")
        val gogSlugLinks = gameResources(gogSlug.name, gogSlug)
        assertTrue(gogSlugLinks.none { it.label == R.string.game_resource_protondb || it.label == R.string.game_resource_steam_cloud })
        assertEquals("https://www.gog.com/en/game/the_witcher_3_wild_hunt", gogSlugLinks.single { it.label == R.string.stores_view_on }.url)
    }

    @Test fun uninstalledSteamLibraryGameGetsSteamStoreLink() {
        val links = gameResources("Hades", game = null, store = Store.STEAM, storeId = "1145360")
        val storeLink = links.first()
        assertEquals(R.string.stores_view_on, storeLink.label)
        assertEquals("Steam", storeLink.labelArg)
        assertEquals("https://store.steampowered.com/app/1145360/", storeLink.url)
        assertEquals("https://www.protondb.com/app/1145360", links.single { it.label == R.string.game_resource_protondb }.url)
    }

    @Test fun storePageLinkResolvesCanonicalUrlsAcrossSupportedStores() {
        val gogShelf = CatalogItem(Store.GOG, "1207658924", "The Witcher 3", null, storeUrl = "https://www.gog.com/en/game/the_witcher_3_wild_hunt")
        val gogLib = CatalogItem(Store.GOG, "1207658924", "The Witcher 3", null, storeUrl = "https://www.gog.com/en/game/1207658924")
        assertEquals("https://www.gog.com/en/game/the_witcher_3_wild_hunt", storePageLink(null, Store.GOG, "1207658924", item = gogLib, listed = gogShelf)?.url)
        assertNull(storePageLink(null, Store.GOG, "1207658924", item = gogLib))
        assertNull(storePageLink(null, Store.GOG, "1207658924"))
        assertEquals("https://www.gog.com/en/game/the_witcher_3_wild_hunt", storePageLink(null, Store.GOG, "the_witcher_3_wild_hunt")?.url)

        val epicShelf = CatalogItem(Store.EPIC, "hades", "Hades", null, storeUrl = "https://store.epicgames.com/en-US/p/hades")
        val epicLib = CatalogItem(Store.EPIC, "hades", "Hades", null, storeUrl = "https://store.epicgames.com/en-US/browse?q=Hades")
        assertEquals("https://store.epicgames.com/en-US/p/hades", storePageLink(null, Store.EPIC, "hades", item = epicLib, listed = epicShelf)?.url)
        assertNull(storePageLink(null, Store.EPIC, "hades", item = epicLib))
        assertNull(storePageLink(null, Store.EPIC, "hades"))

        val xboxCloud = Library.SteamGame(1, "Halo Infinite", null, Library.XBOX_CLOUD, source = Store.XBOX.id, storeId = "9NBLGGH5L9XT")
        assertEquals("https://www.xbox.com/games/store/9NBLGGH5L9XT", storePageLink(xboxCloud)?.url)

        val itch = CatalogItem(Store.ITCH, "celeste", "Celeste", null, storeUrl = "https://mattmakesgames.itch.io/celeste")
        assertEquals("https://mattmakesgames.itch.io/celeste", storePageLink(null, Store.ITCH, "celeste", item = itch)?.url)
        assertNull(storePageLink(null, Store.ITCH, "celeste"))

        assertEquals("https://us.shop.battle.net/en-us/product/diablo-iv", storePageLink(null, Store.BATTLENET, "fenris")?.url)
        assertNull(storePageLink(null, Store.BATTLENET, "unknown-uid"))

        assertEquals("https://gamejolt.com/games/game/98765", storePageLink(null, Store.GAMEJOLT, "98765")?.url)

        val humbleStore = CatalogItem(Store.HUMBLE, "hollow-knight", "Hollow Knight", null, storeUrl = "https://www.humblebundle.com/store/hollow-knight")
        assertEquals("https://www.humblebundle.com/store/hollow-knight", storePageLink(null, Store.HUMBLE, "hollow-knight", item = humbleStore)?.url)
        val humbleInstalled = InstalledStoreGame(StoreGameSidecar(Store.HUMBLE, "hk", "Hollow Knight", "hk.exe", extra = mapOf(HumbleLibrary.ITEM_ID to "item123")), File("/tmp/hk"))
        assertEquals("${HumbleApi.LIBRARY}/content/item123", storePageLink(null, Store.HUMBLE, "hk", installed = humbleInstalled)?.url)

        assertEquals("https://www.rockstargames.com/reddeadredemption2", storePageLink(null, Store.ROCKSTAR, "rdr2")?.url)

        val ubisoftShelf = CatalogItem(Store.UBISOFT, "space-1", "Assassin's Creed", null, storeUrl = "https://store.ubisoft.com/us/assassins-creed.html")
        assertEquals("https://store.ubisoft.com/us/assassins-creed.html", storePageLink(null, Store.UBISOFT, "space-1", listed = ubisoftShelf)?.url)
        assertNull(storePageLink(null, Store.UBISOFT, "space-1"))

        val eaShelf = CatalogItem(Store.EA, "ea-1", "Mass Effect", null, storeUrl = "https://www.ea.com/games/mass-effect/mass-effect-legendary-edition")
        val eaLib = CatalogItem(Store.EA, "ea-1", "Mass Effect", null, storeUrl = EaLibrary.STORE_URL)
        assertEquals("https://www.ea.com/games/mass-effect/mass-effect-legendary-edition", storePageLink(null, Store.EA, "ea-1", item = eaLib, listed = eaShelf)?.url)
        assertNull(storePageLink(null, Store.EA, "ea-1", item = eaLib))
        assertEquals(
            "https://www.ea.com/games/mass-effect/mass-effect-legendary-edition",
            storePageLink(null, Store.EA, "ea-1", item = eaLib, resolvedStoreUrl = "https://www.ea.com/games/mass-effect/mass-effect-legendary-edition")?.url,
        )
        assertNull(storePageLink(null, Store.EA, "ea-1", item = eaLib, resolvedStoreUrl = EaLibrary.STORE_URL))
        assertNull(storePageLink(null, Store.EPIC, "hades", item = epicLib, resolvedStoreUrl = "https://store.epicgames.com/en-US/browse?q=Hades"))
        assertEquals(
            "https://store.epicgames.com/en-US/p/hades",
            storePageLink(null, Store.EPIC, "hades", item = epicLib, resolvedStoreUrl = "https://store.epicgames.com/en-US/p/hades")?.url,
        )
    }

    @Test fun negativeControlsRejectGenericUnsafeAndNonStoreEntries() {
        val amazonLib = CatalogItem(Store.AMAZON, "amzn-1", "Some Game", null, storeUrl = "https://gaming.amazon.com/home")
        assertNull(storePageLink(null, Store.AMAZON, "amzn-1", item = amazonLib))

        val humbleGeneric = CatalogItem(Store.HUMBLE, "h-1", "Some Game", null, storeUrl = HumbleApi.LIBRARY)
        assertNull(storePageLink(null, Store.HUMBLE, "h-1", item = humbleGeneric))

        val rockstarGeneric = CatalogItem(Store.ROCKSTAR, "unknown", "Unknown", null, storeUrl = "https://store.rockstargames.com/")
        assertNull(storePageLink(null, Store.ROCKSTAR, "unknown", item = rockstarGeneric))

        val launcher = Library.SteamGame(999, "Battle.net", null, Library.BATTLENET_LAUNCHER, source = Store.BATTLENET.id)
        assertNull(storePageLink(launcher))

        for (bad in listOf("", "   ", "javascript:alert(1)", "file:///etc/passwd", "intent://foo", "https://", "not a url")) {
            val badItem = CatalogItem(Store.ITCH, "x", "Bad", null, storeUrl = bad)
            assertNull("Expected rejection for: $bad", storePageLink(null, Store.ITCH, "x", item = badItem))
        }
        val epicBrowse = CatalogItem(Store.EPIC, "x", "X", null, storeUrl = "https://store.epicgames.com/browse?q=X")
        assertNull(storePageLink(null, Store.EPIC, "x", item = epicBrowse))

        val gogBareNumeric = CatalogItem(Store.GOG, "123", "X", null, storeUrl = "https://gog.com/game/123")
        assertNull(storePageLink(null, Store.GOG, "123", item = gogBareNumeric))

        val badSegments = listOf(".", "..", "%2e", "%2E", "%2e%2e", ".%2e", "foo%2fbar", "foo%5cbar", "foo%3fbar", "foo%23bar", "foo%252e", "bad%2", "../escape", "bad id")
        for (seg in badSegments) {
            assertNull("Expected GOG rejection for: $seg", storePageLink(null, Store.GOG, seg))
            assertNull("Expected Xbox rejection for: $seg", storePageLink(null, Store.XBOX, seg))
            assertNull("Expected Game Jolt rejection for: $seg", storePageLink(null, Store.GAMEJOLT, seg))
            val humbleBad = InstalledStoreGame(StoreGameSidecar(Store.HUMBLE, "h", "H", "h.exe", extra = mapOf(HumbleLibrary.ITEM_ID to seg)), File("/tmp/h"))
            assertNull("Expected Humble rejection for: $seg", storePageLink(null, Store.HUMBLE, "h", installed = humbleBad))
        }
    }

    @Test fun loadingPagesHaveNoResourcesUntilTheyHaveATitle() {
        assertTrue(gameResources("  ", null).isEmpty())
    }
}
