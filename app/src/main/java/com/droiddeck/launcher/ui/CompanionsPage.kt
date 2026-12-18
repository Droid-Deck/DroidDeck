package com.droiddeck.launcher.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionCatalog
import com.droiddeck.launcher.companion.CompanionGameFiles
import com.droiddeck.launcher.companion.CompanionStore
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.frontend.SteamAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val COMPANIONS_TAB = "companions"

internal enum class CompanionFilter { ALL, INSTALLED, YOURS, UPDATES }

internal object CompanionsView {
    var query by mutableStateOf("")
    var filter by mutableStateOf(CompanionFilter.ALL)
    var open by mutableStateOf<String?>(null)
    val grid = LazyGridState()
}

/** One tile of the Companions tab: a package and, for each of its games, which package that game has on. */
internal data class CompanionCard(val offer: CompanionOffer, val author: String, val version: String, val description: String, val onFor: List<Long>)

internal fun CompanionCard.matches(filter: CompanionFilter, owned: Set<Long>): Boolean = when (filter) {
    CompanionFilter.ALL -> true
    CompanionFilter.INSTALLED -> offer.installed
    CompanionFilter.YOURS -> offer.games.any { it in owned }
    CompanionFilter.UPDATES -> offer.update
}

internal fun CompanionCard.matches(query: String, names: Map<Long, String>): Boolean = query.isBlank() || query.trim().split(Regex("\\s+")).all { word ->
    offer.name.contains(word, true) || author.contains(word, true) || offer.games.any { names[it]?.contains(word, true) == true }
}

private val CompanionTileWidth = 180.dp

@Composable
internal fun CompanionsPage(modifier: Modifier) {
    val context = LocalContext.current
    val library = rememberCompanionLibrary()
    val jobs = rememberCompanionJobs()
    val revision = CompanionStore.revision.intValue
    val enabled = remember(revision) { CompanionStore.enabledGames(context) }
    val cards = remember(library.installed, library.catalog, library.names, library.verified, library.labels, enabled) {
        val entries = library.catalog.orEmpty().associateBy { it.id }
        val manifests = library.installed.associate { it.manifest.id to it.manifest }
        companionOffers(library.installed, library.catalog.orEmpty(), enabled.values.toSet(), library.names, library.verified, library.labels)
            .map { offer ->
                val manifest = manifests[offer.id]
                val entry = entries[offer.id]
                CompanionCard(
                    offer, author = manifest?.author ?: entry?.author.orEmpty(), version = manifest?.version ?: entry?.version.orEmpty(),
                    description = manifest?.description?.ifEmpty { null } ?: entry?.description.orEmpty(),
                    onFor = offer.games.filter { enabled[it] == offer.id },
                )
            }
    }
    val opened = CompanionsView.open?.let { id -> cards.firstOrNull { it.offer.id == id } }
    if (opened != null) {
        BackHandler { CompanionsView.open = null }
        CompanionDetail(opened, library, jobs, enabled, modifier)
        return
    }
    val owned = library.names.keys
    val searched = remember(cards, CompanionsView.query, library.names) { cards.filter { it.matches(CompanionsView.query, library.names) } }
    val shown = remember(searched, CompanionsView.filter, owned) { searched.filter { it.matches(CompanionsView.filter, owned) } }
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        ModeHeader(
            stringResource(R.string.rail_companions), CompanionsView.query, { CompanionsView.query = it },
            placeholder = stringResource(R.string.companions_search), inlineWhenStacked = true,
            lead = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(end = 4.dp)) {
                    Text(stringResource(R.string.rail_companions), fontSize = if (LocalNarrowPane.current) 20.sp else 24.sp, fontWeight = FontWeight.Bold,
                        color = colors.onBackground, maxLines = 1)
                    Text(shown.size.toString(), fontSize = 13.sp, color = colors.onSurfaceVariant, maxLines = 1, modifier = Modifier.testTag("companions-count"))
                }
            },
        ) { DisplayButton() }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CompanionFilter.entries.forEach { f ->
                val n = searched.count { it.matches(f, owned) }
                if (f != CompanionFilter.UPDATES || n > 0 || CompanionsView.filter == f) {
                    TabChip("${filterLabel(f)} · $n", CompanionsView.filter == f, Modifier.testTag("companions-filter-${f.name.lowercase()}")) { CompanionsView.filter = f }
                }
            }
        }
        when {
            library.catalog == null && !library.catalogFailed && cards.isEmpty() ->
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp).height(3.dp))
            else -> {
                val level = LibraryDisplay.level
                LazyVerticalGrid(
                    columns = remember(level) { LevelCells(CompanionTileWidth, level) }, state = CompanionsView.grid,
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                    modifier = Modifier.fillMaxSize().testTag("companions-list"),
                ) {
                    if (shown.isEmpty()) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                        Note(stringResource(if (library.catalogFailed && cards.isEmpty()) R.string.companion_catalog_offline else R.string.companions_none_here))
                    }
                    items(shown, key = { it.offer.id }) { card ->
                        CompanionTile(card, library.names, first = card === shown.first()) { CompanionsView.open = card.offer.id }
                    }
                    item(key = "import", span = { GridItemSpan(maxLineSpan) }) { CompanionImport(library, jobs) }
                }
            }
        }
    }
}

