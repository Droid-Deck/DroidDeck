package com.droiddeck.launcher.stores.epic

import com.droiddeck.launcher.stores.Store
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EpicLibraryTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun tearDown() { EpicPrefs.get(app).edit().clear().commit() }

    @Test fun cacheRoundTripsInTheStoredShape() {
        val game = EpicGame("Fig", "ns", "cat", "Fig Game", artCover = "tall", artSquare = "wide", developer = "Dev",
            description = "Text", installSize = 42L, canRunOffline = false, releaseDate = "2024-01-01", publisher = "Pub")
        val text = EpicLibrary.toCacheJson(listOf(game))
        val o = JSONArray(text).getJSONObject(0)
        for (key in listOf("appName", "namespace", "catalogItemId", "title", "artCover", "artSquare", "developer",
            "description", "version", "installSize", "canRunOffline", "releaseDate", "publisher")) assertTrue(key, o.has(key))
        assertEquals(listOf(game), EpicLibrary.fromCacheJson(text))
    }

    @Test fun thirdPartyLauncherIsCarriedToCatalogItems() {
        val game = EpicLibrary.gameFrom(
            JSONObject().put("appName", "Fig").put("namespace", "ns").put("catalogItemId", "cat"),
            JSONObject().put("thirdPartyManagedApp", "EA app"),
            null,
        )
        assertEquals("EA app", game.thirdPartyManagedApp)
        assertEquals("EA app", EpicLibrary.toCatalogItem(app, game).extra["thirdPartyManagedApp"])
    }

    @Test fun catalogDetailsClearTheCachedThirdPartyLauncher() {
        val record = JSONObject().put("appName", "Fig").put("namespace", "ns").put("catalogItemId", "cat")
        val before = EpicGame("Fig", "ns", "cat", "Fig Game", thirdPartyManagedApp = "EA app")
        val fresh = EpicLibrary.gameFrom(record, JSONObject().put("thirdPartyManagedApp", ""), before)
        assertEquals("", fresh.thirdPartyManagedApp)
        assertEquals("", EpicLibrary.toCatalogItem(app, fresh).extra["thirdPartyManagedApp"])
        assertEquals(listOf(fresh), EpicLibrary.fromCacheJson(EpicLibrary.toCacheJson(listOf(fresh))))
        assertEquals("", EpicLibrary.gameFrom(record, JSONObject(), before).thirdPartyManagedApp)
        assertEquals("Ubisoft Connect", EpicLibrary.gameFrom(record,
            JSONObject().put("thirdPartyManagedApp", "Ubisoft Connect"), before).thirdPartyManagedApp)
        assertEquals("EA app", EpicLibrary.gameFrom(record, null, before).thirdPartyManagedApp)
    }

    @Test fun readingSkipsDedupsSortsAndCapsSizes() {
        val text = JSONArray()
            .put(JSONObject().put("appName", "b").put("title", "beta").put("installSize", (1L shl 41)))
            .put(JSONObject().put("title", "no app name"))
            .put(JSONObject().put("appName", "a").put("title", "Alpha"))
            .put(JSONObject().put("appName", "b").put("title", "beta again"))
            .toString()
        val games = EpicLibrary.fromCacheJson(text)
        assertEquals(listOf("a", "b"), games.map { it.appName })
        assertEquals(0L, games[1].installSize)
        assertTrue(games[0].canRunOffline)
        assertTrue(EpicLibrary.fromCacheJson("not json").isEmpty())
    }

    @Test fun catalogItemMapping() {
        EpicPrefs.get(app).edit().putLong("size_Fig", 1234L).putString("release_Old", "2001").commit()
        val item = EpicLibrary.toCatalogItem(app, EpicGame("Fig", "ns", "cat", "Fig & Co", artCover = "tall", description = "<p>Hi</p>", installSize = 9L))
        assertEquals(Store.EPIC, item.store)
        assertEquals("Fig", item.id)
        assertEquals("tall", item.imageUrl)
        assertEquals("tall", item.tallImageUrl)
        assertEquals(1234L, item.sizeBytes)
        assertEquals("Hi", item.description)
        assertTrue(item.owned)
        assertEquals("https://store.epicgames.com/en-US/browse?q=Fig+%26+Co", item.storeUrl)
        assertEquals(mapOf("namespace" to "ns", "catalogItemId" to "cat", "version" to "", "thirdPartyManagedApp" to ""), item.extra)
        val old = EpicLibrary.toCatalogItem(app, EpicGame("Old", "ns", "c", "Old", artSquare = "wide", installSize = 9L))
        assertEquals("2001", old.releaseDate)
        assertEquals(9L, old.sizeBytes)
        assertEquals("wide", old.tallImageUrl)
    }

    @Test fun dlcAreHiddenUnlessEverythingIsDlc() {
        val base = EpicGame("base", "ns", "c1", "Base")
        val dlc = EpicGame("dlc", "ns", "c2", "Add-on", isDlc = true)
        assertEquals(listOf("base"), EpicLibrary.visible(listOf(dlc, base)).map { it.appName })
        assertEquals(listOf("dlc"), EpicLibrary.visible(listOf(dlc)).map { it.appName })
    }

    @Test fun untitledRecordsAreNotListedAndKnownTitlesSurviveLookupFailures() {
        val id = "370325fee5104176a6e5321234567890"
        val record = JSONObject().put("appName", id)
        val base = EpicLibrary.gameFrom(record, JSONObject().put("title", "Game"), null)
        val dlc = EpicLibrary.gameFrom(JSONObject().put("appName", "dlc"), JSONObject().put("title", "Add-on").put("dlc", true), null)
        assertFalse(EpicLibrary.hasCatalogTitle(null, null))
        assertFalse(EpicLibrary.hasCatalogTitle(JSONObject().put("title", "  "), null))
        assertFalse(EpicLibrary.hasCatalogTitle(null, EpicLibrary.gameFrom(record, null, null)))
        assertTrue(EpicLibrary.hasCatalogTitle(null, base))
        assertTrue(EpicLibrary.hasCatalogTitle(JSONObject().put("title", "Game"), null))
        assertEquals(listOf(base), EpicLibrary.visible(listOf(base, dlc)))
        val cached = JSONArray().put(JSONObject().put("appName", id).put("title", id))
            .put(JSONObject().put("appName", "named").put("title", "Named Game"))
        assertEquals(listOf("named"), EpicLibrary.fromCacheJson(cached.toString()).map { it.appName })
    }

    @Test fun catalogTitlesEqualToAppNamesSurviveCacheAndLookupFailures() {
        for (name in listOf("Fortnite", "370325fee5104176a6e5321234567890")) {
            val record = JSONObject().put("appName", name)
            val known = EpicLibrary.gameFrom(record, JSONObject().put("title", name), null)
                .copy(version = "v2", installSize = 123L)
            val cached = EpicLibrary.fromCacheJson(EpicLibrary.toCacheJson(listOf(known))).single()
            assertTrue(EpicLibrary.hasCatalogTitle(null, cached))
            val next = EpicLibrary.gameFrom(record, null, cached)
            assertEquals(name, next.title)
            assertEquals("v2", next.version)
            assertEquals(123L, next.installSize)
        }
    }

    @Test fun aFailedLookupLeavesTheListingIncomplete() {
        val records = JSONArray().put(JSONObject().put("appName", "Fig")).put(JSONObject().put("appName", "Old"))
        val first = EpicLibrary.listing(records, emptyMap()) { i, _ -> if (i == 0) JSONObject().put("title", "Fig Game") else null }
        assertEquals(listOf("Fig"), first.games.map { it.appName })
        assertFalse(first.complete)
        val known = mapOf("Old" to EpicGame("Old", "ns", "c", "Old Game"))
        val kept = EpicLibrary.listing(records, known) { _, _ -> null }
        assertEquals(listOf("Old"), kept.games.map { it.appName })
        assertFalse(kept.complete)
        val offline = mapOf("Old" to EpicGame("Old", "ns", "c", "Old Game", canRunOffline = false, thirdPartyManagedApp = "EA app"))
        val unlisted = EpicLibrary.listing(records, offline) { _, _ -> JSONObject() }.games.single()
        assertFalse(unlisted.canRunOffline)
        assertEquals("EA app", unlisted.thirdPartyManagedApp)
        val untitled = EpicLibrary.listing(records, emptyMap()) { _, _ -> JSONObject() }
        assertTrue(untitled.games.isEmpty())
        assertTrue(untitled.complete)
    }

    @Test fun syncedGamesKeepCachedValuesWhenDetailsAreMissing() {
        val record = JSONObject().put("appName", "Fig").put("namespace", "ns").put("catalogItemId", "cat")
        val before = EpicGame("Fig", "ns", "cat", "Cached Title", artCover = "c", version = "v1", installSize = 7L)
        val kept = EpicLibrary.gameFrom(record, null, before)
        assertEquals("Cached Title", kept.title)
        assertEquals("v1", kept.version)
        assertEquals(7L, kept.installSize)
        val fresh = EpicLibrary.gameFrom(record, JSONObject().put("title", "New").put("dlc", true).put("canRunOffline", false), before)
        assertEquals("New", fresh.title)
        assertTrue(fresh.isDlc)
        assertFalse(fresh.canRunOffline)
        assertEquals("Fig", EpicLibrary.gameFrom(record, null, null).title)
    }

    @Test fun theCatalogLogoIsKeptInTheCacheAndHandedToTheInstall() {
        val record = JSONObject().put("appName", "Fig").put("namespace", "ns").put("catalogItemId", "cat")
        val fresh = EpicLibrary.gameFrom(record, JSONObject().put("title", "Fig Game").put("logo", "https://e/logo.png"), null)
        assertEquals("https://e/logo.png", fresh.artLogo)
        assertEquals("https://e/logo.png", EpicLibrary.gameFrom(record, JSONObject().put("title", "Fig"), fresh).artLogo)
        assertEquals(listOf(fresh), EpicLibrary.fromCacheJson(EpicLibrary.toCacheJson(listOf(fresh))))
        assertEquals("https://e/logo.png", EpicLibrary.toCatalogItem(app, fresh).logoUrl)
        val plain = EpicGame("Old", "ns", "c", "Old")
        assertFalse(JSONArray(EpicLibrary.toCacheJson(listOf(plain))).getJSONObject(0).has("artLogo"))
        assertEquals(null, EpicLibrary.toCatalogItem(app, plain).logoUrl)
    }

    @Test fun storeUrlResolvesFromCache() {
        val plain = EpicGame("Old", "ns", "c", "Old")
        EpicPrefs.get(app).edit().putString("url_Old", "https://store.epicgames.com/en-US/p/old-game").commit()
        assertEquals("https://store.epicgames.com/en-US/p/old-game", EpicLibrary.toCatalogItem(app, plain).storeUrl)
        assertEquals("https://store.epicgames.com/en-US/p/old-game", EpicLibrary.resolveStoreUrl(app, EpicLibrary.toCatalogItem(app, plain)))
    }

    @Test fun signOutForgetsOnlyTheLibrary() {
        EpicPrefs.get(app).edit().putString(EpicLibrary.KEY_CACHE, "[]").putLong(EpicLibrary.KEY_SYNCED_AT, 1L)
            .putString("cloud_template_Fig", "{AppData}/x").commit()
        EpicBackend.signOut(app)
        val prefs = EpicPrefs.get(app)
        assertFalse(prefs.contains(EpicLibrary.KEY_CACHE))
        assertFalse(prefs.contains(EpicLibrary.KEY_SYNCED_AT))
        assertTrue(prefs.contains("cloud_template_Fig"))
    }
}
