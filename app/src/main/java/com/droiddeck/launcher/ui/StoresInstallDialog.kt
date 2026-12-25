package com.droiddeck.launcher.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.SdCard
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreLanguage
import com.droiddeck.launcher.stores.StoreSizes
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamStore
import com.droiddeck.launcher.stores.formatBytes
import com.droiddeck.launcher.stores.gog.GogDownloadManager
import com.droiddeck.launcher.stores.gog.GogMac
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun InstallWhereDialog(item: CatalogItem, macBuild: GogMac.Build? = rememberMacBuild(item.id.takeIf { item.store == Store.GOG }), onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val shown = rememberShown(onDismiss)
    val close = { shown.targetState = false }
    val targets = remember { StoreInstallRoot.targets(ctx) }
    val remembered = remember { SessionPrefs.storesInstallTarget(ctx) }
    val defaultIndex = targets.indexOfFirst { it.root.absolutePath == remembered }.coerceAtLeast(0)
    val focus = remember { List(targets.size) { FocusRequester() } }
    val askLanguage = StoreLanguage.selectable(item.store)
    val preferredLanguage = StoreLanguage.preferredCode(ctx)
    var windowsLanguages by remember { mutableStateOf(StoreLanguage.fallbackList(item.store)) }
    var mac by remember { mutableStateOf(item.extra[StoreGameSidecar.PLATFORM] == StoreGameSidecar.MAC) }
    val build = macBuild?.takeIf { mac }
    val languages = build?.languages?.ifEmpty { null } ?: windowsLanguages
    var wanted by remember(preferredLanguage) { mutableStateOf(preferredLanguage) }
    val chosen = StoreLanguage.pick(languages, wanted)
    val selected = if (build == null) item.copy(extra = item.extra.filterValues { mac || it != StoreGameSidecar.MAC }) else item.copy(
        sizeBytes = build.installedBytes(chosen), extra = item.extra + (StoreGameSidecar.PLATFORM to StoreGameSidecar.MAC))
    LaunchedEffect(Unit) { focusWithinFrames({ false }) { focus[defaultIndex] } }
    LaunchedEffect(item.key) {
        if (item.store != Store.GOG) return@LaunchedEffect
        val listed = withContext(Dispatchers.IO) { GogDownloadManager.listLanguages(ctx, item.id) }
        if (listed.isNotEmpty()) windowsLanguages = listed
    }
    AppDialog(shown, close, "installWhere", wide = false, maxWidth = if (targets.size > 2) 600.dp else 440.dp) {
        Rise(0) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.stores_install_title, item.title), fontSize = 15.sp, color = colors.onBackground,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Text(
                    stringResource(R.string.common_cancel), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurfaceVariant,
                    modifier = Modifier.clip(Shape12).focusGlide().clickable(role = Role.Button, onClick = close).controllerConfirm(onClick = close).padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        if (macBuild != null) Rise(1) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoiceRow(stringResource(R.string.stores_install_build), listOf(false, true), mac, { gogBuildName(it) }) { mac = it }
                if (mac) Text(stringResource(R.string.gog_mac_hint), fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
        }
        if (askLanguage) Rise(1) {
            ChoiceRow(stringResource(R.string.stores_install_language), languages, chosen, { StoreLanguage.displayName(it).ifEmpty { it } }) { wanted = it }
        }
        Rise(if (askLanguage) 2 else 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                targets.forEachIndexed { i, t ->
                    val needed = com.droiddeck.launcher.stores.StoreInstallRoot.estimatedBytesNeeded(selected)
                    val freeBytes = t.freeBytes
                    val isLow = com.droiddeck.launcher.stores.StoreInstallRoot.insufficientSpace(needed, freeBytes)
                    val freeText = if (freeBytes < 0L) {
                        stringResource(R.string.stores_target_free_unknown)
                    } else if (isLow) {
                        stringResource(R.string.stores_storage_low, formatBytes(freeBytes), formatBytes(needed))
                    } else {
                        stringResource(R.string.stores_target_free, formatBytes(freeBytes))
                    }
                    TargetRow(
                        label = if (t.removable) t.label else stringResource(R.string.stores_target_internal),
                        free = freeText,
                        removable = t.removable, folder = t.folder, focus = focus[i],
                        warning = isLow, modifier = Modifier.weight(1f),
                    ) {
                        SessionPrefs.setStoresInstallTarget(ctx, t.root.absolutePath)
                        StoresState.install(ctx, selected, t.root, if (askLanguage) chosen else null)
                        close()
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> ChoiceRow(label: String, options: List<T>, chosen: T, name: @Composable (T) -> String, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.weight(1f)) {
            ValueChip(name(chosen), open, modifier = Modifier.fillMaxWidth()) { open = !open }
            AnchoredMenu(open, { open = false }, title = label, compact = true) { first ->
                options.forEachIndexed { i, option ->
                    MenuItem(name(option), checked = option == chosen, focusRequester = if (i == 0) first else null) {
                        onPick(option)
                        open = false
                    }
                }
            }
        }
    }
}

@Composable
internal fun gogBuildName(mac: Boolean): String = stringResource(if (mac) R.string.stores_itch_build_macos else R.string.stores_itch_build_windows)

/** The macOS build of the GOG game [id] when it can run here; null while unknown, and without a [id]. */
@Composable
internal fun rememberMacBuild(id: String?): GogMac.Build? {
    val app = LocalContext.current.applicationContext
    val build by produceState<GogMac.Build?>(null, id) {
        value = null
        if (id == null) return@produceState
        value = withContext(Dispatchers.IO) { runCatching { GogMac.known(app, id) }.getOrNull() }
        withContext(Dispatchers.IO) { runCatching { GogMac.find(app, id) } }.onSuccess { value = it }
    }
    return build
}

@Composable
internal fun SteamInstallWhereDialog(item: CatalogItem, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val shown = rememberShown(onDismiss)
    val close = { shown.targetState = false }
    val destinations by produceState<SteamClient.Destinations?>(null, item.key) {
        value = withContext(Dispatchers.IO) {
            runCatching { SteamClient.destinations(ctx) }.getOrElse { SteamClient.Destinations(emptyList(), emptyList()) }
        }
    }
    val needed by produceState(StoreSizes.size(item), item.key) {
        val bytes = withContext(Dispatchers.IO) { runCatching { SteamStore.plannedBytes(ctx, item) }.getOrDefault(0L) }
        if (bytes > 0L) value = bytes
    }
    val list = destinations?.targets
    val focus = remember(list?.size) { List(list?.size ?: 0) { FocusRequester() } }
    LaunchedEffect(focus) { if (focus.isNotEmpty()) focusWithinFrames({ false }) { focus[0] } }
    AppDialog(shown, close, "steamInstallWhere", wide = false, maxWidth = 440.dp) {
        Rise(0) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.stores_install_title, item.title), fontSize = 15.sp, color = colors.onBackground,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Text(
                    stringResource(R.string.common_cancel), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurfaceVariant,
                    modifier = Modifier.clip(Shape12).focusGlide().clickable(role = Role.Button, onClick = close).controllerConfirm(onClick = close).padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        Rise(1) {
            when {
                list == null -> androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
                list.isEmpty() -> Note(stringResource(R.string.game_sync_err_steam_library))
                else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    list.forEachIndexed { i, t ->
                        val isLow = StoreInstallRoot.insufficientSpace(needed, t.freeBytes)
                        val freeText = when {
                            t.freeBytes < 0L -> stringResource(R.string.stores_target_free_unknown)
                            isLow -> stringResource(R.string.stores_storage_low, formatBytes(t.freeBytes), formatBytes(needed))
                            else -> stringResource(R.string.stores_target_free, formatBytes(t.freeBytes))
                        }
                        TargetRow(
                            label = t.label, free = freeText, removable = t.removable, folder = t.folder, focus = focus[i],
                            modifier = Modifier.fillMaxWidth(), warning = isLow,
                        ) {
                            SteamStore.install(ctx, item, t)
                            close()
                        }
                    }
                }
            }
        }
        val awaiting = destinations?.awaitingRegistration.orEmpty()
        if (awaiting.isNotEmpty()) Rise(2) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    awaiting.joinToString { it.label.ifBlank { it.host.name } },
                    fontSize = 13.sp, color = colors.onSurfaceVariant,
                )
                Note(stringResource(R.string.steam_install_library_needs_registration))
            }
        }
    }
}

@Composable
private fun TargetRow(label: String, free: String, removable: Boolean, folder: Boolean, focus: FocusRequester, modifier: Modifier, warning: Boolean = false, onPick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier.height(IntrinsicSize.Min).focusRequester(focus).clip(Shape12)
            .background(if (hot) pal.signal.copy(alpha = 0.14f) else colors.surface.copy(alpha = 0.6f))
            .glideBorder(hot, Shape12, pal.signal, pal.line)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onPick)
            .controllerConfirm(onClick = onPick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Icon(if (folder) Icons.Outlined.Folder else if (removable) Icons.Outlined.SdCard else Icons.Outlined.Smartphone, null, tint = if (hot) pal.signal else colors.onBackground, modifier = Modifier.fillMaxHeight().aspectRatio(1f))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(free, fontSize = 12.sp, color = if (warning) colors.error else colors.onSurfaceVariant, maxLines = 2)
        }
    }
}
