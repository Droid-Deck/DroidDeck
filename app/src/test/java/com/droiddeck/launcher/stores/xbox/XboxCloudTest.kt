package com.droiddeck.launcher.stores.xbox

import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = android.app.Application::class)
class XboxCloudTest {
    @Test fun settingsRoundTripAndOutOfRangeValuesAreClamped() {
        val settings = XboxCloudSettings(resolution = "720p", bitrateMbps = 20, volume = 200, sharpen = 4, fxaa = true, statsCorner = "left",
            playerEngine = "native", frameGen = "lsfg3", fpsLimit = 120, fpsCustomOn = true, fpsCustom = 90, smallBuffer = true, zeroCopy = true)
        assertEquals(settings, XboxCloudSettings.decode(settings.toJson()))
        val wild = XboxCloudSettings.decode("""{"resolution":"4k","codec":"x","bitrateMbps":900,"volume":5,"statsLevel":9,"gamma":40}""")
        assertEquals("1080p", wild.resolution); assertEquals("default", wild.codec); assertEquals(100, wild.bitrateMbps)
        assertEquals(100, wild.volume); assertEquals(4, wild.statsLevel); assertEquals(3f, wild.gamma)
        assertEquals("right", XboxCloudSettings.decode("""{"statsCorner":"middle"}""").statsCorner)
        assertEquals("ddfg", XboxCloudSettings.decode("""{"frameGen":"winfg"}""").frameGen)
        assertEquals("zerofg3", XboxCloudSettings.decode("""{"frameGen":"zerofg3"}""").frameGen)
        assertEquals("ddfg", XboxCloudSettings.decode("""{"frameGen":"zerofg9"}""").frameGen)
        assertEquals(0, XboxCloudSettings.decode("""{"fpsLimit":77,"fpsCustom":500}""").fpsLimit)
        assertEquals(165, XboxCloudSettings.decode("""{"fpsCustomOn":true,"fpsCustom":500}""").fpsTarget)
        assertEquals(XboxCloudSettings(), XboxCloudSettings.decode("not json"))
        assertEquals("android", XboxCloudSettings(resolution = "720p").osName)
        assertEquals("tizen", XboxCloudSettings(resolution = "1080p_hq").osName)
    }

    @Test fun settingsLoadPrefersDiskFileOverStaleSharedPreferencesCache() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("xbox_cloud", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("settings", XboxCloudSettings(resolution = "1080p").toJson()).commit()

        XboxCloudSettings.save(context, XboxCloudSettings(resolution = "1080p_hq", bitrateMbps = 15))
        prefs.edit().putString("settings", XboxCloudSettings(resolution = "1080p", bitrateMbps = 0).toJson()).commit()

        val loaded = XboxCloudSettings.load(context)
        assertEquals("1080p_hq", loaded.resolution)
        assertEquals("tizen", loaded.osName)
        assertEquals(15, loaded.bitrateMbps)
    }

    @Test fun settingsLoadFallsBackToLegacySharedPreferencesWhenFileMissing() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        java.io.File(context.filesDir, "xbox_cloud_settings.json").delete()
        context.getSharedPreferences("xbox_cloud", android.content.Context.MODE_PRIVATE)
            .edit().putString("settings", XboxCloudSettings(resolution = "720p").toJson()).commit()

