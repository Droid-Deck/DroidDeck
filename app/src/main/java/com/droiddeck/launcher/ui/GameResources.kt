package com.droiddeck.launcher.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.runtime.BattleNet
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.ea.EaLibrary
import com.droiddeck.launcher.stores.gamejolt.GameJoltApi
import com.droiddeck.launcher.stores.humble.HumbleApi
import com.droiddeck.launcher.stores.humble.HumbleLibrary
import com.droiddeck.launcher.stores.rockstar.RockstarTitles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder

internal data class GameResource(
    @StringRes val label: Int,
    val url: String,
    @StringRes val detail: Int? = null,
    val labelArg: String? = null,
)

private val GENERIC_STORE_URLS = setOf(
    EaLibrary.STORE_URL.trimEnd('/').lowercase(),
    "https://gaming.amazon.com/home",
    HumbleApi.LIBRARY.trimEnd('/').lowercase(),
    "https://store.rockstargames.com",
)

internal fun safeHttpUrl(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()
    if ((scheme != "https" && scheme != "http") || uri.host.isNullOrBlank()) return null
    return trimmed
}

private fun specificStoreUrl(raw: String?): String? {
    val safe = safeHttpUrl(raw) ?: return null
    if (safe.trimEnd('/').lowercase() in GENERIC_STORE_URLS) return null
    val uri = URI(safe)
    val host = uri.host.lowercase()
    val path = uri.path.orEmpty().trimEnd('/').lowercase()
    if (host == "store.epicgames.com" && (path == "/browse" || path.endsWith("/browse"))) return null
    if (host == "www.gog.com" || host == "gog.com") {
        val segments = path.split('/').filter { it.isNotEmpty() }
        val gameIdx = segments.indexOf("game")
        if (gameIdx >= 0) {
            val slug = segments.getOrNull(gameIdx + 1)
            if (slug.isNullOrEmpty() || slug.all(Char::isDigit)) return null
        }
    }
    return safe
}

private fun safePathSegment(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val decoded = StringBuilder(trimmed.length)
    var i = 0
    while (i < trimmed.length) {
        val c = trimmed[i]
        val ch = if (c == '%') {
            if (i + 2 >= trimmed.length) return null
            val byte = trimmed.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
            i += 3
            byte.toChar()
        } else {
            i++
            c
        }
        if (ch.isISOControl() || ch.isWhitespace() || ch == '/' || ch == '\\' || ch == '?' || ch == '#' || ch == '%') return null
        decoded.append(ch)
    }
    val plain = decoded.toString()
    if (plain == "." || plain == "..") return null
    return trimmed
}

private fun resolveStore(
    game: Library.SteamGame?,
    store: Store?,
    item: CatalogItem?,
    listed: CatalogItem?,
    installed: InstalledStoreGame?,
): Store? {
    if (store != null) return store
    if (item != null) return item.store
    if (listed != null) return listed.store
    if (installed != null) return installed.sidecar.store
    if (game != null) {
        if (Library.fromSteamClient(game)) return Store.STEAM
        return Store.byId(game.source)
    }
    return null
}

internal fun storePageUrl(
    game: Library.SteamGame?,
    store: Store? = null,
    storeId: String? = null,
    item: CatalogItem? = null,
    listed: CatalogItem? = null,
    installed: InstalledStoreGame? = null,
    resolvedStoreUrl: String? = null,
): String? {
    val resolvedStore = resolveStore(game, store, item, listed, installed) ?: return null
    val resolvedId = (storeId ?: item?.id ?: listed?.id ?: installed?.sidecar?.id ?: game?.storeId)?.trim().orEmpty()
    // Shelf/search items carry canonical store page URLs merged by StoreFront.markOwned.
    specificStoreUrl(listed?.storeUrl)?.let { return it }
    specificStoreUrl(item?.storeUrl)?.let { return it }
    specificStoreUrl(resolvedStoreUrl)?.let { return it }
    return when (resolvedStore) {
        Store.STEAM -> {
            val appId = game?.takeIf { Library.fromSteamClient(it) && it.appId > 0 }?.appId
                ?: resolvedId.toIntOrNull()?.takeIf { it > 0 }
            appId?.let { "https://store.steampowered.com/app/$it/" }
        }
        Store.GOG -> safePathSegment(resolvedId)?.takeUnless { it.all(Char::isDigit) }?.let { "https://www.gog.com/en/game/$it" }
        Store.XBOX -> safePathSegment(resolvedId)?.let { "https://www.xbox.com/games/store/$it" }
        Store.GAMEJOLT -> safePathSegment(resolvedId)?.let { GameJoltApi.pageUrl("game", it) }
        Store.BATTLENET -> resolvedId.takeIf { it.isNotEmpty() }
            ?.let { BattleNet.title(it) ?: BattleNet.titleForProduct(it) }
            ?.shop?.takeIf { it.isNotBlank() }
            ?.let { "https://us.shop.battle.net/en-us/product/$it" }
        Store.ROCKSTAR -> resolvedId.takeIf { it.isNotEmpty() }
            ?.let { RockstarTitles.byId(it)?.page }
            ?.let(::specificStoreUrl)
        Store.HUMBLE -> installed?.sidecar?.extra?.get(HumbleLibrary.ITEM_ID)
            ?.let(::safePathSegment)
            ?.let { "${HumbleApi.LIBRARY}/content/$it" }
        Store.EPIC, Store.ITCH, Store.UBISOFT, Store.EA, Store.AMAZON, Store.NEXON -> null
    }?.let(::specificStoreUrl)
}

