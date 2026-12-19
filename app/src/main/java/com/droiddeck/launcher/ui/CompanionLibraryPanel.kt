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
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionCatalog
import com.droiddeck.launcher.companion.CompanionGameFiles
import com.droiddeck.launcher.companion.CompanionManifest
import com.droiddeck.launcher.companion.CompanionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal object CompanionUi {
    // Keep the write guard when the list is replaced, including during an activity recreation.
    val bottomJobs by lazy { CompanionJobs(MainScope()) }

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

/** What the bottom-screen list and the Companions tab both read. */
internal class CompanionLibrary(
    val installed: List<CompanionStore.Installed>,
    val catalog: List<CompanionCatalog.Entry>?,
    val catalogFailed: Boolean,
    val names: Map<Long, String>,
    val verified: Set<String>,
    val files: List<File>,
    val labels: OfferLabels,
) {
    val games: Set<Long> get() = (installed.flatMap { it.manifest.steamApps } + catalog.orEmpty().flatMap { it.games }).toSet()
}

/** Installed packages, the catalog, game names and the import folder; [rereadFiles] changing rereads the folder. */
@Composable
internal fun rememberCompanionLibrary(extraGame: Long? = null, rereadFiles: Any? = null): CompanionLibrary {
    val context = LocalContext.current
    val revision = CompanionStore.revision.intValue
    val installed = remember(revision) { CompanionStore.installed(context) }
    var visits by remember { mutableIntStateOf(0) }
    val files = remember(revision, rereadFiles, visits) {
        CompanionUi.importDir().also { it.mkdirs() }.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".ddcompanion", true) || it.name.endsWith(".zip", true)) }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
    }
    var catalog by remember { mutableStateOf<List<CompanionCatalog.Entry>?>(null) }
    var catalogFailed by remember { mutableStateOf(false) }
    var names by remember { mutableStateOf<Map<Long, String>>(emptyMap()) }
    // A page left open keeps what it loaded, so coming back to the app fetches the catalog and the folder again.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            visits++
            catalog = withContext(Dispatchers.IO) { CompanionCatalog.load(context) } ?: catalog
            catalogFailed = catalog == null
        }
    }
    val games = remember(installed, catalog, extraGame) {
        (installed.flatMap { it.manifest.steamApps } + catalog.orEmpty().flatMap { it.games } + listOfNotNull(extraGame)).toSet()
    }
    LaunchedEffect(games) {
        names = withContext(Dispatchers.IO) {
            games.mapNotNull { id -> CompanionGameFiles.gameName(context, id)?.let { id to it } }.toMap()
        }
    }
    val verified = remember(installed) { installed.filter { CompanionCatalog.verified(context, it) }.map { it.manifest.id }.toSet() }
    val labels = OfferLabels(
        verified = stringResource(R.string.companion_verified), imported = stringResource(R.string.companion_unverified),
        gameFiles = stringResource(R.string.companion_game_files),
    )
    return CompanionLibrary(installed, catalog, catalogFailed, names, verified, files, labels)
}

/** Runs one package change at a time off the main thread and keeps what it said, or its error, to show. */
internal class CompanionJobs(private val scope: CoroutineScope) {
    var busy by mutableStateOf<String?>(null)
        private set
    var note by mutableStateOf<String?>(null)
        private set
    private var owner by mutableStateOf<Any?>(null)
    private var failed by mutableStateOf(false)
    val status: String? get() = busy ?: note

    fun isBusyFor(key: Any): Boolean = owner == key && busy != null

    fun failedFor(key: Any): Boolean = owner == key && failed

    fun dismissFailure(key: Any): Boolean {
        if (!failedFor(key)) return false
        failed = false
        note = null
        return true
    }

    fun statusFor(key: Any): String? = busy ?: note.takeIf { owner == key }

    fun run(label: String, key: Any? = null, body: () -> String?) {
        if (busy != null) return
        owner = key
        busy = label
        note = null
        failed = false
        scope.launch {
            note = try {
                withContext(Dispatchers.IO) { body() }
            } catch (error: Exception) {
                failed = true
                error.message ?: error.javaClass.simpleName
            } finally {
                busy = null
            }
        }
    }
}

@Composable
internal fun rememberCompanionJobs(): CompanionJobs {
    val scope = rememberCoroutineScope()
    return remember(scope) { CompanionJobs(scope) }
}

