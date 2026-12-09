package com.droiddeck.launcher.stores

import android.content.ContextWrapper
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StoreCacheTest {
    private val dir = Files.createTempDirectory("sizes").toFile()
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir(): File = dir
    }

    @Test fun aSizeIsKeptForItsVersionAndAskedAgainForANewOne() {
        val cache = SizeCache.forStore(dir, Store.EPIC)
        cache.put("Metalstorm", "1.0.3", 4_400_000_000L)
        val again = SizeCache.forStore(dir, Store.EPIC)
        assertEquals(4_400_000_000L, again.get("Metalstorm", "1.0.3"))
        assertNull(again.get("Metalstorm", "1.0.4"))
        assertNull(again.get("Other", "1.0.3"))
    }

    @Test fun aFileInAnotherFormatIsDiscarded() {
        val file = File(dir, "stores/gog/sizes.json").apply { parentFile!!.mkdirs(); writeText("""{"format":0,"sizes":{"1":{"v":"a","b":5}}}""") }
        assertNull(SizeCache(file).get("1", "a"))
    }

    @Test fun aRefreshKeepsTheObjectsOfUnchangedCards() {
        val a = CatalogItem(Store.GOG, "1", "A", imageUrl = "x", owned = true)
        val b = CatalogItem(Store.GOG, "2", "B", imageUrl = "y", owned = true)
        val old = listOf(a, b)
        assertSame(old, mergeItems(old, listOf(a.copy(), b.copy())))
        val merged = mergeItems(old, listOf(a.copy(), b.copy(title = "B2")))
        assertSame(a, merged[0])
        assertNotSame(b, merged[1])
        assertEquals("B2", merged[1].title)
        val fresh = listOf(a)
        assertSame(fresh, mergeItems(null, fresh))
    }

    @Test fun aSavedStoreLibraryRoundTripsWithItsStoreAndExtras() {
        val games = listOf(
            CatalogItem(
                Store.UBISOFT, "4553", "Far Cry 3 Blood Dragon", "https://img/wide.jpg", tallImageUrl = "https://img/tall.jpg",
                logoUrl = "https://img/logo.png", owned = true, sizeBytes = 2_000_000L, extra = mapOf("productId" to "205", "spaceId" to "abc"),
                subscription = true, includedWith = "Ubisoft+",
            ),
            CatalogItem(Store.UBISOFT, "1", "No art", null),
        )
        assertEquals(games, StoreLibraryCache.decode(Store.UBISOFT, StoreLibraryCache.encode(games)))
    }

    @Test fun aSavedEmptyStoreLibraryStaysEmptyRatherThanUnknown() {
        assertEquals(emptyList<CatalogItem>(), StoreLibraryCache.decode(Store.ROCKSTAR, StoreLibraryCache.encode(emptyList())))
    }

    @Test fun aSteamLibraryCacheIsOnlyPublishedForItsOwningAccount() {
        val games = listOf(CatalogItem(Store.STEAM, "620", "Portal 2", imageUrl = "https://img/portal.jpg", owned = true))
        StoreLibraryCache.saveSteam(context, "76561198000000001", games) { true }

        assertEquals(games, StoreLibraryCache.loadSteam(context, "76561198000000001"))
        assertNull(StoreLibraryCache.loadSteam(context, "76561198000000002"))
        assertFalse(File(dir, "store-library/${Store.STEAM.id}.json").exists())
    }

    @Test fun aLegacySteamLibraryCacheWithoutAnOwnerIsDiscarded() {
        val file = File(dir, "store-library/${Store.STEAM.id}.json").apply {
            parentFile!!.mkdirs()
            writeText(StoreLibraryCache.encode(listOf(CatalogItem(Store.STEAM, "620", "Portal 2", null))))
        }

        assertNull(StoreLibraryCache.loadSteam(context, "76561198000000001"))
        assertFalse(file.exists())
    }
}
