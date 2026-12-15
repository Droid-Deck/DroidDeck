package com.droiddeck.launcher.ui

import android.os.Environment
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionCatalog
import com.droiddeck.launcher.companion.CompanionManifest
import com.droiddeck.launcher.companion.CompanionStore
import com.droiddeck.launcher.input.SteamTouchConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal object CompanionUi {
    /** The package list, opened from the bar over a running companion page. */
    val libraryOpen = mutableStateOf(false)

    fun importDir(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DroidDeck/Companions")

    /** The import folder as players find it in a file manager. */
    const val IMPORT_DIR_LABEL = "Download/DroidDeck/Companions"
}

/** One companion as the list shows it: installed, offered by the catalog, or both. */
internal data class CompanionOffer(
    val id: String,
    val name: String,
    val hint: String,
    val art: String?,
    val games: List<Long>,
    val installed: Boolean,
    val update: Boolean,
    val on: Boolean,
)

/** Everything the list draws, so previews can show it without packages, a catalog or a game. */
internal data class CompanionPackagesState(
    val game: String?,
    val forGame: List<CompanionOffer>,
    val all: List<CompanionOffer>,
    val files: List<Pair<String, String>>,
    val status: String?,
    val busy: Boolean,
    val catalogOffline: Boolean,
)

internal class CompanionPackagesActions(
    val pick: (CompanionOffer?) -> Unit,
    val get: (CompanionOffer) -> Unit,
    val remove: (CompanionOffer) -> Unit,
    val import: (String) -> Unit,
)

internal data class OfferLabels(val verified: String, val imported: String, val gameFiles: String)

@Composable
internal fun CompanionLibraryPanel(appId: Long?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision = CompanionStore.revision.intValue
    var busy by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    val installed = remember(revision) { CompanionStore.installed(context) }
    val enabled = remember(revision, appId) { appId?.let { CompanionStore.enabledId(context, it) } }
    // Tapping Packages rereads the import folder, even when the list was already showing.
    val files = remember(revision, CompanionUi.libraryOpen.value) {
        CompanionUi.importDir().also { it.mkdirs() }.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".ddcompanion", true) || it.name.endsWith(".zip", true)) }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
    }
    var catalog by remember { mutableStateOf<List<CompanionCatalog.Entry>?>(null) }
    var catalogFailed by remember { mutableStateOf(false) }
    var names by remember { mutableStateOf<Map<Long, String>>(emptyMap()) }
    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { CompanionCatalog.load(context) }
        catalog = loaded
        catalogFailed = loaded == null
    }
    val games = remember(installed, catalog, appId) {
        (installed.flatMap { it.manifest.steamApps } + catalog.orEmpty().flatMap { it.games } + listOfNotNull(appId)).toSet()
    }
    LaunchedEffect(games) {
        names = withContext(Dispatchers.IO) {
            games.mapNotNull { id -> SteamTouchConfig.gameName(context, id.toInt())?.let { id to it } }.toMap()
        }
    }
    val verified = remember(installed) { installed.filter { CompanionCatalog.verified(context, it) }.map { it.manifest.id }.toSet() }
    val labels = OfferLabels(
        verified = stringResource(R.string.companion_verified), imported = stringResource(R.string.companion_unverified),
        gameFiles = stringResource(R.string.companion_game_files),
    )
    val offers = remember(installed, catalog, enabled, names, verified, labels) {
        companionOffers(installed, catalog.orEmpty(), enabled, names, verified, labels)
    }

    // Shown on its own only while no package is on, so turning one on would swap it for the page and drop the restart notice.
    fun keepOpen() {
        CompanionUi.libraryOpen.value = true
    }
    fun work(label: String, body: () -> String?) {
        if (busy != null) return
        busy = label
        note = null
        scope.launch {
            note = try {
                withContext(Dispatchers.IO) { body() }
            } catch (error: Exception) {
                error.message ?: error.javaClass.simpleName
            } finally {
                busy = null
            }
        }
    }
    val restartNote = stringResource(R.string.companion_restart_game)
    val offLabel = stringResource(R.string.companion_off)
    val actions = CompanionPackagesActions(
        pick = { offer ->
            val game = appId
            if (game != null && offer?.id != enabled) work(offer?.name ?: offLabel) {
                val before = CompanionStore.enabledFor(context, game)?.manifest
                val next = offer?.let { CompanionStore.get(context, it.id)?.manifest }
                val restart = next?.needsRestart == true || before?.needsRestart == true
                if (restart) keepOpen()
                CompanionStore.setEnabled(context, game, offer?.id)
                if (restart) restartNote else null
            }
        },
        get = { offer ->
            val entry = catalog?.firstOrNull { it.id == offer.id }
            if (entry != null) work(entry.name) {
                // Read before the install, which may replace this very package with its update.
                val before = appId?.let { CompanionStore.enabledFor(context, it)?.manifest }
                val pkg = CompanionCatalog.install(context, entry)
                val imported = context.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
                // A fresh install for the running game turns on; an update keeps whatever the player had chosen.
                if (appId == null || appId !in pkg.manifest.steamApps || (offer.installed && !offer.on)) return@work imported
                val restart = pkg.manifest.needsRestart || before?.needsRestart == true
                if (restart) keepOpen()
                CompanionStore.setEnabled(context, appId, pkg.manifest.id)
                if (restart) restartNote else imported
            }
        },
        remove = { offer ->
            work(offer.name) {
                CompanionStore.remove(context, offer.id)
                null
            }
        },
        import = { name ->
            val file = files.firstOrNull { it.name == name }
            if (file != null) work(name) {
                val pkg = file.inputStream().use { CompanionStore.import(context, it) }
                context.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
            }
        },
    )
    CompanionPackages(
        CompanionPackagesState(
            game = appId?.let { names[it] ?: stringResource(R.string.companion_for_game) },
            forGame = appId?.let { id -> offers.filter { id in it.games } }.orEmpty(),
            all = offers,
            files = files.map { it.name to android.text.format.Formatter.formatShortFileSize(context, it.length()) },
            status = busy ?: note,
            busy = busy != null,
            catalogOffline = catalogFailed,
        ),
        actions,
    )
}