internal fun storePageLink(
    game: Library.SteamGame?,
    store: Store? = null,
    storeId: String? = null,
    item: CatalogItem? = null,
    listed: CatalogItem? = null,
    installed: InstalledStoreGame? = null,
    resolvedStoreUrl: String? = null,
): GameResource? {
    val resolvedStore = resolveStore(game, store, item, listed, installed) ?: return null
    val url = storePageUrl(game, store, storeId, item, listed, installed, resolvedStoreUrl) ?: return null
    return GameResource(R.string.stores_view_on, url, labelArg = resolvedStore.shortLabel)
}

internal fun gameResources(
    title: String,
    game: Library.SteamGame?,
    store: Store? = null,
    storeId: String? = null,
    item: CatalogItem? = null,
    listed: CatalogItem? = null,
    installed: InstalledStoreGame? = null,
    resolvedStoreUrl: String? = null,
): List<GameResource> {
    val storeLink = storePageLink(game, store, storeId, item, listed, installed, resolvedStoreUrl)
    if (title.isBlank()) return listOfNotNull(storeLink)
    val query = URLEncoder.encode(title.trim(), "UTF-8").replace("+", "%20")
    val steamId = game?.takeIf { Library.fromSteamClient(it) && it.appId > 0 }?.appId
        ?: storeId?.takeIf { store == Store.STEAM }?.toIntOrNull()?.takeIf { it > 0 }
    return buildList {
        if (storeLink != null) add(storeLink)
        add(GameResource(R.string.game_resource_pcgw, "https://www.pcgamingwiki.com/w/index.php?search=$query"))
        add(GameResource(R.string.game_resource_guides, "https://gamefaqs.gamespot.com/search?game=$query"))
        if (steamId != null) {
            add(GameResource(R.string.game_resource_protondb, "https://www.protondb.com/app/$steamId", R.string.game_resource_protondb_detail))
            add(GameResource(R.string.game_resource_steam_cloud, "https://store.steampowered.com/account/remotestorageapp/?appid=$steamId", R.string.game_resource_steam_cloud_detail))
        }
        add(GameResource(R.string.game_resource_search, "https://www.google.com/search?q=$query"))
    }
}

@Composable
internal fun rememberResolvedStoreUrl(
    game: Library.SteamGame?,
    store: Store?,
    storeId: String?,
    item: CatalogItem?,
    listed: CatalogItem?,
    installed: InstalledStoreGame?,
): String? {
    val immediate = remember(game, store, storeId, item, listed, installed) {
        storePageUrl(game, store, storeId, item, listed, installed)
    }
    if (immediate != null) return immediate
    val resolvedStore = resolveStore(game, store, item, listed, installed) ?: return null
    val lookupItem = item ?: listed ?: run {
        val id = (storeId ?: installed?.sidecar?.id ?: game?.storeId)?.trim().orEmpty()
        if (id.isEmpty()) return null
        val title = game?.name ?: installed?.sidecar?.title ?: ""
        CatalogItem(resolvedStore, id, title, null, extra = installed?.sidecar?.extra.orEmpty())
    }
    val ctx = LocalContext.current.applicationContext
    val key = resolvedStore to lookupItem.id
    val resolved by produceState<Pair<Pair<Store, String>, String>?>(
        initialValue = null,
        keys = arrayOf(key, lookupItem.storeUrl, lookupItem.extra["slug"], lookupItem.extra["baseSlug"], lookupItem.extra["productName"]),
    ) {
        value = withContext(Dispatchers.IO) {
            runCatching { StoresState.resolveStoreUrl(ctx, resolvedStore, lookupItem) }.getOrNull()
                ?.let(::specificStoreUrl)
        }?.let { key to it }
    }
    return resolved?.takeIf { it.first == key }?.second
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun GameResourcesRow(
    title: String,
    game: Library.SteamGame?,
    store: Store? = null,
    storeId: String? = null,
    item: CatalogItem? = null,
    listed: CatalogItem? = null,
    installed: InstalledStoreGame? = null,
    resolvedStoreUrl: String? = null,
    modifier: Modifier = Modifier,
) {
    val links = remember(title, game, store, storeId, item, listed, installed, resolvedStoreUrl) {
        gameResources(title, game, store, storeId, item, listed, installed, resolvedStoreUrl)
    }
    if (links.isEmpty()) return
    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        links.forEach { ResourceLink(it) }
    }
}

@Composable
private fun ResourceLink(link: GameResource) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    val source = remember { MutableInteractionSource() }
    val hot = rememberHot(source)
    val glass = LocalGlass.current != null
    val shape = if (glass) RoundedCornerShape(99.dp) else RoundedCornerShape(8.dp)
    val label = if (link.labelArg != null) stringResource(link.label, link.labelArg) else stringResource(link.label)
    val description = listOfNotNull(label, link.detail?.let { stringResource(it) }, stringResource(R.string.game_resources_browser)).joinToString(". ")
    val open = { openUrl(ctx, link.url) }
    val tint = if (hot) pal.signal else pal.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier.paneItem("resource:${link.label}").heightIn(min = 34.dp).clip(shape)
            .background(if (hot) pal.signal.copy(alpha = 0.14f) else if (glass) Color.White.copy(alpha = 0.07f) else Color.Transparent)
            .glideBorder(hot, shape, pal.signal, restColor = if (glass) Color.White.copy(alpha = 0.12f) else Color.Transparent)
            .semantics { contentDescription = description }
            .hoverable(source).clickable(interactionSource = source, indication = LocalIndication.current, role = Role.Button, onClick = open)
            .controllerConfirm(onClick = open).padding(horizontal = if (glass) 11.dp else 8.dp),
    ) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (glass && !hot) MaterialTheme.colorScheme.onBackground else tint, maxLines = 1)
        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, tint = tint.copy(alpha = 0.65f), modifier = Modifier.size(11.dp))
    }
}