@Composable
internal fun CompanionLibraryPanel(panel: CompanionPanelState, view: CompanionPanelState.View, jobs: CompanionJobs) {
    val appId = view.game.appId
    val jobKey = panel.jobKey(view.game)
    val context = LocalContext.current
    val revision = CompanionStore.revision.intValue
    // Tapping Packages rereads the import folder, even when the list was already showing.
    val library = rememberCompanionLibrary(appId, view.libraryOpen)
    val catalog = library.catalog
    val files = library.files
    val names = library.names
    val enabled = remember(revision, appId) { appId?.let { CompanionStore.enabledId(context, it) } }
    val offers = remember(library.installed, catalog, enabled, names, library.verified, library.labels) {
        companionOffers(library.installed, catalog.orEmpty(), setOfNotNull(enabled), names, library.verified, library.labels)
    }

    // Turning a package on shows its page, unless the list must stay to say the game needs a restart.
    fun work(label: String, body: () -> String?) {
        if (panel.isCurrent(view.game)) jobs.run(label, jobKey, body)
    }
    val restartNote = stringResource(R.string.companion_restart_game)
    val offLabel = stringResource(R.string.companion_off)
    // A package job may finish after the presentation is gone.
    val appContext = context.applicationContext
    val actions = CompanionPackagesActions(
        pick = { offer ->
            val game = appId
            if (game != null && offer?.id != enabled) work(offer?.name ?: offLabel) {
                val before = CompanionStore.enabledFor(appContext, game)?.manifest
                val next = offer?.let { CompanionStore.get(appContext, it.id)?.manifest }
                val restart = next?.needsRestart == true || before?.needsRestart == true
                panel.changePackage(view.game, restart || offer == null, restart) { beforePublish, afterFilesApplied ->
                    CompanionStore.setEnabled(appContext, game, offer?.id, beforePublish, afterFilesApplied)
                }
                null
            }
        },
        get = { offer ->
            val entry = catalog?.firstOrNull { it.id == offer.id }
            if (entry != null) work(entry.name) {
                // Read before the install, which may replace this very package with its update.
                val before = appId?.let { CompanionStore.enabledFor(appContext, it)?.manifest }
                val pkg = CompanionCatalog.install(appContext, entry)
                val imported = appContext.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
                // A fresh install for the running game turns on; an update keeps whatever the player had chosen.
                if (appId == null || appId !in pkg.manifest.steamApps || (offer.installed && !offer.on)) return@work imported
                val restart = pkg.manifest.needsRestart || before?.needsRestart == true
                panel.changePackage(view.game, restart, restart) { beforePublish, afterFilesApplied ->
                    CompanionStore.setEnabled(appContext, appId, pkg.manifest.id, beforePublish, afterFilesApplied)
                }
                imported
            }
        },
        remove = { offer ->
            work(offer.name) {
                CompanionStore.remove(appContext, offer.id)
                null
            }
        },
        import = { name ->
            val file = files.firstOrNull { it.name == name }
            if (file != null) work(name) {
                val pkg = file.inputStream().use { CompanionStore.import(appContext, it) }
                appContext.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
            }
        },
    )
    CompanionPackages(
        CompanionPackagesState(
            game = appId?.let { names[it] ?: stringResource(R.string.companion_for_game) },
            forGame = appId?.let { id -> offers.filter { id in it.games } }.orEmpty(),
            all = offers,
            files = files.map { it.name to android.text.format.Formatter.formatShortFileSize(context, it.length()) },
            status = companionPackageStatus(jobs.statusFor(jobKey), restartNote.takeIf { view.restartNeeded }),
            busy = jobs.busy != null,
            catalogOffline = library.catalogFailed,
        ),
        actions,
    )
}

internal fun companionPackageStatus(job: String?, restart: String?): String? =
    listOfNotNull(restart, job).distinct().joinToString(" · ").ifEmpty { null }

/** Installed packages and catalog entries merged by id, installed ones first, each part sorted by name. */
internal fun companionOffers(
    installed: List<CompanionStore.Installed>, catalog: List<CompanionCatalog.Entry>, on: Set<String>,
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
            (if (id in on) companionChanges(pkg, labels.gameFiles) else null)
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
            on = id in on,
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
internal fun companionChanges(m: CompanionManifest, gameFiles: String): String? = buildList {
    m.install.exe?.let { add("${it.replace} → ${it.with.substringAfterLast('/')}") }
    if (m.install.args.isNotEmpty()) add(m.install.args.joinToString(" "))
    if (m.writesGameFiles) add(gameFiles)
}.takeIf { it.isNotEmpty() }?.joinToString(" · ")
