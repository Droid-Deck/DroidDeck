package com.droiddeck.launcher.stores.xbox

import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class XboxContentOffersTest {
    private val gameId = "9AAAAAAAAAAA"
    private val addOnId = "9BBBBBBBBBBB"
    private val family = "Studio.Game_abc"
    private val base = InstalledStoreGame(StoreGameSidecar(Store.XBOX, gameId, "Game", "game.exe"), File("/nowhere/game"))

    private fun manifest(related: List<String> = emptyList()) =
        XboxManifest.Info(gameId, "Studio.Game", "CN=Studio", "1.0.0.0", "", related, listOf("game.exe"), "")

    private fun pkg(platform: String, format: String, contentId: String, own: String, main: String? = null) = JSONObject()
        .put("PackageFormat", format).put("ContentId", contentId).put("PackageFamilyName", own)
        .put("MaxDownloadSizeInBytes", 10L).put("MainPackageFamilyNameForDlc", main ?: JSONObject.NULL)
        .put("PlatformDependencies", JSONArray().put(JSONObject().put("PlatformName", platform)))

    private fun product(id: String, type: String, packages: List<JSONObject>, parent: String? = null, relationship: String = "addOnParent") = JSONObject()
        .put("ProductId", id).put("ProductType", type)
        .put("LocalizedProperties", JSONArray().put(JSONObject().put("ProductTitle", "Title $id")))
        .put("MarketProperties", JSONArray().put(JSONObject().put("RelatedProducts", JSONArray().also { list ->
            parent?.let { list.put(JSONObject().put("RelatedProductId", it).put("RelationshipType", relationship)) }
        })))
        .put("DisplaySkuAvailabilities", JSONArray().put(JSONObject().put("Sku", JSONObject().put("Properties",
            JSONObject().put("IsTrial", false).put("Packages", JSONArray(packages))))))

    private val game = product(gameId, "Game", listOf(pkg("Windows.Desktop", "MSIXVC", "1".repeat(36), family)))
    private fun addOn(parent: String? = gameId, main: String = family, relationship: String = "addOnParent") = product(addOnId, "Durable", listOf(
        pkg("Windows.Xbox", "XVC", "2".repeat(36), "", main),
        pkg("Windows.Desktop", "MSIXVC", "3".repeat(36), "Studio.AddOn_abc", main)), parent, relationship)

    private fun offers(addOn: JSONObject, info: XboxManifest.Info = manifest(), licenses: Map<String, String> = mapOf(addOnId to "owned")) =
        XboxContent.offers(base, info, listOf(game, addOn), licenses, "US")

    @Test fun anAddOnTheManifestDoesNotNameIsOfferedFromTheCatalogue() {
        val offer = offers(addOn()).single()
        assertEquals(addOnId, offer.item.id)
        assertEquals("3".repeat(36), offer.item.extra["contentId"])
        assertTrue(XboxContent.belongs(offer.item, manifest()))
    }

    @Test fun anAddOnTheManifestNamesIsStillOffered() {
        val info = manifest(listOf(addOnId))
        val offer = offers(addOn(parent = null), info).single()
        assertTrue(XboxContent.belongs(offer.item, info))
        assertFalse(XboxContent.belongs(offer.item, manifest()))
    }

    @Test fun otherProductsAreNotOffered() {
        assertEquals(emptyList<Any>(), offers(addOn(parent = "9CCCCCCCCCCC")))
        assertEquals(emptyList<Any>(), offers(addOn(relationship = "Bundle")))
        assertEquals(emptyList<Any>(), offers(addOn(main = "Studio.Other_abc")))
        assertEquals(emptyList<Any>(), offers(addOn(), licenses = emptyMap()))
        assertEquals(emptyList<Any>(), offers(product(addOnId, "Durable", emptyList(), gameId)))
    }

    @Test fun aFailedLookupKeepsTheAddOnsFoundBefore() {
        val asked = mutableListOf<Int>()
        val found = XboxContent.collect(List(250) { "id$it" }) { ids, keep ->
            asked += ids.size
            keep(listOf(JSONObject().put("ProductId", "id${asked.size * 100 - 99}")))
            if (asked.size == 1) keep(listOf(JSONObject().put("ProductId", "id0")))
            if (asked.size == 2) error("offline")
        }
        assertEquals(listOf(100, 100), asked)
        assertEquals(listOf("id0", "id1", "id101"), found.map { it.getString("ProductId") })
    }

    @Test fun onlyTheLatestRequestIsShown() {
        val other = XboxContent.Plan(InstalledStoreGame(base.sidecar, File("/nowhere/other")), emptyList())
        val first = XboxContent.begin()
        val second = XboxContent.begin()
        XboxContent.show(second, other)
        XboxContent.show(first, XboxContent.Plan(base, emptyList(), "offline"))
        assertEquals(other, XboxContent.plan)
        XboxContent.dismiss()
        XboxContent.show(second, other)
        assertEquals(null, XboxContent.plan)
    }

    @Test fun aManifestWithoutAStoreIdAcceptsNoAddOn() {
        val item = offers(addOn()).single().item
        assertFalse(XboxContent.belongs(item.copy(extra = item.extra + ("addOnParent" to "")), manifest().copy(storeId = "")))
    }
}