/** Installed packages and catalog entries merged by id, installed ones first, each part sorted by name. */
internal fun companionOffers(
    installed: List<CompanionStore.Installed>, catalog: List<CompanionCatalog.Entry>, enabled: String?,
    names: Map<Long, String>, verified: Set<String>, labels: OfferLabels,
): List<CompanionOffer> {
    val byId = installed.associateBy { it.manifest.id }
    val entries = catalog.associateBy { it.id }
    return (byId.keys + entries.keys).map { id ->
        val pkg = byId[id]?.manifest
        val entry = entries[id]
        val games = pkg?.steamApps ?: entry!!.games
        val game = games.firstNotNullOfOrNull { names[it] }
        val hint = if (pkg != null) {
            val origin = if (id in verified) labels.verified else labels.imported
            (if (id == enabled) changes(pkg, labels.gameFiles) else null)
                ?: listOfNotNull(origin, game, pkg.author.ifEmpty { null }, pkg.version).joinToString(" · ")
        } else {
            entry!!.description.ifEmpty { listOfNotNull(game, entry.author.ifEmpty { null }).joinToString(" · ") }
        }
        CompanionOffer(
            id = id,
            name = pkg?.name ?: entry!!.name,
            hint = hint,
            art = entry?.let(CompanionCatalog::screenshotUrl) ?: games.firstOrNull()?.let { "$STEAM_ART$it/header.jpg" },
            games = games,
            installed = pkg != null,
            update = pkg != null && entry != null && entry.version != pkg.version,
            on = id == enabled,
        )
    }.sortedWith(compareBy({ !it.installed }, { it.name.lowercase() }))
}

private const val STEAM_ART = "https://cdn.cloudflare.steamstatic.com/steam/apps/"

