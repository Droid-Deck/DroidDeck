package com.droiddeck.launcher.stores.humble

import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = android.app.Application::class)
class HumbleBuildsTest {
    private fun file(name: String, web: String, md5: String = "m-$web", size: Long = 10) =
        JSONObject().put("name", name).put("fileSize", size).put("md5", md5).put("url", JSONObject().put("web", web))

    private fun variant(key: String, platform: String, vararg files: JSONObject) =
        JSONObject().put("id", key).put("key", key).put("platform", platform).put("downloadStruct", JSONArray(files.toList()))

    private val item = JSONObject().put("entitlements", JSONObject().put("downloads", JSONArray().put(JSONObject().put("downloads", JSONArray()
        .put(variant("mac", "mac", file("Download", "game.dmg")))
        .put(variant("lin", "linux", file("64-bit .deb", "game_amd64.deb"), file("64-bit .tar.gz", "game-linux.tar.gz")))
        .put(variant("win", "windows", file("32-bit", "game-setup32.exe"), file("Download", "game-win.zip")))
        .put(variant("book", "ebook", file("PDF", "book.pdf")))))))

    @Test fun readsEveryVariantAndNamesMacOs() {
        val variants = HumbleVariant.fromItem(item)
        assertEquals(listOf("osx", "linux", "windows", "ebook"), variants.map { it.platform })
        assertEquals("game-linux.tar.gz", variants[1].files[1].filename)
    }

    @Test fun windowsComesFirstThenLinuxAndArchivesBeforeInstallers() {
        val builds = HumbleBuilds.all(HumbleVariant.fromItem(item))
        assertEquals(listOf("game-win.zip", "game-setup32.exe", "game-linux.tar.gz", "game_amd64.deb", "game.dmg"), builds.map { it.file.filename })
        assertEquals("game-win.zip", HumbleBuilds.preferred(HumbleVariant.fromItem(item))?.file?.filename)
        assertFalse(builds.last().installable)
    }

    @Test fun ebooksAreNotGames() {
        val books = listOf(HumbleVariant.from(variant("book", "ebook", file("PDF", "book.pdf")))!!)
        assertFalse(HumbleBuilds.hasGame(books))
        assertNull(HumbleBuilds.preferred(books))
    }

    @Test fun variantsSurviveTheLibraryCache() {
        val variants = HumbleVariant.fromItem(item)
        val again = HumbleVariant.decode(HumbleVariant.encode(variants))
        assertEquals(HumbleBuilds.all(variants).map { it.id }, HumbleBuilds.all(again).map { it.id })
    }

    @Test fun anUpdateIsTheSameFileWithANewChecksum() {
        val sidecar = StoreGameSidecar(Store.HUMBLE, "c1", "Game", "game.x86_64", installVersion = "m-game-linux.tar.gz",
            extra = mapOf("variant" to "lin", "file" to "64-bit .tar.gz", "md5" to "m-game-linux.tar.gz", StoreGameSidecar.PLATFORM to StoreGameSidecar.LINUX))
        assertNull(HumbleUpdates.evaluate(HumbleVariant.fromItem(item), sidecar))
        val newer = HumbleVariant.fromItem(JSONObject().put("entitlements", JSONObject().put("downloads", JSONArray().put(JSONObject().put("downloads", JSONArray()
            .put(variant("lin", "linux", file("64-bit .tar.gz", "game-linux-1.1.tar.gz", md5 = "new")))
            .put(variant("win", "windows", file("Download", "game-win.zip", md5 = "other"))))))))
        val update = HumbleUpdates.evaluate(newer, sidecar)!!
        assertEquals("new", update.md5)
        assertTrue(update.buildId.startsWith("lin|"))
    }

    @Test fun libraryEntriesNeedADownload() {
        assertNull(HumbleEntry.from(JSONObject().put("id", "1").put("title", "Key").put("type", "steam").put("deliveryMethods", JSONArray().put("steam"))))
        val e = HumbleEntry.from(JSONObject().put("id", "1").put("contentId", "c").put("title", " Game ").put("deliveryMethods", JSONArray().put("download")))!!
        assertEquals("c", e.contentId)
        assertEquals("Game", e.title)
    }

    @Test fun storeProductsCarryPriceAndDiscount() {
        val p = JSONObject().put("slug", "celeste").put("title", "Celeste").put("url", "/store/celeste")
            .put("thumbnail", "https://img/x.jpg").put("platforms", JSONArray().put("windows").put("mac"))
            .put("displayPrice", JSONObject()
                .put("currentPrice", JSONObject().put("centAmount", 500).put("currencyCode", "USD").put("fractionDigits", 2))
                .put("basePrice", JSONObject().put("centAmount", 2000).put("currencyCode", "USD").put("fractionDigits", 2)))
        val item = HumbleStore.item(p)!!
        assertEquals("product:celeste", item.id)
        assertEquals(75, item.discountPercent)
        assertTrue(item.isDiscounted)
        assertFalse(item.isFree)
        assertEquals("windows,osx", item.tags)
        assertEquals("https://www.humblebundle.com/store/celeste", item.storeUrl)
        assertTrue(HumbleStore.isProduct(item))
    }
}