@Composable
private fun filterLabel(f: CompanionFilter) = stringResource(when (f) {
    CompanionFilter.ALL -> R.string.companions_filter_all
    CompanionFilter.INSTALLED -> R.string.companions_filter_installed
    CompanionFilter.YOURS -> R.string.companions_filter_yours
    CompanionFilter.UPDATES -> R.string.companions_filter_updates
})

@Composable
private fun CompanionTile(card: CompanionCard, names: Map<Long, String>, first: Boolean, onOpen: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val offer = card.offer
    Column(
        Modifier.fillMaxWidth().testTag("companion-card-${offer.id}").paneItem("companion:${offer.id}").then(if (first) Modifier.paneEntry() else Modifier)
            .clip(RoundedCornerShape(10.dp)).glideBorder(hot, RoundedCornerShape(10.dp), pal.signal, pal.line)
            .hoverable(src).clickable(role = Role.Button, interactionSource = src, indication = LocalIndication.current, onClick = onOpen)
            .controllerConfirm(onClick = onOpen),
    ) {
        ArtCard(
            offer.name, wide = offer.art, tall = null, download = null, hot = hot, capsule = false, chip = null, showDetail = true,
            badge = {
                val state = when {
                    offer.update -> stringResource(R.string.companion_update) to ChipTone.DEAL
                    card.onFor.isNotEmpty() -> stringResource(R.string.companion_on) to ChipTone.OK
                    offer.installed -> stringResource(R.string.companions_filter_installed) to ChipTone.PLAIN
                    else -> null
                }
                if (state != null) Box(Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.7f)).testTag("companion-state-${offer.id}")) {
                    StateChip(headingUppercase(state.first), state.second, small = true)
                }
            },
        ) {
            // Package screenshots carry no title, so the name shows even when the library hides titles on art.
            if (!LibraryDisplay.title && !hot) Text(offer.name, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            val line = offer.games.firstNotNullOfOrNull { names[it] } ?: card.author
            Text(line, fontSize = 10.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal data class CompanionGameDetail(val name: String?, val ready: Boolean)

internal fun companionGameDetails(
    games: List<Long>, localNames: Map<Long, String>, cachedNames: Map<Long, String>,
    catalogNames: Map<Long, String>, hasGameFiles: (Long) -> Boolean,
): Map<Long, CompanionGameDetail> = games.associateWith { id ->
    val name = sequenceOf(localNames[id], catalogNames[id], cachedNames[id]).firstOrNull { !it.isNullOrBlank() }
    CompanionGameDetail(name, ready = hasGameFiles(id))
}

@Composable
private fun CompanionDetail(card: CompanionCard, library: CompanionLibrary, jobs: CompanionJobs, enabled: Map<Long, String>, modifier: Modifier) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val offer = card.offer
    val entry = library.catalog?.firstOrNull { it.id == offer.id }
    val pkg = library.installed.firstOrNull { it.manifest.id == offer.id }
    val busy = jobs.busy != null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val gameDetails by produceState<Map<Long, CompanionGameDetail>>(
        emptyMap(), lifecycle, offer.games, entry?.gameNames,
    ) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            value = withContext(Dispatchers.IO) {
                val installedNames = offer.games.mapNotNull { id ->
                    CompanionGameFiles.gameName(context, id)?.let { id to it }
                }.toMap()
                val missingIds = offer.games.filterNot { it in installedNames || entry?.gameNames?.containsKey(it) == true }
                    .mapNotNull { id -> id.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt() }
                val cachedNames = SteamAppInfo.infos(context, missingIds)
                    .mapKeys { (id, _) -> id.toLong() }.mapValues { (_, info) -> info.name }
                companionGameDetails(offer.games, installedNames, cachedNames, entry?.gameNames.orEmpty()) { id ->
                    CompanionGameFiles.gameDir(context, id) != null
                }
            }
        }
    }
    fun get() {
        if (entry != null) jobs.run(entry.name) {
            val installed = CompanionCatalog.install(context, entry)
            // A first install turns on for each installed game that has no package on yet; an update keeps what was chosen.
            if (!offer.installed) for (game in installed.manifest.steamApps) {
                if (CompanionGameFiles.gameDir(context, game) != null && CompanionStore.enabledId(context, game) == null) CompanionStore.setEnabled(context, game, installed.manifest.id)
            }
            null
        }
    }
    BoxWithConstraints(modifier) {
        val stacked = maxWidth < 640.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("companion-detail-${offer.id}")) {
            Box(Modifier.testTag("companion-back")) { BackLink(stringResource(R.string.rail_companions)) { CompanionsView.open = null } }
            val actions: @Composable () -> Unit = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    when {
                        offer.update -> PrimaryButton(stringResource(R.string.companion_update), enabled = !busy, modifier = Modifier.testTag("companion-update")) { get() }
                        !offer.installed && entry != null ->
                            PrimaryButton(stringResource(R.string.companions_install_package), enabled = !busy, modifier = Modifier.testTag("companion-install")) { get() }
                    }
                    if (offer.installed) SecondaryButton(stringResource(R.string.companion_remove), enabled = !busy, modifier = Modifier.testTag("companion-remove")) {
                        jobs.run(offer.name) {
                            CompanionStore.remove(context, offer.id)
                            null
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(if (stacked) 14.dp else 22.dp), modifier = Modifier.padding(top = 8.dp)) {
                Box(Modifier.width(if (stacked) 150.dp else 280.dp).aspectRatio(1240f / 1080f).clip(RoundedCornerShape(12.dp)).background(artBrush(hueOf(offer.name)))) {
                    if (offer.art != null) AsyncImage(model = offer.art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(offer.name, fontSize = if (stacked) 22.sp else 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                    Text(listOf(card.author, card.version).filter { it.isNotEmpty() }.joinToString(" · "), fontSize = 14.sp, color = colors.onSurfaceVariant)
                    if (card.description.isNotBlank()) Text(card.description, fontSize = 14.sp, lineHeight = 20.sp, color = colors.onBackground)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (pkg != null) Chip(stringResource(if (offer.id in library.verified) R.string.companion_verified else R.string.companion_unverified),
                            ok = offer.id in library.verified)
                        if (card.onFor.isNotEmpty()) Chip(stringResource(R.string.companion_on), ok = true)
                    }
                    if (!stacked) Box(Modifier.padding(top = 4.dp)) { actions() }
                }
            }
            if (stacked) Box(Modifier.padding(top = 12.dp)) { actions() }
            jobs.status?.let { Box(Modifier.padding(top = 12.dp).testTag("companion-status")) { Note(it) } }
            SettingsGroup(stringResource(R.string.companions_section_games)) {
                for (game in offer.games) {
                    val detail = gameDetails[game]
                    val on = enabled[game] == offer.id
                    val other = enabled[game]?.takeIf { it != offer.id }?.let { id -> library.installed.firstOrNull { it.manifest.id == id }?.manifest?.name }
                    val hint = when {
                        detail == null -> null
                        !detail.ready -> stringResource(R.string.companions_install_game_first)
                        on -> stringResource(R.string.companion_on)
                        other != null -> stringResource(R.string.companions_game_uses, other)
                        else -> stringResource(R.string.companion_off)
                    }
                    val title = detail?.name ?: entry?.gameNames?.get(game)
                        ?: stringResource(R.string.companions_steam_app, game)
                    SettingsRow(title, hint) {
                        if (detail?.ready == false) SecondaryButton(
                            stringResource(R.string.companions_view_on_steam), compact = true,
                            modifier = Modifier.testTag("companion-steam-$game"),
                        ) {
                            openUrl(context, "https://store.steampowered.com/app/$game/")
                        }
                        if (pkg != null && detail?.ready == true) SecondaryButton(
                            stringResource(if (on) R.string.companions_turn_off else R.string.companions_turn_on), enabled = !busy, compact = true,
                            modifier = Modifier.testTag("companion-toggle-$game"),
                        ) {
                            jobs.run(offer.name) {
                                CompanionStore.setEnabled(context, game, if (on) null else offer.id)
                                null
                            }
                        }
                    }
                }
            }
            pkg?.let { CompanionNeedsGroup(it.manifest, library.names) }
            SettingsGroup(stringResource(R.string.companions_section_about)) {
                pkg?.let { companionChanges(it.manifest, library.labels.gameFiles) }?.let { SettingsRow(stringResource(R.string.companions_when_on), it) {} }
                if (entry != null) SettingsRow(stringResource(R.string.ports_project), (CATALOG_PAGES + offer.id).removePrefix("https://")) {
                    SecondaryButton(stringResource(R.string.ports_project), compact = true, modifier = Modifier.testTag("companion-project")) {
                        openUrl(context, CATALOG_PAGES + offer.id)
                    }
                }
            }
        }
    }
}

private const val CATALOG_PAGES = "https://github.com/Droid-Deck/DroidDeck-Companions/tree/main/packages/"

@Composable
private fun CompanionImport(library: CompanionLibrary, jobs: CompanionJobs) {
    val context = LocalContext.current
    fun import(file: java.io.File) = jobs.run(file.name) {
        val pkg = file.inputStream().use { CompanionStore.import(context, it) }
        context.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
    }
    val browse = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) InAppFilePicker.pickedFile(r.data)?.let(::import)
    }
    val pickTitle = stringResource(R.string.companions_pick)
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        SettingsGroup(stringResource(R.string.companion_import), detail = CompanionUi.IMPORT_DIR_LABEL) {
            SettingsRow(pickTitle, null) {
                SecondaryButton(stringResource(R.string.companions_browse), enabled = jobs.busy == null, compact = true,
                    modifier = Modifier.testTag("companion-browse")) {
                    browse.launch(InAppFilePicker.buildIntent(context, listOf("ddcompanion", "zip"), pickTitle, CompanionUi.importDir().path))
                }
            }
            if (library.files.isEmpty()) SettingsRow(stringResource(R.string.companion_import_empty), stringResource(R.string.companion_make_one)) {}
            for (file in library.files) SettingsRow(file.name, android.text.format.Formatter.formatShortFileSize(context, file.length())) {
                SecondaryButton(stringResource(R.string.companion_import_action), enabled = jobs.busy == null, compact = true,
                    modifier = Modifier.testTag("companion-import-${file.name}")) { import(file) }
            }
        }
        jobs.status?.let { Box(Modifier.padding(top = 8.dp)) { Note(it) } }
    }
}