@Composable
internal fun CompanionPackages(state: CompanionPackagesState, actions: CompanionPackagesActions) {
    var tab by remember(state.game != null) { mutableIntStateOf(0) }
    val tabs = listOfNotNull(state.game, stringResource(R.string.companion_all))
    val gameTab = state.game != null && tab == 0
    PanelColumn {
        if (tabs.size > 1) TabStrip(tabs, tab, { tab = it }, modifier = Modifier.fillMaxWidth(), bumpers = false, compact = true, centered = true)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (gameTab) GameCompanions(state, actions) else AllCompanions(state, actions)
        }
    }
}

@Composable
private fun GameCompanions(state: CompanionPackagesState, actions: CompanionPackagesActions) {
    SettingsGroup(stringResource(R.string.bottom_page_companion), detail = state.status) {
        if (state.forGame.any { it.installed }) PanelRow(stringResource(R.string.companion_off), tag = "companion-off",
            selected = state.forGame.none { it.on }, onClick = if (state.busy) null else ({ actions.pick(null) }))
        for (offer in state.forGame) PanelRow(
            offer.name, offer.hint, tag = "companion-${offer.id}", selected = offer.on,
            leading = { OfferArt(offer) },
            trailing = { OfferAction(offer, state.busy, actions, removable = false) },
            onClick = if (state.busy) null else ({ if (offer.installed) actions.pick(offer) else actions.get(offer) }),
        )
        if (state.forGame.isEmpty()) PanelRow(stringResource(R.string.companion_none_for_game), stringResource(R.string.companion_make_one))
        if (state.catalogOffline) PanelRow(stringResource(R.string.companion_catalog_offline))
    }
}

@Composable
private fun AllCompanions(state: CompanionPackagesState, actions: CompanionPackagesActions) {
    SettingsGroup(stringResource(R.string.companion_all), detail = if (state.game == null) state.status else null) {
        if (state.game == null) PanelRow(stringResource(R.string.companion_no_game))
        for (offer in state.all) PanelRow(
            offer.name, offer.hint, tag = "companion-all-${offer.id}", selected = offer.on,
            leading = { OfferArt(offer) },
            trailing = { OfferAction(offer, state.busy, actions, removable = true) },
        )
        if (state.catalogOffline) PanelRow(stringResource(R.string.companion_catalog_offline))
    }
    SettingsGroup(stringResource(R.string.companion_import), detail = CompanionUi.IMPORT_DIR_LABEL) {
        if (state.files.isEmpty()) PanelRow(stringResource(R.string.companion_import_empty), stringResource(R.string.companion_make_one))
        for ((name, size) in state.files) PanelRow(name, size, trailing = {
            SecondaryButton(stringResource(R.string.companion_import_action), enabled = !state.busy, compact = true) { actions.import(name) }
        })
    }
}

@Composable
private fun OfferAction(offer: CompanionOffer, busy: Boolean, actions: CompanionPackagesActions, removable: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        when {
            offer.update -> SecondaryButton(stringResource(R.string.companion_update), enabled = !busy, compact = true) { actions.get(offer) }
            !offer.installed -> SecondaryButton(stringResource(R.string.companion_install), enabled = !busy, compact = true) { actions.get(offer) }
            offer.on && !removable -> PanelValue(stringResource(R.string.companion_on), LocalPalette.current.signal)
        }
        if (removable && offer.installed) SecondaryButton(stringResource(R.string.companion_remove), enabled = !busy, compact = true) { actions.remove(offer) }
    }
}

@Composable
private fun OfferArt(offer: CompanionOffer) {
    Box(Modifier.size(64.dp, 40.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (offer.art != null) AsyncImage(model = offer.art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(64.dp, 40.dp))
    }
}

/** What turning a package on changes, in one line, so the player sees it before agreeing. */
private fun changes(m: CompanionManifest, gameFiles: String): String? = buildList {
    m.install.exe?.let { add("${it.replace} → ${it.with.substringAfterLast('/')}") }
    if (m.install.args.isNotEmpty()) add(m.install.args.joinToString(" "))
    if (m.writesGameFiles) add(gameFiles)
}.takeIf { it.isNotEmpty() }?.joinToString(" · ")
