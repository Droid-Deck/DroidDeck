package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.formatBytes
import com.droiddeck.launcher.stores.humble.HumbleBuild
import com.droiddeck.launcher.stores.humble.HumbleBuilds
import com.droiddeck.launcher.stores.humble.HumbleLibrary
import com.droiddeck.launcher.stores.humble.HumbleUpdates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val CHOOSE = "choose"

@Composable
internal fun HumbleCheckButton(installed: InstalledStoreGame) {
    val ctx = LocalContext.current
    IconAction(Icons.Filled.Refresh, stringResource(R.string.store_check_updates), "game:check-updates", enabled = HumbleUpdates.checkingKey == null, frosted = true) {
        HumbleUpdates.checkGame(ctx, installed)
    }
}

@Composable
internal fun HumbleUpdateButton(installed: InstalledStoreGame, enabled: Boolean) {
    val ctx = LocalContext.current
    val update = HumbleUpdates.available[installed.key] ?: return
    SecondaryButton(stringResource(R.string.common_update) + update.size.takeIf { it > 0 }?.let { " · " + formatBytes(it) }.orEmpty(), enabled = enabled) {
        HumbleUpdates.start(ctx, installed, update)
    }
}

@Composable
internal fun HumbleVersionButton(installed: InstalledStoreGame, enabled: Boolean) {
    SecondaryButton(stringResource(R.string.stores_itch_pick_title), enabled = enabled) {
        val item = HumbleUpdates.itemFor(installed, "")
        StoresState.humblePicking = item.copy(extra = item.extra - HumbleLibrary.BUILD + (CHOOSE to "1"))
    }
}

/** Humble lists a download per platform, often several files each (32/64-bit, archive or installer); this picks one. */
@Composable
internal fun HumbleBuildPicker(requested: CatalogItem, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext
    val colors = MaterialTheme.colorScheme
    val shown = rememberShown(onDismiss)
    val close = { shown.targetState = false }
    var loaded by remember(requested) { mutableStateOf<List<HumbleBuild>?>(null) }

    val install: (HumbleBuild) -> Unit = install@{ build ->
        if (!shown.targetState) return@install
        val tagged = requested.copy(
            extra = requested.extra - CHOOSE + (HumbleLibrary.BUILD to build.id),
            sizeBytes = build.file.size.takeIf { it > 0 } ?: requested.sizeBytes,
        )
        close()
        StoresState.requestInstall(ctx, tagged)
    }

    LaunchedEffect(requested) {
        val itemId = requested.extra[HumbleLibrary.ITEM_ID].orEmpty()
        val variants = withContext(Dispatchers.IO) { itemId.takeIf { it.isNotBlank() }?.let { HumbleLibrary.refresh(app, it) } }
            ?: HumbleLibrary.variants(requested)
        val builds = HumbleBuilds.all(variants)
        loaded = builds
        if (requested.extra[CHOOSE] != "1" && shown.targetState) builds.filter { it.installable }.singleOrNull()?.let { install(it) }
    }

    AppDialog(shown, close, "humbleBuilds", wide = false, maxWidth = 480.dp) {
        DialogTitleRow(stringResource(R.string.stores_itch_pick_title), close)
        Text(requested.title, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val list = loaded
        when {
            list == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            list.isEmpty() -> Text(stringResource(R.string.stores_itch_pick_none), fontSize = 13.sp, color = colors.onSurfaceVariant)
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                for (build in list) key(build.id) { BuildRow(requested, build) { install(build) } }
            }
        }
    }
}

@Composable
private fun BuildRow(item: CatalogItem, build: HumbleBuild, onInstall: () -> Unit) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val detail = listOfNotNull(
        platformName(build.platform),
        build.file.name.takeIf { it.isNotBlank() && !it.equals(build.file.filename, ignoreCase = true) },
        build.file.size.takeIf { it > 0 }?.let { formatBytes(it) },
    ).joinToString(" · ")
    ListRow(enabled = build.installable || item.storeUrl.isNotBlank(), onClick = { if (build.installable) onInstall() else openStoreUrl(ctx, item) }) {
        Column(Modifier.weight(1f)) {
            Text(build.file.filename, fontSize = 13.sp, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, fontSize = 11.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(stringResource(if (build.installable) R.string.stores_install else R.string.stores_itch_build_linux_soon), fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun platformName(platform: String): String = when (platform) {
    "windows" -> stringResource(R.string.stores_itch_build_windows)
    "linux" -> stringResource(R.string.stores_itch_build_linux)
    "osx" -> stringResource(R.string.stores_itch_build_macos)
    "android" -> "Android"
    else -> platform
}

internal fun humbleNeedsPicker(item: CatalogItem): Boolean =
    item.store == Store.HUMBLE && item.extra[HumbleLibrary.BUILD].isNullOrEmpty() &&
        HumbleBuilds.all(HumbleLibrary.variants(item)).let { all -> all.count { it.installable } != 1 || all.size > 1 }
