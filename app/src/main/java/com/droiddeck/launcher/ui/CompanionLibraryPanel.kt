package com.droiddeck.launcher.ui

import android.os.Environment
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.companion.CompanionCatalog
import com.droiddeck.launcher.companion.CompanionManifest
import com.droiddeck.launcher.companion.CompanionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal object CompanionUi {
    /** The package list, opened from the bar over a running companion page. */
    val libraryOpen = mutableStateOf(false)

    fun importDir(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DroidDeck/Companions")
}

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
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { CompanionCatalog.load(context) }
        catalog = loaded
        catalogFailed = loaded == null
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
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 6.dp).verticalScroll(rememberScrollState())) {
        if (appId != null) SettingsGroup(stringResource(R.string.companion_for_game), detail = busy ?: note) {
            val mine = installed.filter { appId in it.manifest.steamApps }
            if (mine.isEmpty()) PanelRow(stringResource(R.string.companion_none_for_game), CompanionUi.importDir().path)
            for (pkg in mine) {
                val m = pkg.manifest
                val on = enabled == m.id
                SettingsRow(m.name, changes(m, stringResource(R.string.companion_game_files)) ?: listOf(m.author, m.version).filter { it.isNotEmpty() }.joinToString(" · ")) {
                    ToggleSwitch(on, enabled = busy == null, label = m.name) { wanted ->
                        work(m.name) {
                            val before = CompanionStore.enabledFor(context, appId)?.manifest
                            val restart = m.needsRestart || before?.needsRestart == true
                            if (restart) keepOpen()
                            CompanionStore.setEnabled(context, appId, if (wanted) m.id else null)
                            if (restart) context.getString(R.string.companion_restart_game) else null
                        }
                    }
                }
            }
        }
        val versions = installed.associate { it.manifest.id to it.manifest.version }
        val offered = catalog.orEmpty().filter { versions[it.id] != it.version }
        val forGame = offered.filter { appId != null && appId in it.games }
        if (forGame.isNotEmpty() || catalogFailed) SettingsGroup(stringResource(R.string.companion_catalog)) {
            if (catalogFailed) PanelRow(stringResource(R.string.companion_catalog_offline))
            for (entry in forGame) CatalogRow(entry, versions[entry.id] != null, busy == null) {
                work(entry.name) {
                    // Read before the install, which may replace this very package with its update.
                    val before = CompanionStore.enabledFor(context, appId!!)?.manifest
                    val pkg = CompanionCatalog.install(context, entry)
                    val restart = pkg.manifest.needsRestart || before?.needsRestart == true
                    if (restart) keepOpen()
                    CompanionStore.setEnabled(context, appId, pkg.manifest.id)
                    if (restart) context.getString(R.string.companion_restart_game)
                    else context.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
                }
            }
        }
        val others = offered - forGame.toSet()
        if (others.isNotEmpty()) SettingsGroup(stringResource(if (appId == null) R.string.companion_catalog else R.string.companion_catalog_other_games)) {
            for (entry in others) CatalogRow(entry, versions[entry.id] != null, busy == null) {
                work(entry.name) {
                    val pkg = CompanionCatalog.install(context, entry)
                    context.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
                }
            }
        }
        // Without a game there is no group above to carry progress and errors, so this one, which always shows, does.
        SettingsGroup(stringResource(R.string.companion_import), detail = (if (appId == null) busy ?: note else null) ?: CompanionUi.importDir().path) {
            if (files.isEmpty()) PanelRow(stringResource(R.string.companion_import_empty), CompanionUi.importDir().path)
            for (file in files) SettingsRow(file.name, android.text.format.Formatter.formatShortFileSize(context, file.length())) {
                SecondaryButton(stringResource(R.string.companion_import_action), enabled = busy == null, compact = true) {
                    work(file.name) {
                        val pkg = file.inputStream().use { CompanionStore.import(context, it) }
                        context.getString(R.string.companion_imported, pkg.manifest.name, pkg.manifest.version)
                    }
                }
            }
        }
        if (installed.isNotEmpty()) SettingsGroup(stringResource(R.string.companion_installed)) {
            for (pkg in installed) SettingsRow(pkg.manifest.name, listOf(
                stringResource(if (CompanionCatalog.verified(context, pkg)) R.string.companion_verified else R.string.companion_unverified),
                pkg.manifest.author, pkg.manifest.version,
            ).filter { it.isNotEmpty() }.joinToString(" · ")) {
                SecondaryButton(stringResource(R.string.companion_remove), enabled = busy == null, compact = true) {
                    work(pkg.manifest.name) {
                        CompanionStore.remove(context, pkg.manifest.id)
                        null
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogRow(entry: CompanionCatalog.Entry, update: Boolean, enabled: Boolean, onInstall: () -> Unit) {
    SettingsRow(entry.name, entry.description.ifEmpty { listOf(entry.author, entry.version).filter { it.isNotEmpty() }.joinToString(" · ") }) {
        SecondaryButton(stringResource(if (update) R.string.companion_update else R.string.companion_install), enabled = enabled, compact = true,
            onClick = onInstall)
    }
}

/** What turning a package on changes, in one line, so the player sees it before agreeing. */
private fun changes(m: CompanionManifest, gameFiles: String): String? = buildList {
    m.install.exe?.let { add("${it.replace} → ${it.with.substringAfterLast('/')}") }
    if (m.install.args.isNotEmpty()) add(m.install.args.joinToString(" "))
    if (m.install.files.isNotEmpty() || m.install.downloads.isNotEmpty()) add(gameFiles)
}.takeIf { it.isNotEmpty() }?.joinToString(" · ")