        val loaded = XboxCloudSettings.load(context)
        assertEquals("720p", loaded.resolution)
        assertEquals("android", loaded.osName)
    }

    @Test fun settingsLoadFallsBackToSharedPreferencesWhenFileIsMalformed() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        java.io.File(context.filesDir, "xbox_cloud_settings.json").writeText("{not-json")
        context.getSharedPreferences("xbox_cloud", android.content.Context.MODE_PRIVATE)
            .edit().putString("settings", XboxCloudSettings(resolution = "1080p_hq", playerEngine = "native").toJson()).commit()

        val loaded = XboxCloudSettings.load(context)
        assertEquals("1080p_hq", loaded.resolution)
        assertEquals("native", loaded.playerEngine)
    }

    @Test fun failedAtomicSavePreservesPreviousFileAndReturnsFalse() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val initial = XboxCloudSettings(resolution = "1080p_hq", bitrateMbps = 18)
        assertTrue(XboxCloudSettings.save(context, initial))

        val failed = XboxCloudSettings.save(
            context = context,
            settings = XboxCloudSettings(resolution = "720p", bitrateMbps = 5),
            dir = context.filesDir,
            rename = { _, _ -> false },
        )
        assertFalse(failed)

        val file = java.io.File(context.filesDir, "xbox_cloud_settings.json")
        assertTrue("previous settings file must be preserved on failed rename", file.isFile)
        assertEquals(initial, XboxCloudSettings.load(context))
        assertEquals(
            initial,
            XboxCloudSettings.decode(context.getSharedPreferences("xbox_cloud", android.content.Context.MODE_PRIVATE).getString("settings", null)),
        )
        assertTrue(
            "failed save must clean up temp files",
            context.filesDir.listFiles { _, name -> name.startsWith("xbox_cloud_settings.json.") && name.endsWith(".tmp") }.orEmpty().isEmpty(),
        )
    }

    @Test fun withChangesFromPreservesUnchangedFieldsFromFreshSettings() {
        val started = XboxCloudSettings(resolution = "1080p", bitrateMbps = 0, brightness = 10, fxaa = true, frameGen = "ddfg")
        val freshOnDisk = started.copy(resolution = "1080p_hq", bitrateMbps = 25, playerEngine = "native", zeroCopy = true)
        val menuEdit = started.copy(brightness = 20, statsLevel = 2)

        val merged = freshOnDisk.withChangesFrom(started, menuEdit)
        assertEquals("1080p_hq", merged.resolution)
        assertEquals(25, merged.bitrateMbps)
        assertEquals("native", merged.playerEngine)
        assertTrue(merged.zeroCopy)
        assertEquals(20, merged.brightness)
        assertEquals(2, merged.statsLevel)
        assertTrue(merged.fxaa)
        assertEquals("ddfg", merged.frameGen)

        val resetEffects = freshOnDisk.withChangesFrom(started, started.withoutEffects())
        assertEquals("1080p_hq", resetEffects.resolution)
        assertEquals(25, resetEffects.bitrateMbps)
        assertEquals(0, resetEffects.brightness)
        assertFalse(resetEffects.fxaa)
    }

    @Test fun addedCloudGamesKeepValidRowsOnly() {
        val list = listOf(XboxCloudGames.Entry("9AAAAAAAAAAA", "A game", "https://store-images.s-microsoft.com/p", null))
        val decoded = XboxCloudGames.decode(XboxCloudGames.encode(list))
        assertEquals(1, decoded.size); assertEquals("A game", decoded[0].title); assertNull(decoded[0].hero)
        assertTrue(XboxCloudGames.decode("""[{"id":"bad","title":"x"},{"id":"9BBBBBBBBBBB","title":""}]""").isEmpty())
        assertTrue(XboxCloudGames.decode("nope").isEmpty())
        assertTrue(XboxCloudGames.rowId("9AAAAAAAAAAA") < 0)
    }

    @Test fun libraryFilterSplitsOwnedGamePassAndCloud() {
        fun item(owned: Boolean, pass: Boolean, cloud: Boolean) = CatalogItem(Store.XBOX, "9AAAAAAAAAAA", "A", null,
            owned = owned, subscription = pass, extra = mapOf("cloud" to if (cloud) "1" else "0"))
        val owned = item(true, false, false); val pass = item(false, true, true)
        assertTrue(XboxLibraryFilter.keeps(XboxLibraryFilter.ALL, owned))
        assertTrue(XboxLibraryFilter.keeps(XboxLibraryFilter.OWNED, owned)); assertFalse(XboxLibraryFilter.keeps(XboxLibraryFilter.OWNED, pass))
        assertTrue(XboxLibraryFilter.keeps(XboxLibraryFilter.GAME_PASS, pass)); assertFalse(XboxLibraryFilter.keeps(XboxLibraryFilter.GAME_PASS, owned))
        assertTrue(XboxLibraryFilter.keeps(XboxLibraryFilter.CLOUD, pass)); assertFalse(XboxLibraryFilter.keeps(XboxLibraryFilter.CLOUD, owned))
    }

    @Test fun cloudLaunchUrlUsesTheStreamingEdition() {
        assertEquals("https://www.xbox.com/play/launch/ball-x-pit/9BBBBBBBBBBB", XboxCatalog.cloudUrl("9AAAAAAAAAAA", "BALL x PIT", "9BBBBBBBBBBB"))
    }

    @Test fun titleNameKeyDropsEditionWords() {
        assertEquals("FORZAHORIZON6", XboxCloudSession.nameKey("Forza Horizon 6 Standard Edition"))
        assertEquals("FORTNITE", XboxCloudSession.nameKey("Fortnite"))
        assertEquals("HALOINFINITE", XboxCloudSession.nameKey("Halo Infinite (Xbox Series X|S)"))
        assertEquals("STARFIELD", XboxCloudSession.nameKey("Starfield Premium Edition for Windows"))
    }
}
