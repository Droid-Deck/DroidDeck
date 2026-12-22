package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreFront
import com.droiddeck.launcher.stores.StoreShelves
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/** The Humble Store's DRM-free games, from the store's own search, for the Stores tab's shelves and search. */
internal object HumbleStore {
    private const val PRODUCT = "product"
    private const val GAME_PRODUCT = "storefront-game-product"

    private var front: StoreFront? = null

    fun front(context: Context): StoreFront {
        val app = context.applicationContext
        return front ?: StoreFront(Store.HUMBLE, { HumblePrefs.get(app) }, { fetch(app) }).also { front = it }
    }

    private fun fetch(app: Context): StoreFront.Catalog {
        fun shelf(sort: String) = HumbleApi.search(app, "", 1, sort)?.products.orEmpty().mapNotNull(::item)
        val newest = shelf("newest")
        val deals = shelf("top-discounts").filter { it.isDiscounted }
        val trending = shelf("bestselling")
        val free = shelf("price").filter { it.isFree }
        return StoreFront.Catalog(StoreShelves(newest, deals, free, trending, art = trending.mapNotNull { it.imageUrl }.take(8)))
    }

    fun search(context: Context, query: String): List<CatalogItem> {
        val out = ArrayList<CatalogItem>()
        for (page in 1..2) {
            val result = HumbleApi.search(context.applicationContext, query, page) ?: break
            out += result.products.mapNotNull(::item)
            if (page >= result.totalPages) break
        }
        StoresState.logLine("Humble search: \"$query\" returned ${out.size} games")
        return out.distinctBy { it.id }
    }

    fun item(p: JSONObject): CatalogItem? {
        if (p.optString("productType").let { it.isNotEmpty() && it != GAME_PRODUCT }) return null
        val slug = p.optString("slug").ifBlank { p.optString("productKey") }.ifBlank { return null }
        val title = p.optString("title").trim().ifBlank { return null }
        val price = p.optJSONObject("displayPrice")
        val current = price?.optJSONObject("currentPrice")
        val base = price?.optJSONObject("basePrice")
        val cents = current?.optLong("centAmount", -1L) ?: -1L
        val baseCents = base?.optLong("centAmount", -1L) ?: -1L
        val discount = if (cents >= 0 && baseCents > cents) ((baseCents - cents) * 100 / baseCents).toInt() else 0
        val platforms = strings(p, "platforms").map { HumbleVariant.platform(it) }
        val image = p.optString("titleImageUrl").ifBlank { p.optString("thumbnail") }.takeIf { it.startsWith("https://") }
        return CatalogItem(
            store = Store.HUMBLE, id = "$PRODUCT:$slug", title = title, imageUrl = image,
            tags = platforms.joinToString(","), isFree = cents == 0L, hasPrice = cents >= 0,
            finalPrice = if (cents >= 0) money(cents, current) else "", originalPrice = if (discount > 0) money(baseCents, base) else "",
            discountPercent = discount, storeUrl = HumbleApi.SITE + p.optString("url").ifBlank { "/store/$slug" },
            releaseDate = p.optString("releaseDate").takeUnless { it == "\$undefined" }.orEmpty(),
            extra = mapOf("slug" to slug, "platforms" to platforms.joinToString(",")),
        )
    }

    fun isProduct(item: CatalogItem): Boolean = item.id.startsWith("$PRODUCT:")

    private fun strings(o: JSONObject, key: String): List<String> {
        val a = o.optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    private fun money(cents: Long, price: JSONObject?): String {
        val code = price?.optString("currencyCode").orEmpty().ifBlank { "USD" }
        val digits = price?.optInt("fractionDigits", 2) ?: 2
        return runCatching {
            NumberFormat.getCurrencyInstance(Locale.getDefault()).apply { currency = Currency.getInstance(code) }
                .format(cents / Math.pow(10.0, digits.toDouble()))
        }.getOrDefault("$code ${cents / 100}.${"%02d".format(cents % 100)}")
    }
}
