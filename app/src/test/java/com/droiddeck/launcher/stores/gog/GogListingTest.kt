package com.droiddeck.launcher.stores.gog

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GogListingTest {
    @Test
    fun aPageCarriesTheGamesTheAppCanInstall() {
        val page = GogLibrary.parseListing(PAGE)!!
        assertEquals(2, page.totalPages)
        assertEquals(listOf("Shadowrun Returns", "Witcher 3: Wild Hunt, The"), page.games.map { it.title })
        val shadowrun = page.games[0]
        assertEquals("1207660413", shadowrun.gameId)
        assertEquals("https://images-2.gog.com/6c35ecb988f57725cc0f385acf860241082da16eda9fab66115f4da883dae3d1_glx_vertical_cover.webp", shadowrun.verticalCover)
        assertEquals("", shadowrun.imageUrl)
        assertEquals("Role-playing", shadowrun.category)
        assertEquals("2013-07-25", shadowrun.releaseDate)
        assertEquals("", shadowrun.description)
        assertEquals("shadowrun_returns", shadowrun.slug)
        assertEquals("", page.games[1].slug)
    }

    @Test
    fun slugsExtractFromV1V2AndListingUrlsAndFeedCatalogItems() {
        val v2 = JSONObject("""{"_links":{"store":{"href":"https://www.gog.com/en/game/the_witcher"}}}""")
        val prod = JSONObject("""{"slug":"the_witcher_v1","links":{"product_card":"https://www.gog.com/game/the_witcher_card"}}""")
        assertEquals("the_witcher", GogLibrary.slugOf(prod, v2))
        assertEquals("the_witcher_v1", GogLibrary.slugOf(prod, null))
        assertEquals("the_witcher_card", GogLibrary.slugOf(JSONObject("""{"links":{"product_card":"https://www.gog.com/game/the_witcher_card"}}"""), null))
        assertEquals("", GogLibrary.slugFromUrl("https://www.gog.com/en/game/1207658924"))
        assertEquals("cyberpunk_2077", GogLibrary.slugFromUrl("/game/cyberpunk_2077?ref=1"))

        val app = RuntimeEnvironment.getApplication()
        try {
            val withSlug = GogGame("1207660413", "Shadowrun Returns", "", "", "", "", 2, null, "", "", "shadowrun_returns")
            assertEquals("https://www.gog.com/en/game/shadowrun_returns", GogLibrary.toCatalogItem(app, withSlug).storeUrl)
            val withoutSlug = GogGame("1207664663", "The Witcher 3", "", "", "", "", 2, null, "", "")
            assertEquals("", GogLibrary.toCatalogItem(app, withoutSlug).storeUrl)
            GogPrefs.get(app).edit().putString("slug_1207664663", "the_witcher_3_wild_hunt").commit()
            assertEquals("https://www.gog.com/en/game/the_witcher_3_wild_hunt", GogLibrary.toCatalogItem(app, withoutSlug).storeUrl)
            assertEquals("https://www.gog.com/en/game/the_witcher_3_wild_hunt", GogLibrary.resolveStoreUrl(app, "1207664663"))
        } finally {
            GogPrefs.get(app).edit().clear().commit()
        }
    }

    @Test
    fun ownedGamesTheListingLeavesOutStayOwned() {
        assertEquals(setOf("1", "2", "1086370078"), GogLibrary.ownedSet(setOf("1", "2"), listOf("2", "1086370078")))
    }

    @Test
    fun withoutTheAccountListTheListingStillCounts() {
        assertEquals(setOf("1", "2"), GogLibrary.ownedSet(setOf("1", "2"), null))
        assertEquals(setOf("3"), GogLibrary.ownedSet(emptySet(), listOf("3")))
    }

    @Test
    fun cachedGamesStayWhenTheAccountListIsUnavailable() {
        assertEquals(setOf("1", "2", "1086370078"), GogLibrary.ownedSet(setOf("1", "2"), null, setOf("1086370078")))
        assertEquals(setOf("1", "2", "3"), GogLibrary.ownedSet(setOf("1"), listOf("2", "3"), setOf("1086370078")))
    }

    @Test
    fun moviesOtherPlatformsAndGalaxysOwnEntryAreLeftOut() {
        assertEquals(listOf("1207660413", "1207664663"), GogLibrary.parseListing(PAGE)!!.games.map { it.gameId })
    }

    @Test
    fun aResponseThatIsNotAListingIsNull() {
        assertNull(GogLibrary.parseListing("""{"error":"unauthorized"}"""))
        assertNull(GogLibrary.parseListing("not json"))
    }

    private companion object {
        val PAGE = """
            {
              "sortBy": "title",
              "page": 1,
              "totalProducts": 6,
              "totalPages": 2,
              "productsPerPage": 100,
              "products": [
                {
                  "id": 1207660413,
                  "title": "Shadowrun Returns",
                  "image": "//images-2.gog.com/6c35ecb988f57725cc0f385acf860241082da16eda9fab66115f4da883dae3d1",
                  "worksOn": { "Windows": true, "Mac": true, "Linux": true },
                  "category": "Role-playing",
                  "isComingSoon": false,
                  "isMovie": false,
                  "isGame": true,
                  "slug": "shadowrun_returns",
                  "dlcCount": 0,
                  "releaseDate": { "date": "2013-07-25 00:00:00.000000", "timezone_type": 3, "timezone": "Europe/Nicosia" }
                },
                {
                  "id": 1207664663,
                  "title": "  Witcher 3: Wild Hunt, The  ",
                  "image": "//images-3.gog.com/60c724a052275a049d857d53957dc38e9347742f52372bb956d992b43efa8fb5",
                  "worksOn": { "Windows": true, "Mac": false, "Linux": false },
                  "category": "Role-playing",
                  "isMovie": false,
                  "isGame": true,
                  "releaseDate": { "date": "2015-05-19 02:00:00.000000", "timezone_type": 3, "timezone": "Europe/Nicosia" }
                },
                { "id": 1582718039, "title": "A Movie", "image": "//images-1.gog.com/movie", "isMovie": true, "isGame": false },
                { "id": 1430747193, "title": "Mac Only", "image": "//images-1.gog.com/mac", "worksOn": { "Windows": false, "Mac": true }, "isMovie": false, "isGame": true },
                { "id": 1801418160, "title": "GOG Galaxy", "image": "//images-1.gog.com/galaxy", "worksOn": { "Windows": true }, "isMovie": false, "isGame": true },
                { "id": 1401362385, "title": "Soundtrack", "image": "//images-1.gog.com/ost", "worksOn": { "Windows": true }, "isMovie": false, "isGame": false }
              ]
            }
        """.trimIndent()
    }
}
