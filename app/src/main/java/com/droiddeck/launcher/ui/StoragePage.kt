package com.droiddeck.launcher.ui

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Monitor
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.ShoppingBag
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.VideogameAsset
import com.droiddeck.launcher.ui.GlideAlertDialog as AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.files.InAppFilePicker
import com.droiddeck.launcher.session.GameStorage
import com.droiddeck.launcher.session.ProtonOnCard
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.storage.Bucket
import com.droiddeck.launcher.storage.CleanItem
import com.droiddeck.launcher.storage.ComponentUsage
import com.droiddeck.launcher.storage.GameUsage
import com.droiddeck.launcher.storage.KeptPrefix
import com.droiddeck.launcher.storage.PrefixOwner
import com.droiddeck.launcher.storage.StoreGameUsage
import com.droiddeck.launcher.storage.SystemCache
import com.droiddeck.launcher.agent.AgentHost
import com.droiddeck.launcher.agent.AgentStorage
import com.droiddeck.launcher.storage.StorageReport
import com.droiddeck.launcher.storage.StorageState
import com.droiddeck.launcher.storage.StorageSummary
import com.droiddeck.launcher.storage.ToolReason
import com.droiddeck.launcher.storage.ToolState
import com.droiddeck.launcher.storage.ToolUsage
import com.droiddeck.launcher.stores.StoreInstallRoot
import java.io.File
import java.text.DateFormat
import java.util.Date

private val BucketColors = mapOf(
    Bucket.GAMES to Color(0xFF4B9CF5),
    Bucket.GAME_DATA to Color(0xFF8F7CF6),
    Bucket.TOOLS to Color(0xFF3FC1C9),
    Bucket.COMPONENTS to Color(0xFF9BD65B),
    Bucket.STORES to Color(0xFFF0B44C),
    Bucket.DESKTOP to Color(0xFFE57FB1),
    Bucket.SYSTEM to Color(0xFF7D8796),
    Bucket.DROIDDECK to Color(0xFF6FD08C),
)
private val OtherApps = Color(0xFF3A3F48)
private val Shape22 = RoundedCornerShape(18.dp)

private fun gb(bytes: Long) = StorageState.format(bytes)
private const val ONE_MB = 1024L * 1024

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun StoragePanel(s: FrontEndState, a: FrontEndActions) {
    val ctx = LocalContext.current
    var view by remember { mutableStateOf("overview") }
    var cleanup by remember { mutableStateOf(false) }
    val report = StorageState.report
    val summary = report?.let { remember(it) { StorageSummary.of(it) } } ?: StorageState.saved
    LaunchedEffect(Unit) { StorageState.refresh(ctx); AgentStorage.measure(ctx) }
    LaunchedEffect(s.sessionRunning) { if (!s.sessionRunning) StorageState.refresh(ctx, force = report != null) }
    if (summary == null) {
        Measuring { StorageState.refresh(ctx, force = true) }
        return
    }
    if (cleanup && report != null) CleanUpDialog(report, s.sessionRunning) { cleanup = false }
    val top = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(view) {
        StorageState.lastFreed = null
        StorageState.lastError = null
        runCatching { top.bringIntoView() }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).bringIntoViewRequester(top))
    // Until this run's scan lands, the overview shows the saved summary and an opened section waits under its own header.
    val waiting = SECTIONS[view]?.takeIf { report == null }
    if (waiting != null) {
        SubHeader(stringResource(waiting), null, onBack = { view = "overview" })
        Measuring { StorageState.refresh(ctx, force = true) }
    } else if (report == null) Overview(summary, s.sessionRunning, ready = false, onCleanUp = { cleanup = true }, onRetry = { StorageState.refresh(ctx, force = true) }, onOpen = { view = it })
    else when (view) {
        "games" -> GamesView(report, s.sessionRunning, a) { view = "overview" }
        "data" -> GameDataView(report, s.sessionRunning) { view = "overview" }
        "components" -> ComponentsView(report, s.sessionRunning) { view = "overview" }
        "desktop" -> DesktopView(report, s.sessionRunning) { view = "overview" }
        "stores" -> StoreGamesView(report, s.sessionRunning) { view = "overview" }
        "tools" -> ToolsView(report, s.sessionRunning) { view = "overview" }
        "system" -> SystemView(report, s.sessionRunning) { view = "overview" }
        else -> Overview(summary, s.sessionRunning, ready = true, onCleanUp = { cleanup = true }, onRetry = { StorageState.refresh(ctx, force = true) }, onOpen = { view = it })
    }
}

private val SECTIONS = mapOf(
    "games" to R.string.storage_games, "data" to R.string.storage_game_data, "components" to R.string.storage_components,
    "desktop" to R.string.storage_desktop, "stores" to R.string.storage_stores, "tools" to R.string.storage_tools,
    "system" to R.string.storage_system,
)

@Composable
private fun Measuring(onRetry: () -> Unit) {
    val scanError = StorageState.scanError
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).clip(Shape14).background(MaterialTheme.colorScheme.surface)
            .border(1.dp, LocalPalette.current.line, Shape14).padding(18.dp),
    ) {
        if (!StorageState.scanning && scanError != null) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.storage_failed, scanError), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
            }
            SecondaryButton(stringResource(R.string.store_try_again), compact = true, onClick = onRetry)
        } else {
            CircularProgressIndicator(strokeWidth = 3.dp, modifier = Modifier.size(28.dp), color = LocalPalette.current.signal)
            Column {
                Text(stringResource(R.string.storage_measuring), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
                Text(stringResource(R.string.storage_measuring_hint), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SharedStorageGroup(sessionRunning: Boolean) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    var mode by remember { mutableStateOf(SessionPrefs.storageAccess(ctx)) }
    var folders by remember { mutableStateOf(com.droiddeck.launcher.files.PhoneFolders.list(ctx)) }
    var allFiles by remember { mutableStateOf(!com.droiddeck.launcher.files.AllFilesAccess.missing()) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                allFiles = !com.droiddeck.launcher.files.AllFilesAccess.missing()
                folders = com.droiddeck.launcher.files.PhoneFolders.list(ctx)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (!com.droiddeck.launcher.files.PhoneFolders.add(ctx, uri)) Toast.makeText(ctx, R.string.storage_folder_unsupported, Toast.LENGTH_LONG).show()
        folders = com.droiddeck.launcher.files.PhoneFolders.list(ctx)
    }
    fun pick(next: String) {
        SessionPrefs.setStorageAccess(ctx, next)
        mode = next
    }
    SettingsGroup(stringResource(R.string.storage_shared_mount)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)) {
            Text(stringResource(R.string.storage_access_title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().testTag("setting-shared-storage")) {
                TabChip(stringResource(R.string.storage_access_none), mode == SessionPrefs.STORAGE_NONE, Modifier.weight(1f)) { pick(SessionPrefs.STORAGE_NONE) }
                TabChip(stringResource(R.string.storage_access_folders), mode == SessionPrefs.STORAGE_FOLDERS, Modifier.weight(1f)) { pick(SessionPrefs.STORAGE_FOLDERS) }
                TabChip(stringResource(R.string.storage_access_all), mode == SessionPrefs.STORAGE_ALL, Modifier.weight(1f)) { pick(SessionPrefs.STORAGE_ALL) }
            }
            Text(stringResource(when (mode) {
                SessionPrefs.STORAGE_NONE -> R.string.storage_access_none_hint
                SessionPrefs.STORAGE_FOLDERS -> R.string.storage_access_folders_hint
                else -> R.string.storage_access_all_hint
            }), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (mode == SessionPrefs.STORAGE_FOLDERS) {
                for (folder in folders) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxWidth().background(pal.surfaceVariant, RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Icon(Icons.Outlined.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(folder.name, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
                            Text(folder.path, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        // Android takes the folder back at once, also from the running session
                        SecondaryButton(stringResource(R.string.storage_remove), compact = true, enabled = !sessionRunning) {
                            com.droiddeck.launcher.files.PhoneFolders.remove(ctx, folder)
                            folders = com.droiddeck.launcher.files.PhoneFolders.list(ctx)
                        }
                    }
                }
                if (folders.size < com.droiddeck.launcher.files.PhoneFolders.MAX_FOLDERS) {
                    SecondaryButton(stringResource(R.string.storage_phone_folder_add), compact = true, modifier = Modifier.testTag("setting-phone-folder-add")) { pickTree.launch(null) }
                }
            }
            // PRoot mounts the chosen folders' own paths, which Android opens only with All files access
            val native = remember { com.droiddeck.launcher.runtime.NativeGuest.nextSession(ctx) }
            val prootFolders = mode == SessionPrefs.STORAGE_FOLDERS && !native
            val needsOff = mode != SessionPrefs.STORAGE_ALL && !prootFolders && allFiles && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
            val needsOn = (mode == SessionPrefs.STORAGE_ALL || prootFolders) && !allFiles
            if (needsOff || needsOn || prootFolders) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth().background(pal.warning.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                        .border(1.dp, pal.warning.copy(alpha = 0.5f), RoundedCornerShape(10.dp)).padding(14.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(if (needsOff) R.string.storage_access_not_enforced else R.string.storage_access_needs_all),
                            fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface)
                        Text(stringResource(when {
                            needsOff -> R.string.storage_access_not_enforced_hint
                            prootFolders -> R.string.storage_access_folders_proot_hint
                            else -> R.string.storage_access_needs_all_hint
                        }), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (needsOff || needsOn) {
                        SecondaryButton(stringResource(if (needsOff) R.string.storage_access_turn_off else R.string.storage_access_allow), compact = true,
                            modifier = Modifier.testTag("setting-all-files-access")) { com.droiddeck.launcher.files.AllFilesAccess.open(ctx) }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.storage_access_android), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(if (allFiles) R.string.storage_access_android_on else R.string.storage_access_android_off),
                    fontSize = 14.sp, color = if (allFiles && mode != SessionPrefs.STORAGE_ALL && !prootFolders) pal.warning else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(stringResource(R.string.storage_access_footer), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DefaultStorageGroup() {
    val ctx = LocalContext.current
    var value by remember { mutableStateOf(SessionPrefs.defaultStorage(ctx)) }
    var open by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val customPath = SessionPrefs.defaultStorageFolder(ctx)
    val customTarget = remember(customPath, revision) { StoreInstallRoot.customTarget(ctx) }
    val detected = remember(customPath, revision) { StoreInstallRoot.detectedExternalTarget(ctx) }
    val customLabel = SessionPrefs.defaultStorageFolderLabel(ctx).ifBlank {
        customPath.takeIf { it.isNotBlank() }?.let { File(it).name }.orEmpty()
    }
    fun warnIfFat32() {
        val target = StoreInstallRoot.externalTarget(ctx) ?: return
        if (GameStorage.isFat32(target.root.path)) Toast.makeText(ctx, R.string.main_storage_fat32, Toast.LENGTH_LONG).show()
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val path = InAppFilePicker.pickedPath(result.data) ?: return@rememberLauncherForActivityResult
        val problem = StoreInstallRoot.prepareDefaultFolder(ctx, File(path))
        if (problem != null) {
            Toast.makeText(ctx, ctx.getString(R.string.main_storage_not_usable, problem), Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        SessionPrefs.setDefaultStorageFolder(ctx, path, StoreInstallRoot.folderLabel(ctx, File(path)))
        SessionPrefs.setDefaultStorage(ctx, SessionPrefs.DEFAULT_STORAGE_EXTERNAL)
        value = SessionPrefs.DEFAULT_STORAGE_EXTERNAL
        revision++
        open = false
        warnIfFat32()
    }
    fun chooseFolder() {
        open = false
        val initial = customPath.takeIf { it.isNotBlank() && File(it).isDirectory }
            ?: detected?.root?.parentFile?.takeIf { it.isDirectory }?.absolutePath
        pickFolder.launch(InAppFilePicker.buildDirIntent(ctx, ctx.getString(R.string.storage_default_choose_folder), initial))
    }
    val title = stringResource(R.string.storage_default_title)
    val chip = when (value) {
        SessionPrefs.DEFAULT_STORAGE_INTERNAL -> stringResource(R.string.storage_default_internal)
        SessionPrefs.DEFAULT_STORAGE_EXTERNAL -> when {
            customPath.isNotBlank() -> customTarget?.label
                ?: "$customLabel · ${stringResource(R.string.storage_default_folder_missing)}"
            detected != null -> detected.label
            else -> stringResource(R.string.storage_default_external)
        }
        else -> stringResource(R.string.storage_default_ask)
    }
    fun pick(next: String) {
        SessionPrefs.setDefaultStorage(ctx, next)
        value = next
        open = false
    }
    SettingsGroup(stringResource(R.string.storage_default_group)) {
        SettingsRow(label = title, hint = stringResource(R.string.storage_default_hint)) {
            Box {
                ValueChip(chip, open, modifier = Modifier.testTag("setting-default-storage")) { open = !open }
                AnchoredMenu(
                    open, onDismiss = { open = false }, title = title,
                    note = stringResource(R.string.storage_default_note),
                ) { firstItemFocus ->
                    MenuItem(
                        stringResource(R.string.storage_default_ask), value == SessionPrefs.DEFAULT_STORAGE_ASK,
                        detail = stringResource(R.string.storage_default_ask_detail),
                        focusRequester = firstItemFocus,
                    ) { pick(SessionPrefs.DEFAULT_STORAGE_ASK) }
                    MenuItem(
                        stringResource(R.string.storage_default_internal), value == SessionPrefs.DEFAULT_STORAGE_INTERNAL,
                    ) { pick(SessionPrefs.DEFAULT_STORAGE_INTERNAL) }
                    if (detected == null && customPath.isBlank()) {
                        MenuItem(
                            stringResource(R.string.storage_default_external), value == SessionPrefs.DEFAULT_STORAGE_EXTERNAL,
                            detail = stringResource(R.string.storage_default_choose_folder_detail),
                        ) { chooseFolder() }
                    } else {
                        if (detected != null) {
                            MenuItem(
                                stringResource(R.string.storage_default_external),
                                value == SessionPrefs.DEFAULT_STORAGE_EXTERNAL && customPath.isBlank(),
                                detail = detected.let { target ->
                                    val free = target.freeBytes
                                    if (free >= 0) stringResource(R.string.storage_default_external_detail, target.label, gb(free))
                                    else target.label
                                },
                            ) {
                                SessionPrefs.clearDefaultStorageFolder(ctx)
                                pick(SessionPrefs.DEFAULT_STORAGE_EXTERNAL)
                                revision++
                                warnIfFat32()
                            }
                        }
                        if (customPath.isNotBlank()) {
                            MenuItem(
                                stringResource(R.string.storage_default_folder, customLabel),
                                value == SessionPrefs.DEFAULT_STORAGE_EXTERNAL,
                                detail = customTarget?.let { target ->
                                    val free = target.freeBytes
                                    if (free >= 0) stringResource(R.string.storage_default_folder_free, gb(free))
                                    else stringResource(R.string.storage_default_folder_missing)
                                } ?: stringResource(R.string.storage_default_folder_missing),
                            ) {
                                if (customTarget != null) {
                                    pick(SessionPrefs.DEFAULT_STORAGE_EXTERNAL)
                                    warnIfFat32()
                                } else chooseFolder()
                            }
                        }
                        MenuItem(
                            stringResource(R.string.storage_default_choose_folder), checked = false,
                            detail = stringResource(R.string.storage_default_choose_folder_detail),
                        ) { chooseFolder() }
                    }
                }
            }
        }
    }
}

@Composable
private fun Overview(
    report: StorageSummary, sessionRunning: Boolean, ready: Boolean,
    onCleanUp: () -> Unit, onRetry: () -> Unit, onOpen: ((String) -> Unit)?,
) {
    val narrowPane = LocalNarrowPane.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = !narrowPane && maxWidth >= WIDE_OVERVIEW
        Column { OverviewContent(report, sessionRunning, wide, ready, onCleanUp, onRetry, onOpen) }
    }
}

private val WIDE_OVERVIEW = 700.dp
private val NARROW_ROW = 640.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OverviewContent(
    report: StorageSummary, sessionRunning: Boolean, wide: Boolean, ready: Boolean,
    onCleanUp: () -> Unit, onRetry: () -> Unit, onOpen: ((String) -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val used = report.total - report.free
    val safe = report.safe
    val low = report.free < StorageState.LOW_SPACE_BYTES
    val scanError = StorageState.scanError
    ActionStatus()
    if (!StorageState.scanning && scanError != null) {
        Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14).padding(12.dp),
        ) {
            Text(stringResource(R.string.storage_failed, scanError), fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            SecondaryButton(stringResource(R.string.store_try_again), compact = true, onClick = onRetry)
        }
    }
    val summary = Modifier.fillMaxWidth().padding(top = 8.dp).clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14)
        .padding(horizontal = 18.dp, vertical = 14.dp)
    val usage: @Composable (Modifier) -> Unit = { m -> Column(m) {
            FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.storage_internal), fontSize = 17.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                Text(stringResource(R.string.storage_used_of, gb(used), gb(report.total)), fontSize = 15.sp, color = colors.onSurfaceVariant)
                Pill(stringResource(R.string.storage_free, gb(report.free)), if (low) AttentionAmber else pal.good)
            }
            val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(report.at))
            Text(
                stringResource(R.string.storage_droiddeck_uses, gb(report.droiddeck), time) +
                    if (StorageState.scanning) " · " + stringResource(R.string.storage_rescanning) else "",
                fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp),
            )
            UsageBar(report, Modifier.padding(top = 12.dp, bottom = 10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Bucket.entries.forEach { Legend(BucketColors.getValue(it), bucketLabel(it)) }
                Legend(OtherApps, stringResource(R.string.storage_other_apps))
            }
        } }
    val freeable: @Composable (Modifier) -> Unit = { m -> Column(m) {
        Text(stringResource(R.string.storage_safe_now), fontSize = 13.sp, color = colors.onSurfaceVariant)
        Text(gb(safe), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = if (safe > 0) pal.good else colors.onBackground)
        Text(stringResource(R.string.storage_safe_hint), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 10.dp))
        PrimaryButton(stringResource(R.string.storage_clean_up), enabled = !sessionRunning && !StorageState.busy && ready, compact = true, onClick = onCleanUp)
        if (!ready && StorageState.scanning) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(12.dp), color = pal.signal)
                Text(stringResource(R.string.storage_rescanning), fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
        }
    } }
    if (wide) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp), modifier = summary) {
        usage(Modifier.weight(1f))
        Box(Modifier.width(1.dp).height(120.dp).background(pal.line))
        freeable(Modifier.widthIn(min = 170.dp, max = 210.dp))
    } else Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = summary) {
        usage(Modifier.fillMaxWidth())
        Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
        freeable(Modifier.fillMaxWidth())
    }
    if (sessionRunning) {
        Spacer(Modifier.height(8.dp))
        Note(stringResource(R.string.storage_session_running))
    }
    DefaultStorageGroup()
    SharedStorageGroup(sessionRunning)
    SectionTitle(stringResource(R.string.storage_where), null)
    val unused = report.unusedTools
    val openTile: (String) -> (() -> Unit)? = { dest -> onOpen?.let { open -> { open(dest) } } }
    val tiles = listOf<@Composable (Modifier) -> Unit>(
        { m ->
            BucketCard(Bucket.GAMES, Icons.Outlined.VideogameAsset, stringResource(R.string.storage_games),
                pluralStringResource(R.plurals.storage_games_installed, report.games, report.games) +
                    if (report.gamesOnSd > 0) " · " + pluralStringResource(R.plurals.storage_games_on_sd, report.gamesOnSd, report.gamesOnSd) else "",
                report.buckets.getValue(Bucket.GAMES), m, onClick = openTile("games"))
        },
        { m ->
            BucketCard(Bucket.GAME_DATA, Icons.Outlined.SaveAlt, stringResource(R.string.storage_game_data),
                stringResource(R.string.storage_game_data_hint, gb(report.prefixes), gb(report.workshop), gb(report.shaders)),
                report.buckets.getValue(Bucket.GAME_DATA), m, onClick = openTile("data"))
        },
        { m ->
            BucketCard(Bucket.TOOLS, Icons.Outlined.Layers, stringResource(R.string.storage_tools),
                if (unused > 0) stringResource(R.string.storage_tools_unused, gb(unused)) else pluralStringResource(R.plurals.storage_tools_count, report.tools, report.tools),
                report.buckets.getValue(Bucket.TOOLS), m, attention = unused > 0, onClick = openTile("tools"))
        },
        { m ->
            val unusedComponents = report.unusedComponents
            BucketCard(Bucket.COMPONENTS, Icons.Outlined.Extension, stringResource(R.string.storage_components),
                if (unusedComponents > 0) stringResource(R.string.storage_tools_unused, gb(unusedComponents))
                else pluralStringResource(R.plurals.storage_components_count, report.components, report.components),
                report.buckets.getValue(Bucket.COMPONENTS), m, attention = unusedComponents > 0, onClick = openTile("components"))
        },
        { m ->
            BucketCard(Bucket.STORES, Icons.Outlined.ShoppingBag, stringResource(R.string.storage_stores),
                pluralStringResource(R.plurals.storage_games_installed, report.storeGames, report.storeGames),
                report.buckets.getValue(Bucket.STORES), m, onClick = openTile("stores"))
        },
        { m ->
            BucketCard(Bucket.DESKTOP, Icons.Outlined.Monitor, stringResource(R.string.storage_desktop),
                pluralStringResource(R.plurals.storage_desktop_apps, report.flatpakApps, report.flatpakApps) +
                    " · " + stringResource(R.string.storage_desktop_shared, gb(report.flatpakShared)),
                report.buckets.getValue(Bucket.DESKTOP), m, onClick = openTile("desktop"))
        },
        { m ->
            val clearable = report.systemClearable + agentBytes().sumOf { it.second }
            BucketCard(Bucket.SYSTEM, Icons.Outlined.Storage, stringResource(R.string.storage_system),
                if (clearable >= ONE_MB) stringResource(R.string.storage_system_clearable, gb(clearable)) else stringResource(R.string.storage_system_hint),
                report.buckets.getValue(Bucket.SYSTEM), m, onClick = openTile("system"))
        },
        { m ->
            BucketCard(Bucket.DROIDDECK, Icons.Outlined.Folder, stringResource(R.string.storage_app_data),
                stringResource(R.string.storage_app_data_hint, gb(report.logBytes)), report.buckets.getValue(Bucket.DROIDDECK), m)
        },
    )
    val columns = if (wide) 2 else 1
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        tiles.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                row.forEach { it(Modifier.weight(1f).fillMaxHeight()) }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun bucketLabel(bucket: Bucket) = stringResource(when (bucket) {
    Bucket.GAMES -> R.string.storage_legend_games
    Bucket.GAME_DATA -> R.string.storage_legend_data
    Bucket.TOOLS -> R.string.storage_legend_tools
    Bucket.COMPONENTS -> R.string.storage_legend_components
    Bucket.STORES -> R.string.storage_legend_stores
    Bucket.DESKTOP -> R.string.storage_legend_desktop
    Bucket.SYSTEM -> R.string.storage_legend_system
    Bucket.DROIDDECK -> R.string.storage_legend_app
})

@Composable
private fun UsageBar(report: StorageSummary, modifier: Modifier) {
    val total = report.total.coerceAtLeast(1).toFloat()
    val other = (report.total - report.free - report.droiddeck).coerceAtLeast(0)
    Row(modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)).background(Color(0xFF0A0C0F))) {
        Bucket.entries.forEach { b ->
            val v = report.buckets.getValue(b)
            if (v > 0) Box(Modifier.weight(v / total).fillMaxHeight().background(BucketColors.getValue(b)))
        }
        if (other > 0) Box(Modifier.weight(other / total).fillMaxHeight().background(OtherApps))
        if (report.free > 0) Spacer(Modifier.weight(report.free / total))
    }
}

@Composable
private fun Legend(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(9.dp).clip(RoundedCornerShape(3.dp)).background(color))
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = color, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = 0.16f)).padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

@Composable
private fun BucketCard(
    bucket: Bucket, icon: ImageVector, title: String, detail: String, bytes: Long, modifier: Modifier,
    attention: Boolean = false, locked: Boolean = false, onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src) && onClick != null
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, Motion.sp(0.5f, Spring.StiffnessMedium), label = "bucketScale")
    val tint = BucketColors.getValue(bucket)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        modifier = modifier.paneItem("storage:${bucket.name}")
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(Shape14)
            .background(colors.surface).then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.10f)) else Modifier)
            .glideBorder(hot, Shape14, pal.signal, pal.line)
            .then(if (onClick != null) Modifier.hoverable(src)
                .clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
                .controllerConfirm(onClick = onClick) else Modifier.hoverable(src))
            .heightIn(min = 64.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(tint)) {
            Icon(icon, contentDescription = null, tint = Color(0xFF0B0D10), modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, fontSize = 12.5.sp, color = if (attention) AttentionAmber else colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(gb(bytes), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
        when {
            locked -> Icon(Icons.Outlined.Lock, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
            onClick != null -> Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = if (hot) pal.signal else colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
            else -> Spacer(Modifier.width(16.dp))
        }
    }
}

@Composable
private fun Modifier.storageDialogWidth(): Modifier {
    val screen = LocalConfiguration.current.screenWidthDp.dp
    return width(maxOf(screen * 0.62f, minOf(420.dp, screen - 32.dp)).coerceAtMost(760.dp))
}

@Composable
private fun CleanUpDialog(report: StorageReport, sessionRunning: Boolean, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val available = CleanItem.entries.filter { StorageState.bytes(report, it) > 0 }
    var picked by remember { mutableStateOf(available.filter { it in StorageState.SAFE }.toSet()) }
    val total = picked.sumOf { StorageState.bytes(report, it) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    AlertDialog(
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.storageDialogWidth(),
        onDismissRequest = { if (!StorageState.cleaning) onDismiss() },
        title = { Text(stringResource(R.string.storage_clean_up_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.storage_clean_up_lede), fontSize = 13.sp, color = colors.onSurfaceVariant)
                if (available.isEmpty()) Text(stringResource(R.string.storage_nothing_to_clean), fontSize = 14.sp, color = colors.onBackground)
                available.forEachIndexed { i, item ->
                    val on = item in picked
                    CleanRow(
                        item, report, on, if (i == 0) Modifier.focusRequester(first) else Modifier,
                    ) { picked = if (on) picked - item else picked + item }
                }
                Text(
                    stringResource(R.string.storage_selected, gb(total), gb(report.free), gb(report.free + total)),
                    fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
                )
                if (StorageState.cleaning) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp), color = pal.signal)
                    Text(stringResource(R.string.storage_cleaning), fontSize = 13.sp, color = colors.onBackground)
                }
            }
        },
        confirmButton = {
            if (picked.isNotEmpty() && !sessionRunning && !StorageState.busy) {
                FocusText(stringResource(R.string.storage_free_button, gb(total)), pal.signal) {
                    StorageState.clean(ctx, picked) { onDismiss() }
                }
            }
        },
        dismissButton = {
            FocusText(stringResource(R.string.common_cancel), colors.onBackground) { if (!StorageState.cleaning) onDismiss() }
        },
    )
}

@Composable
private fun CleanRow(item: CleanItem, report: StorageReport, on: Boolean, modifier: Modifier, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val unsureCount = report.leftovers.count { !it.safe }
    val safeCount = report.leftovers.count { it.safe }
    val oldTools = report.unusedTools.filter { it.reason != ToolReason.CUSTOM }
    val custom = report.unusedTools.filter { it.reason == ToolReason.CUSTOM }
    val unusedLabels = report.unusedComponents.map { componentLabel(it) }
    val (title, detail, tag) = when (item) {
        CleanItem.OLD_TOOLS -> Triple(stringResource(R.string.storage_item_runtimes), oldTools.joinToString(", ") { it.name }, 0)
        CleanItem.LEFTOVERS -> Triple(stringResource(R.string.storage_item_leftovers), pluralStringResource(R.plurals.storage_item_leftovers_detail, safeCount, safeCount), 0)
        CleanItem.LEFTOVERS_UNSURE -> Triple(stringResource(R.string.storage_item_leftovers_unsure), pluralStringResource(R.plurals.storage_item_leftovers_unsure_detail, unsureCount, unsureCount), 2)
        CleanItem.LOGS -> Triple(stringResource(R.string.storage_item_logs), stringResource(R.string.storage_item_logs_detail), 0)
        CleanItem.UNUSED_CUSTOM -> Triple(custom.joinToString(", ") { it.name }, stringResource(R.string.storage_item_custom_detail), 1)
        CleanItem.UNUSED_COMPONENTS -> Triple(stringResource(R.string.storage_item_components), unusedLabels.joinToString(", "), 1)
        CleanItem.SHADERS -> Triple(stringResource(R.string.storage_item_shaders), stringResource(R.string.storage_item_shaders_detail), 2)
        CleanItem.SYSTEM_CACHES -> Triple(stringResource(R.string.storage_item_system_caches), stringResource(R.string.storage_item_system_caches_detail), 0)
    }
    ToggleRow(
        title, detail, StorageState.bytes(report, item), on, modifier,
        when (tag) {
            0 -> stringResource(R.string.storage_tag_safe) to pal.good
            1 -> stringResource(R.string.storage_tag_unused) to colors.onSurfaceVariant
            else -> stringResource(if (item == CleanItem.SHADERS) R.string.storage_tag_stutter else R.string.storage_tag_saves) to AttentionAmber
        },
        onToggle,
    )
}

@Composable
private fun ToggleRow(title: String, detail: String, bytes: Long, on: Boolean, modifier: Modifier, pill: Pair<String, Color>, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value
    val shape = RoundedCornerShape(12.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth().clip(shape)
            .background(if (hot) pal.signal.copy(alpha = 0.10f) else colors.surfaceVariant.copy(alpha = 0.5f))
            .glideBorder(hot, shape, pal.signal, pal.line)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Checkbox, onClick = onToggle)
            .controllerConfirm(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(22.dp).clip(RoundedCornerShape(6.dp))
                .background(if (on) pal.signal else Color.Transparent)
                .border(2.dp, if (on) pal.signal else colors.onSurfaceVariant, RoundedCornerShape(6.dp)),
        ) { if (on) Icon(Icons.Filled.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp)) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Pill(pill.first, pill.second)
            }
            Text(detail, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(gb(bytes), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
    }
}

@Composable
private fun SubHeader(title: String, detail: String?, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp).controllerBack(onBack),
    ) {
        BackLink(stringResource(R.string.storage_back), compact = true, onClick = onBack)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable
private fun GamesView(report: StorageReport, sessionRunning: Boolean, a: FrontEndActions, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var sort by rememberSaveable { mutableStateOf(0) }
    var confirm by remember { mutableStateOf<GameUsage?>(null) }
    val games = when (sort) {
        1 -> report.games.sortedBy { if (it.lastPlayed == 0L) Long.MIN_VALUE else it.lastPlayed }
        2 -> report.games.filter { !it.internal }
        else -> report.games
    }
    val max = report.games.maxOfOrNull { it.total }?.coerceAtLeast(1) ?: 1
    val measured = gb(report.games.sumOf { it.total }) + if (report.games.all { it.sized }) "" else "+"
    SubHeader(stringResource(R.string.storage_games), stringResource(R.string.storage_games_with_data, measured), onBack)
    Box(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        SheetChips(listOf(stringResource(R.string.storage_sort_largest), stringResource(R.string.storage_sort_least_played), stringResource(R.string.storage_sort_sd)), sort, null) { sort = it }
    }
    if (sessionRunning) { Note(stringResource(R.string.storage_session_running)); Spacer(Modifier.height(8.dp)) }
    ActionStatus()
    Column(Modifier.fillMaxWidth().clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14)) {
        if (games.isEmpty()) Text(stringResource(R.string.storage_no_games), fontSize = 14.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        games.forEachIndexed { i, g ->
            BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < NARROW_ROW
            Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Box(Modifier.size(42.dp).clip(RoundedCornerShape(8.dp)).background(artBrush(hueOf(g.name)))) {
                    if (g.art != null) AsyncImage(model = g.art, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(42.dp))
                }
                Column(Modifier.weight(1.3f)) {
                    Text(gameName(g), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        listOfNotNull(
                            stringResource(R.string.storage_game_parts, gameSize(g), gb(g.data)).takeIf { narrow },
                            g.library.takeIf { !g.internal },
                            stringResource(R.string.storage_compressed).takeIf { g.packed },
                            if (g.lastPlayed > 0) stringResource(R.string.storage_played, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(g.lastPlayed * 1000))) else stringResource(R.string.storage_never_played),
                        ).joinToString(" · "),
                        fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = if (narrow) 2 else 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!narrow) Column(Modifier.weight(1f)) {
                    Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xFF0A0C0F))) {
                        listOf(g.game to BucketColors.getValue(Bucket.GAMES), g.prefix to BucketColors.getValue(Bucket.GAME_DATA), (g.shaders + g.workshop.coerceAtLeast(0)) to Color(0xFFC5B8FF))
                            .forEach { (v, c) -> if (v > 0) Box(Modifier.weight(v.toFloat() / max).fillMaxHeight().background(c)) }
                        val rest = max - g.total
                        if (rest > 0) Spacer(Modifier.weight(rest.toFloat() / max))
                    }
                    Text(
                        stringResource(R.string.storage_game_parts, gameSize(g), gb(g.data)),
                        fontSize = 11.5.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp), maxLines = 2,
                    )
                }
                Text(if (g.sized) gb(g.total) else "…", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, modifier = Modifier.widthIn(min = 72.dp))
                val packAction = @Composable {
                    SecondaryButton(
                        stringResource(if (g.packed) R.string.storage_uncompress else R.string.storage_compress), compact = true,
                        enabled = !sessionRunning && !StorageState.busy && g.gameDir != null && g.sized,
                        modifier = Modifier.widthIn(min = 104.dp),
                    ) { if (g.packed) StorageState.unpackGame(ctx, g) else StorageState.packGame(ctx, g) }
                }
                val uninstall = @Composable {
                    SecondaryButton(stringResource(R.string.storage_uninstall), compact = true, enabled = !sessionRunning) { confirm = g }
                }
                val packable = g.packed || StorageState.canPack(g)
                if (narrow) Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) { if (packable) packAction(); uninstall() }
                else { if (packable) packAction() else Spacer(Modifier.width(104.dp)); uninstall() }
            }
            }
            if (i < games.lastIndex) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
        }
    }
    Spacer(Modifier.height(8.dp))
    Note(stringResource(R.string.storage_games_note))
    confirm?.let { g ->
        val otherClient = g.x64 != (SessionPrefs.steamClientArch(LocalContext.current) == "x86_64")
        if (otherClient) AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.storage_uninstall_title, gameName(g))) },
            text = { Text(stringResource(if (g.x64) R.string.storage_uninstall_in_x64 else R.string.storage_uninstall_in_arm64), fontSize = 14.sp) },
            confirmButton = {
                val ok = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { ok.requestFocus() } }
                FocusText(stringResource(R.string.common_ok), pal.signal, modifier = Modifier.focusRequester(ok)) { confirm = null }
            },
        ) else AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.storage_uninstall_title, gameName(g))) },
            text = { Text(stringResource(R.string.storage_uninstall_body, gameSize(g)), fontSize = 14.sp) },
            confirmButton = { FocusText(stringResource(R.string.storage_open_steam), pal.signal) { confirm = null; a.onSteamUrl("steam://uninstall/${g.appId}") } },
            dismissButton = {
                val cancel = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { cancel.requestFocus() } }
                FocusText(stringResource(R.string.common_cancel), colors.onBackground, modifier = Modifier.focusRequester(cancel)) { confirm = null }
            },
        )
    }
}

private fun gameSize(g: GameUsage): String = if (g.sized) gb(g.game) else "…"

@Composable
private fun gameName(g: GameUsage): String = if (g.x64) stringResource(R.string.storage_game_x64, g.name) else g.name

@Composable
private fun ToolsView(report: StorageReport, sessionRunning: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var confirm by remember { mutableStateOf<ToolUsage?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    val unused = report.unusedTools
    val inUse = report.tools.filter { it.state != ToolState.UNUSED }
    SubHeader(
        stringResource(R.string.storage_tools),
        stringResource(R.string.storage_tools_detail, gb(report.tools.sumOf { it.bytes }), gb(unused.sumOf { it.bytes })), onBack,
    ) {
        if (unused.isNotEmpty()) PrimaryButton(stringResource(R.string.storage_remove_unused, gb(unused.sumOf { it.bytes })), compact = true,
            enabled = !sessionRunning && !StorageState.busy) { confirmAll = true }
    }
    if (sessionRunning) { Note(stringResource(R.string.storage_session_running)); Spacer(Modifier.height(4.dp)) }
    ActionStatus()
    ProtonCardGroup(sessionRunning)
    SectionTitle(stringResource(R.string.storage_in_use), null)
    ToolList(inUse, sessionRunning) { }
    if (unused.isNotEmpty()) {
        SectionTitle(stringResource(R.string.storage_not_used), null)
        ToolList(unused, sessionRunning) { confirm = it }
    }
    confirm?.let { t ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.storage_remove_title, t.name)) },
            text = { Text(toolDetail(t) + "\n\n" + stringResource(if (t.reason == ToolReason.STEAMVR) R.string.storage_remove_body_steamvr else R.string.storage_remove_body, gb(t.bytes)), fontSize = 14.sp) },
            confirmButton = { FocusText(stringResource(R.string.storage_remove), colors.error) { confirm = null; StorageState.removeTool(ctx, t) { } } },
            dismissButton = {
                val cancel = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { cancel.requestFocus() } }
                FocusText(stringResource(R.string.common_cancel), colors.onBackground, modifier = Modifier.focusRequester(cancel)) { confirm = null }
            },
        )
    }
    if (confirmAll) AlertDialog(
        onDismissRequest = { confirmAll = false },
        title = { Text(stringResource(R.string.storage_remove_unused, gb(unused.sumOf { it.bytes }))) },
        text = { Text(unused.joinToString("\n") { "• " + it.name + "  " + gb(it.bytes) }, fontSize = 14.sp) },
        confirmButton = {
            FocusText(stringResource(R.string.storage_remove), colors.error) {
                confirmAll = false
                StorageState.clean(ctx, setOf(CleanItem.OLD_TOOLS, CleanItem.UNUSED_CUSTOM)) { }
            }
        },
        dismissButton = {
            val cancel = remember { FocusRequester() }
            LaunchedEffect(Unit) { runCatching { cancel.requestFocus() } }
            FocusText(stringResource(R.string.common_cancel), colors.onBackground, modifier = Modifier.focusRequester(cancel)) { confirmAll = false }
        },
    )
}

@Composable
private fun ProtonCardGroup(sessionRunning: Boolean) {
    val ctx = LocalContext.current
    val card = remember { ProtonOnCard.card(ctx) }
    var on by remember { mutableStateOf(SessionPrefs.protonOnCard(ctx)) }
    if (card == null && !on) return
    SettingsGroup(stringResource(R.string.gstore_sd_card)) {
        SettingsRow(stringResource(R.string.storage_proton_card), stringResource(R.string.storage_proton_card_hint)) {
            ToggleSwitch(
                on, enabled = !sessionRunning && !StorageState.busy && (card != null || on),
                label = stringResource(R.string.storage_proton_card), modifier = Modifier.testTag("setting-proton-card"),
            ) { StorageState.protonOnCard(ctx, it) { on = SessionPrefs.protonOnCard(ctx) } }
        }
    }
}

@Composable
private fun toolDetail(t: ToolUsage): String = when (t.reason) {
    ToolReason.DEFAULT_PROTON -> stringResource(R.string.storage_tool_default_proton)
    ToolReason.PROTON -> stringResource(R.string.storage_tool_proton)
    ToolReason.VALVE_PROTON_IDLE -> stringResource(R.string.storage_tool_custom_unused)
    ToolReason.FEX_RUNTIME -> stringResource(R.string.storage_tool_fex_runtime)
    ToolReason.ARM_RUNTIME -> stringResource(R.string.storage_tool_arm_runtime)
    ToolReason.REDISTRIBUTABLES -> stringResource(R.string.storage_tool_redist)
    ToolReason.FEX -> stringResource(R.string.storage_tool_fex)
    ToolReason.ANTICHEAT_RUNTIME -> stringResource(R.string.storage_tool_anticheat)
    ToolReason.STEAM_TOOL -> stringResource(R.string.storage_tool_steam)
    ToolReason.OLD_RUNTIME -> stringResource(R.string.storage_tool_old_runtime)
    ToolReason.X86_PROTON -> stringResource(R.string.storage_tool_x86_proton)
    ToolReason.CUSTOM_UNKNOWN -> stringResource(R.string.storage_tool_custom_unknown)
    ToolReason.X64_CLIENT -> stringResource(R.string.storage_tool_x64_client)
    ToolReason.STEAMVR -> stringResource(R.string.storage_tool_steamvr)
    ToolReason.CUSTOM -> when {
        t.isDefault -> stringResource(R.string.storage_tool_custom_default)
        t.games > 0 -> pluralStringResource(R.plurals.storage_tool_custom_games, t.games, t.games)
        else -> stringResource(R.string.storage_tool_custom_unused)
    }
}

@Composable
private fun ToolList(tools: List<ToolUsage>, sessionRunning: Boolean, onRemove: (ToolUsage) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    ListCard {
        tools.forEachIndexed { i, t ->
            ItemRow(
                t.name, toolDetail(t), t.bytes, i == tools.lastIndex,
                pill = {
                    when (t.state) {
                        ToolState.IN_USE -> Pill(if (t.isDefault) stringResource(R.string.storage_tag_default) else pluralStringResource(R.plurals.storage_tag_games, t.games, t.games), pal.signal)
                        ToolState.REQUIRED -> Pill(stringResource(R.string.storage_tag_required), colors.onSurfaceVariant)
                        ToolState.UNUSED -> Pill(stringResource(R.string.storage_tag_not_used), AttentionAmber)
                    }
                },
                action = {
                    if (t.state == ToolState.UNUSED) SecondaryButton(stringResource(R.string.storage_remove), compact = true, enabled = !sessionRunning && !StorageState.busy) { onRemove(t) }
                    else Icon(Icons.Outlined.Lock, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                },
            )
        }
    }
}

@Composable
internal fun LowSpaceDialog(free: Long, warn: Boolean, onWarnChange: (Boolean) -> Unit, onFreeUp: () -> Unit, onPlay: () -> Unit, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val report = StorageState.report
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.storage_low_title, gb(free))) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.storage_low_body), fontSize = 14.sp)
                if (report != null && StorageState.safeBytes(report) > 0) Text(
                    stringResource(R.string.storage_low_safe, gb(StorageState.safeBytes(report))), fontSize = 13.sp, color = pal.good,
                )
                DialogToggleRow(stringResource(R.string.storage_low_never), !warn) { onWarnChange(!it) }
            }
        },
        confirmButton = { FocusText(stringResource(R.string.storage_free_up), pal.signal, modifier = Modifier.focusRequester(focus), onClick = onFreeUp) },
        dismissButton = { FocusText(stringResource(R.string.storage_play_anyway), colors.onBackground, onClick = onPlay) },
    )
}

@Composable
private fun ActionStatus() {
    val pal = LocalPalette.current
    val colors = MaterialTheme.colorScheme
    when {
        StorageState.cleaning -> Row(
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14).padding(12.dp),
        ) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp), color = pal.signal)
            Text(StorageState.progress ?: stringResource(R.string.storage_cleaning), fontSize = 13.sp, color = colors.onBackground)
        }
        StorageState.lastError != null -> { Note(stringResource(R.string.storage_failed, StorageState.lastError ?: "")); Spacer(Modifier.height(8.dp)) }
        StorageState.lastFreed != null -> { Note(stringResource(R.string.storage_freed, gb(StorageState.lastFreed ?: 0))); Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun componentLabel(c: ComponentUsage): String {
    val name = com.droiddeck.launcher.session.ComponentsManager.LABEL[c.comp] ?: c.comp
    return if (c.packageFile != null) "$name ${c.version}"
    else stringResource(R.string.storage_component_original, name, c.protonName ?: c.protonId.orEmpty())
}

@Composable
private fun ListCard(content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    Column(Modifier.fillMaxWidth().clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14)) { content() }
}

@Composable
private fun ItemRow(
    title: String, detail: String?, bytes: Long, last: Boolean, pill: (@Composable () -> Unit)? = null,
    selected: Boolean? = null, onSelect: () -> Unit = {}, selectable: Boolean = true, slot: Boolean = false,
    stack: Boolean = pill != null, action: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tight = maxWidth < NARROW_ROW
        val narrow = tight && stack
        val size = @Composable {
            Text(if (bytes < 0) "…" else gb(bytes), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground,
                modifier = if (narrow) Modifier else Modifier.widthIn(min = 70.dp))
        }
        Column(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (selected != null) SelectBox(selected, selectable, onSelect) else if (slot) Spacer(Modifier.size(40.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground, maxLines = if (narrow) 2 else 1, overflow = TextOverflow.Ellipsis)
                    if (detail != null) Text(detail, fontSize = 12.5.sp, color = colors.onSurfaceVariant, maxLines = if (tight) 2 else 1, overflow = TextOverflow.Ellipsis)
                }
                if (narrow) size() else {
                    pill?.invoke()
                    size()
                    action?.invoke()
                }
            }
            if (narrow) Row(
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                modifier = Modifier.fillMaxWidth(),
            ) {
                pill?.invoke()
                action?.invoke()
            }
        }
    }
    if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
}

@Composable
private fun SelectBox(on: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = enabled && (src.collectIsFocusedAsState().value || src.collectIsHoveredAsState().value)
    val shape = RoundedCornerShape(6.dp)
    val edge = when {
        on || hot -> pal.signal
        enabled -> colors.onSurfaceVariant
        else -> colors.onSurfaceVariant.copy(alpha = 0.35f)
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp))
            .background(if (hot) pal.signal.copy(alpha = 0.12f) else Color.Transparent)
            .then(if (enabled) Modifier.hoverable(src)
                .clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Checkbox, onClick = onToggle)
                .controllerConfirm(onClick = onToggle) else Modifier),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(22.dp).clip(shape).background(if (on) pal.signal else Color.Transparent).border(2.dp, edge, shape),
        ) { if (on) Icon(Icons.Filled.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp)) }
    }
}

@Composable
private fun ConfirmDialog(title: String, body: String, confirm: String, danger: Boolean = true, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val accent = if (danger) MaterialTheme.colorScheme.error else LocalPalette.current.signal
    val cancel = stringResource(R.string.common_cancel)
    val glide = LocalFocusGlide.current
    val view = androidx.compose.ui.platform.LocalView.current
    val confirmNow = androidx.compose.runtime.rememberUpdatedState(onConfirm)
    val dismissNow = androidx.compose.runtime.rememberUpdatedState(onDismiss)
    androidx.compose.runtime.DisposableEffect(Unit) {
        val at = focusAnchor(glide, androidx.compose.ui.geometry.Offset.Zero)
            ?: androidx.compose.ui.geometry.Rect(androidx.compose.ui.geometry.Offset(view.rootView.width / 2f, view.rootView.height / 2f), 1f)
        var confirmed = false
        val ask = StepAsk(
            anchor = at, side = StepSide.Left, accent = accent, items = 3, pillCorner = 12.dp, maxWidth = 360.dp,
            onDismiss = { dismissNow.value(); if (confirmed) confirmNow.value() },
            handle = { Icon(if (danger) Icons.Outlined.Delete else Icons.Filled.Check, null, tint = accent, modifier = Modifier.size(18.dp)) },
        ) {
            StepTitle(title)
            Text(body, fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.stepItem(1).padding(start = 4.dp, bottom = 12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth().stepItem(2)) {
                StepChoice(cancel, enabled = open, modifier = Modifier.focusRequester(first)) { Steps.fold() }
                StepChoice(confirm, danger = danger, enabled = open) { confirmed = true; Steps.fold() }
            }
        }
        Steps.ask(ask)
        onDispose { if (Steps.step === ask) Steps.drop() }
    }
}

private class DataTarget(val key: String, val label: String, val prefixes: List<Pair<java.io.File, Long>>, val shaders: List<Pair<java.io.File, Long>>)

@Composable
private fun GameDataView(report: StorageReport, sessionRunning: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val busy = sessionRunning || StorageState.busy
    var confirm by remember { mutableStateOf<com.droiddeck.launcher.storage.Leftover?>(null) }
    var confirmPrefix by remember { mutableStateOf<com.droiddeck.launcher.storage.GameUsage?>(null) }
    var confirmKept by remember { mutableStateOf<KeptPrefix?>(null) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var confirmBulk by remember { mutableStateOf(false) }
    val games = report.games.filter { it.data >= ONE_MB || it.prefixDir != null || !it.sized || gameKey(it) in picked }.sortedByDescending { it.data }
    val leftovers = report.leftovers.sortedByDescending { it.bytes }
    val safe = leftovers.filter { it.safe }
    val unsure = leftovers.filter { !it.safe }
    val kept = report.kept.filter { it.bytes + it.shaderBytes >= ONE_MB }.sortedByDescending { it.bytes + it.shaderBytes }
    val safeLabel = pluralStringResource(R.plurals.storage_item_leftovers_detail, safe.size, safe.size)
    val gameNames = games.associate { gameKey(it) to gameName(it) }
    val unsureNames = unsure.associate { leftoverKey(it) to leftoverName(it) }
    val keptNames = kept.associate { it.dir.path to keptName(it) }
    val targets = buildList {
        games.forEach { g ->
            add(DataTarget(gameKey(g), gameNames[gameKey(g)].orEmpty(),
                listOfNotNull(g.prefixDir?.let { it to g.prefix }), g.shaderDirs.takeIf { g.shaders > 0 }.orEmpty().mapIndexed { i, d -> d to if (i == 0) g.shaders else 0L }))
        }
        if (safe.isNotEmpty()) add(DataTarget("safe", safeLabel, safe.mapNotNull { l -> l.prefix?.let { it to l.prefixBytes } }, safe.mapNotNull { l -> l.shaders?.let { it to l.bytes - l.prefixBytes } }))
        unsure.forEach { l -> add(DataTarget("left:${leftoverKey(l)}", unsureNames[leftoverKey(l)].orEmpty(), listOfNotNull(l.prefix?.let { it to l.prefixBytes }), listOfNotNull(l.shaders?.let { it to l.bytes - l.prefixBytes }))) }
        kept.filter { StorageState.keptRemovable(report, it) }
            .forEach { k -> add(DataTarget("kept:${k.dir.path}", keptNames[k.dir.path].orEmpty(), listOf(k.dir to k.bytes), listOfNotNull(k.shaders?.let { it to k.shaderBytes }))) }
    }.associateBy { it.key }
    val chosen = picked.mapNotNull { targets[it] }
    fun bytesOf(t: DataTarget, prefixes: Boolean, shaders: Boolean): Long =
        (if (prefixes) t.prefixes.sumOf { it.second } else 0L) + (if (shaders) t.shaders.sumOf { it.second } else 0L)
    fun toggle(key: String) { picked = if (key in picked) picked - key else picked + key }
    SubHeader(stringResource(R.string.storage_game_data), stringResource(R.string.storage_game_data_hint, gb(report.prefixes), gb(report.workshop), gb(report.shaders)), onBack) {
        if (chosen.isNotEmpty()) PrimaryButton(stringResource(R.string.storage_remove_selected, gb(chosen.sumOf { bytesOf(it, true, true) })), compact = true, enabled = !busy) { confirmBulk = true }
    }
    ActionStatus()
    if (sessionRunning) { Note(stringResource(R.string.storage_session_running)); Spacer(Modifier.height(4.dp)) }
    SectionTitle(stringResource(R.string.storage_data_installed), gb(games.sumOf { it.data }) + if (games.all { it.sized }) "" else "+")
    ListCard {
        if (games.isEmpty()) Text(stringResource(R.string.storage_no_games), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        games.forEachIndexed { i, g ->
            val key = gameKey(g)
            ItemRow(
                gameName(g), stringResource(R.string.storage_data_parts, gb(g.prefix), gb(g.shaders), if (g.sized) gb(g.workshop) else "…"), if (g.sized) g.data else -1, i == games.lastIndex,
                selected = key in picked, selectable = !busy && (g.prefixDir != null || g.shaders > 0), onSelect = { toggle(key) }, stack = true,
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton(stringResource(R.string.storage_clear_shaders), compact = true, enabled = !busy && g.shaders >= ONE_MB) { StorageState.clearShaders(ctx, g.appId, g.x64) }
                        SecondaryButton(stringResource(R.string.storage_reset_prefix), compact = true, enabled = !busy && g.prefixDir != null) { confirmPrefix = g }
                    }
                },
            )
        }
    }
    if (!report.leftoversChecked) {
        SectionTitle(stringResource(R.string.storage_data_leftovers), null)
        Note(stringResource(R.string.storage_leftovers_unchecked))
    }
    if (leftovers.isNotEmpty()) {
        SectionTitle(stringResource(R.string.storage_data_leftovers), gb(leftovers.sumOf { it.bytes }))
        ListCard {
            if (safe.isNotEmpty()) ItemRow(
                safeLabel, null, safe.sumOf { it.bytes }, unsure.isEmpty(),
                pill = { Pill(stringResource(R.string.storage_tag_safe), LocalPalette.current.good) },
                selected = "safe" in picked, selectable = !busy, onSelect = { toggle("safe") },
                action = { SecondaryButton(stringResource(R.string.storage_remove), compact = true, enabled = !busy) { StorageState.clean(ctx, setOf(CleanItem.LEFTOVERS)) { } } },
            )
            unsure.forEachIndexed { i, l ->
                val key = "left:${leftoverKey(l)}"
                ItemRow(
                    leftoverName(l), stringResource(R.string.storage_leftover_unsure_detail), l.bytes, i == unsure.lastIndex,
                    pill = { Pill(stringResource(R.string.storage_tag_saves), AttentionAmber) },
                    selected = key in picked, selectable = !busy, onSelect = { toggle(key) },
                    action = { SecondaryButton(stringResource(R.string.storage_remove), compact = true, enabled = !busy) { confirm = l } },
                )
            }
        }
    }
    if (kept.isNotEmpty()) {
        SectionTitle(stringResource(R.string.storage_data_other), gb(kept.sumOf { it.bytes + it.shaderBytes }))
        ListCard {
            kept.forEachIndexed { i, k ->
                val removable = StorageState.keptRemovable(report, k)
                val reset = k.owner == PrefixOwner.SHARED || k.owner == PrefixOwner.GAME
                val key = "kept:${k.dir.path}"
                ItemRow(
                    keptName(k),
                    listOfNotNull(when (k.owner) {
                        PrefixOwner.SHARED -> stringResource(R.string.storage_shared_prefix_detail)
                        PrefixOwner.LAUNCHER -> if (k.users.isEmpty()) stringResource(R.string.storage_launcher_prefix)
                            else stringResource(R.string.storage_launcher_used_by, k.users.distinct().joinToString(", "))
                        PrefixOwner.GAME -> stringResource(R.string.storage_prefix_shaders, gb(k.bytes), gb(k.shaderBytes))
                        PrefixOwner.UNKNOWN -> stringResource(R.string.storage_leftover_unsure_detail)
                    }, k.shaderBytes.takeIf { it >= ONE_MB && k.owner != PrefixOwner.GAME }?.let { stringResource(R.string.storage_bulk_shaders) + " " + gb(it).replace(' ', ' ') }).joinToString(" · "),
                    k.bytes + k.shaderBytes, i == kept.lastIndex,
                    pill = if (!removable) { { Pill(stringResource(R.string.storage_tag_required), MaterialTheme.colorScheme.onSurfaceVariant) } }
                        else if (k.owner == PrefixOwner.UNKNOWN) { { Pill(stringResource(R.string.storage_tag_saves), AttentionAmber) } } else null,
                    selected = if (removable) key in picked else null, slot = true, selectable = !busy, onSelect = { toggle(key) },
                    action = if (removable) {
                        { SecondaryButton(stringResource(if (reset) R.string.storage_reset_prefix else R.string.storage_remove), compact = true, enabled = !busy) { confirmKept = k } }
                    } else null,
                )
            }
        }
    }
    if (confirmBulk) BulkRemoveDialog(
        chosen,
        hasPrefixes = chosen.any { it.prefixes.isNotEmpty() }, hasShaders = chosen.any { it.shaders.isNotEmpty() },
        bytesOf = ::bytesOf,
        onConfirm = { prefixes, shaders ->
            StorageState.removeDirs(ctx, chosen.flatMap { (if (prefixes) it.prefixes.map { p -> p.first } else emptyList()) + (if (shaders) it.shaders.map { c -> c.first } else emptyList()) })
            picked = emptySet()
        },
        onDismiss = { confirmBulk = false },
    )
    confirmKept?.let { k ->
        val reset = k.owner == PrefixOwner.SHARED || k.owner == PrefixOwner.GAME
        ConfirmDialog(
            stringResource(if (reset) R.string.storage_reset_prefix_title else R.string.storage_remove_title, keptName(k)),
            when (k.owner) {
                PrefixOwner.SHARED -> stringResource(R.string.storage_reset_shared_confirm, gb(k.bytes))
                PrefixOwner.GAME -> stringResource(R.string.storage_reset_prefix_confirm, gb(k.bytes), k.library)
                PrefixOwner.LAUNCHER -> stringResource(R.string.storage_remove_launcher_confirm, gb(k.bytes + k.shaderBytes))
                PrefixOwner.UNKNOWN -> stringResource(R.string.storage_leftover_confirm, gb(k.bytes + k.shaderBytes))
            },
            stringResource(if (reset) R.string.storage_reset_prefix else R.string.storage_remove),
            onConfirm = { StorageState.resetKept(ctx, k) }, onDismiss = { confirmKept = null },
        )
    }
    confirmPrefix?.let { g ->
        ConfirmDialog(
            stringResource(R.string.storage_reset_prefix_title, gameName(g)),
            stringResource(R.string.storage_reset_prefix_confirm, gb(g.prefix), g.library), stringResource(R.string.storage_reset_prefix),
            onConfirm = { StorageState.resetPrefix(ctx, g) }, onDismiss = { confirmPrefix = null },
        )
    }
    confirm?.let { l ->
        ConfirmDialog(
            stringResource(R.string.storage_remove_title, leftoverName(l)),
            stringResource(R.string.storage_leftover_confirm, gb(l.bytes)), stringResource(R.string.storage_remove),
            onConfirm = { StorageState.removeLeftover(ctx, l) }, onDismiss = { confirm = null },
        )
    }
}

@Composable
private fun BulkRemoveDialog(
    chosen: List<DataTarget>, hasPrefixes: Boolean, hasShaders: Boolean, bytesOf: (DataTarget, Boolean, Boolean) -> Long,
    onConfirm: (prefixes: Boolean, shaders: Boolean) -> Unit, onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var prefixes by remember { mutableStateOf(hasPrefixes) }
    var shaders by remember { mutableStateOf(hasShaders) }
    val total = chosen.sumOf { bytesOf(it, prefixes, shaders) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    AlertDialog(
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.storageDialogWidth(),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.storage_remove_selected, gb(total))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(chosen.joinToString("\n") { "• " + it.label }, fontSize = 14.sp, color = colors.onBackground)
                Spacer(Modifier.height(4.dp))
                if (hasPrefixes) ToggleRow(
                    stringResource(R.string.storage_bulk_prefixes), stringResource(R.string.storage_bulk_prefixes_detail),
                    chosen.sumOf { bytesOf(it, true, false) }, prefixes, Modifier.focusRequester(first),
                    stringResource(R.string.storage_tag_saves) to AttentionAmber,
                ) { prefixes = !prefixes }
                if (hasShaders) ToggleRow(
                    stringResource(R.string.storage_bulk_shaders), stringResource(R.string.storage_item_shaders_detail),
                    chosen.sumOf { bytesOf(it, false, true) }, shaders, if (hasPrefixes) Modifier else Modifier.focusRequester(first),
                    stringResource(R.string.storage_tag_stutter) to AttentionAmber,
                ) { shaders = !shaders }
            }
        },
        confirmButton = {
            if (prefixes || shaders) FocusText(stringResource(R.string.storage_remove), colors.error) { onDismiss(); onConfirm(prefixes, shaders) }
        },
        dismissButton = { FocusText(stringResource(R.string.common_cancel), colors.onBackground, onClick = onDismiss) },
    )
}

private fun gameKey(g: com.droiddeck.launcher.storage.GameUsage) = "game:${g.x64}:${g.appId}:${g.prefixDir?.path}"

private fun leftoverKey(l: com.droiddeck.launcher.storage.Leftover) = l.prefix?.path ?: l.shaders?.path ?: l.appId.toString()

@Composable
private fun keptName(k: KeptPrefix): String {
    val name = when (k.owner) {
        PrefixOwner.SHARED -> stringResource(R.string.storage_shared_prefix)
        PrefixOwner.GAME -> k.name ?: stringResource(R.string.storage_data_other_title)
        else -> k.name ?: k.dir.name
    }
    return if (k.x64) stringResource(R.string.storage_game_x64, name) else name
}

@Composable
private fun leftoverName(l: com.droiddeck.launcher.storage.Leftover): String = when {
    l.name != null -> l.name
    l.shortcut -> stringResource(R.string.storage_shortcut_app, l.appId.toString())
    else -> stringResource(R.string.storage_steam_app, l.appId)
}

@Composable
private fun StoreGamesView(report: StorageReport, sessionRunning: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val uninstalling = com.droiddeck.launcher.stores.StoresState.uninstalling
    val busy = sessionRunning || StorageState.busy || uninstalling.isNotEmpty()
    var confirm by remember { mutableStateOf<List<StoreGameUsage>>(emptyList()) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    val games = report.storeGames
    val chosen = games.filter { it.game.folder.path in picked && !com.droiddeck.launcher.stores.download.DownloadQueue.isActive(it.game.key) }
    SubHeader(stringResource(R.string.storage_stores),
        pluralStringResource(R.plurals.storage_games_installed, games.size, games.size) + " · " + gb(games.sumOf { StorageState.storeBytes(it).coerceAtLeast(0) }), onBack) {
        if (chosen.isNotEmpty()) PrimaryButton(stringResource(R.string.storage_uninstall_selected, gb(chosen.sumOf { StorageState.storeBytes(it).coerceAtLeast(0) })), compact = true, enabled = !busy) { confirm = chosen }
    }
    ActionStatus()
    if (sessionRunning) { Note(stringResource(R.string.storage_session_running)); Spacer(Modifier.height(4.dp)) }
    ListCard {
        if (games.isEmpty()) Text(stringResource(R.string.storage_no_games), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        games.forEachIndexed { i, g ->
            val removing = g.game.key in uninstalling
            val downloading = com.droiddeck.launcher.stores.download.DownloadQueue.isActive(g.game.key)
            val key = g.game.folder.path
            ItemRow(
                g.game.sidecar.title,
                if (g.internal) g.game.sidecar.store.label else g.game.sidecar.store.label + " · " + stringResource(R.string.fm_drive_sd),
                StorageState.storeBytes(g), i == games.lastIndex,
                selected = key in picked && !downloading, selectable = !busy && !downloading, onSelect = { picked = if (key in picked) picked - key else picked + key },
                action = {
                    SecondaryButton(stringResource(if (removing) R.string.stores_uninstalling else R.string.storage_uninstall), compact = true,
                        enabled = !busy && !downloading) { confirm = listOf(g) }
                },
            )
        }
    }
    if (confirm.isNotEmpty()) {
        val list = confirm
        val total = gb(list.sumOf { StorageState.storeBytes(it).coerceAtLeast(0) })
        ConfirmDialog(
            if (list.size == 1) stringResource(R.string.stores_uninstall_title, list[0].game.sidecar.title) else stringResource(R.string.storage_uninstall_selected, total),
            (if (list.size == 1) "" else list.joinToString("\n") { "• " + it.game.sidecar.title } + "\n\n") + stringResource(R.string.stores_uninstall_body_size, total),
            stringResource(R.string.storage_uninstall),
            onConfirm = { StorageState.uninstallStoreGames(ctx, list); picked = emptySet() }, onDismiss = { confirm = emptyList() },
        )
    }
}

/** What the Agent tab added to the Linux userland, with sizes once measured. */
private fun agentBytes(): List<Pair<AgentStorage.Item, Long>> =
    AgentStorage.Item.entries.mapNotNull { item -> AgentStorage.sizes[item]?.takeIf { it >= ONE_MB }?.let { item to it } }

private fun cacheName(kind: SystemCache) = when (kind) {
    SystemCache.TEMP -> R.string.storage_cache_temp
    SystemCache.PACKAGES -> R.string.storage_cache_packages
    SystemCache.STEAM_WEB -> R.string.storage_cache_steam_web
    SystemCache.STEAM_CORRUPT -> R.string.storage_cache_steam_corrupt
}

/**
 * The Linux system bucket opened up: caches that come back on their own, what the Agent tab installed, and the rest,
 * which runs everything and stays.
 */
@Composable
private fun SystemView(report: StorageReport, sessionRunning: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val busy = sessionRunning || StorageState.busy
    var confirmAgent by remember { mutableStateOf<AgentStorage.Item?>(null) }
    var confirmCheckout by remember { mutableStateOf<com.droiddeck.launcher.storage.CheckoutUsage?>(null) }
    val removing = AgentStorage.removing.size
    var wasRemoving by remember { mutableStateOf(false) }
    LaunchedEffect(removing) {
        if (wasRemoving && removing == 0) StorageState.refresh(ctx, force = true)
        wasRemoving = removing > 0
    }
    val caches = report.systemCaches.sortedByDescending { it.bytes }
    val agent = agentBytes().sortedByDescending { it.second }
    val checkouts = report.checkouts.filter { it.bytes >= ONE_MB }
    val agentTotal = agent.sumOf { it.second } + checkouts.sumOf { it.bytes }
    val rest = (report.buckets.getValue(Bucket.SYSTEM) - report.systemCacheBytes - agentTotal).coerceAtLeast(0)
    SubHeader(stringResource(R.string.storage_system), stringResource(R.string.storage_system_clearable, gb(report.systemCacheBytes + agentTotal)), onBack) {
        if (caches.isNotEmpty()) PrimaryButton(stringResource(R.string.storage_free_button, gb(report.systemCacheBytes)), compact = true, enabled = !busy) {
            StorageState.clean(ctx, setOf(CleanItem.SYSTEM_CACHES)) { }
        }
    }
    ActionStatus()
    if (sessionRunning) { Note(stringResource(R.string.storage_session_running)); Spacer(Modifier.height(4.dp)) }
    if (caches.isNotEmpty()) {
        SectionTitle(stringResource(R.string.storage_item_system_caches), gb(report.systemCacheBytes))
        ListCard {
            caches.forEachIndexed { i, c ->
                ItemRow(stringResource(cacheName(c.kind)), stringResource(R.string.storage_cache_detail), c.bytes, i == caches.lastIndex,
                    pill = { Pill(stringResource(R.string.storage_tag_safe), LocalPalette.current.good) },
                    action = { SecondaryButton(stringResource(R.string.storage_clear), compact = true, enabled = !busy) { StorageState.clearSystemCache(ctx, c.kind) } })
            }
        }
    }
    if (agent.isNotEmpty() || checkouts.isNotEmpty()) {
        SectionTitle(stringResource(R.string.rail_agent), gb(agentTotal))
        ListCard {
            agent.forEachIndexed { i, (item, bytes) ->
                ItemRow(stringResource(agentStorageTitle(item)), stringResource(agentStorageWarning(item)), bytes, i == agent.lastIndex && checkouts.isEmpty(),
                    action = {
                        SecondaryButton(stringResource(R.string.storage_remove), compact = true,
                            enabled = AgentStorage.removing[item] != true && AgentHost.state != AgentHost.State.WORKING) { confirmAgent = item }
                    })
            }
            checkouts.forEachIndexed { i, c ->
                ItemRow(c.dir.name, stringResource(R.string.agent_storage_source_warning), c.bytes, i == checkouts.lastIndex,
                    action = {
                        SecondaryButton(stringResource(R.string.storage_remove), compact = true,
                            enabled = !busy && AgentHost.state != AgentHost.State.WORKING) { confirmCheckout = c }
                    })
            }
        }
    }
    SectionTitle(stringResource(R.string.storage_in_use), gb(rest))
    ListCard {
        ItemRow(stringResource(R.string.storage_system), stringResource(R.string.storage_system_hint), rest, true,
            action = { Icon(Icons.Outlined.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp)) })
    }
    confirmAgent?.let { item ->
        ConfirmDialog(
            stringResource(R.string.storage_remove_title, stringResource(agentStorageTitle(item))), stringResource(agentStorageWarning(item)),
            stringResource(R.string.storage_remove), onConfirm = { AgentStorage.remove(ctx, item) }, onDismiss = { confirmAgent = null },
        )
    }
    confirmCheckout?.let { c ->
        ConfirmDialog(
            stringResource(R.string.storage_remove_title, c.dir.name), stringResource(R.string.agent_storage_source_warning),
            stringResource(R.string.storage_remove), onConfirm = { StorageState.removeCheckout(ctx, c.dir) }, onDismiss = { confirmCheckout = null },
        )
    }
}

@Composable
internal fun ComponentsView(report: StorageReport, sessionRunning: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val pal = LocalPalette.current
    val colors = MaterialTheme.colorScheme
    val busy = sessionRunning || StorageState.busy
    var confirm by remember { mutableStateOf<ComponentUsage?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    val unused = report.unusedComponents
    SubHeader(stringResource(R.string.storage_components),
        stringResource(R.string.storage_tools_detail, gb(report.components.sumOf { it.bytes }), gb(unused.sumOf { it.bytes })), onBack) {
        if (unused.isNotEmpty()) PrimaryButton(stringResource(R.string.storage_remove_unused, gb(unused.sumOf { it.bytes })), compact = true, enabled = !busy) {
            confirmAll = true
        }
    }
    ActionStatus()
    if (sessionRunning) { Note(stringResource(R.string.storage_session_running)); Spacer(Modifier.height(4.dp)) }
    val packages = report.components.filter { it.packageFile != null }
    val originals = report.components.filter { it.packageFile == null }
    SectionTitle(stringResource(R.string.storage_components_packages), null)
    ListCard {
        if (packages.isEmpty()) Text(stringResource(R.string.storage_components_none), fontSize = 14.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        packages.forEachIndexed { i, c ->
            ItemRow(componentLabel(c), stringResource(if (c.inUse) R.string.storage_component_in_use else R.string.storage_component_unused), c.bytes, i == packages.lastIndex,
                pill = { Pill(stringResource(if (c.inUse) R.string.storage_tag_in_use else R.string.storage_tag_not_used), if (c.inUse) pal.signal else AttentionAmber) },
                action = { if (!c.inUse) SecondaryButton(stringResource(R.string.storage_remove), compact = true, enabled = !busy) { confirm = c } })
        }
    }
    if (originals.isNotEmpty()) {
        SectionTitle(stringResource(R.string.storage_components_originals), null)
        ListCard {
            originals.forEachIndexed { i, c ->
                ItemRow(componentLabel(c), c.version + " · " + stringResource(if (c.inUse) R.string.storage_original_kept else R.string.storage_original_old), c.bytes, i == originals.lastIndex,
                    pill = { Pill(stringResource(if (c.inUse) R.string.storage_tag_required else R.string.storage_tag_not_used), if (c.inUse) colors.onSurfaceVariant else AttentionAmber) },
                    action = { if (!c.inUse) SecondaryButton(stringResource(R.string.storage_remove), compact = true, enabled = !busy) { confirm = c } })
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    Note(stringResource(R.string.storage_components_note))
    confirm?.let { c ->
        ConfirmDialog(stringResource(R.string.storage_remove_title, componentLabel(c)),
            stringResource(if (c.packageFile != null) R.string.storage_component_confirm else R.string.storage_original_confirm, gb(c.bytes)),
            stringResource(R.string.storage_remove), onConfirm = { StorageState.removeComponent(ctx, c) }, onDismiss = { confirm = null })
    }
    if (confirmAll) {
        val total = gb(unused.sumOf { it.bytes })
        val lines = unused.map { "• " + componentLabel(it) + "  " + gb(it.bytes) }.joinToString("\n")
        val warning = stringResource(
            if (unused.any { it.packageFile != null }) R.string.storage_component_confirm else R.string.storage_original_confirm, total)
        ConfirmDialog(
            stringResource(R.string.storage_remove_unused, total),
            lines + "\n\n" + warning,
            stringResource(R.string.storage_remove),
            onConfirm = { StorageState.clean(ctx, setOf(CleanItem.UNUSED_COMPONENTS)) { } },
            onDismiss = { confirmAll = false },
        )
    }
}

@Composable
private fun DesktopView(report: StorageReport, sessionRunning: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val busy = sessionRunning || StorageState.busy
    var confirm by remember { mutableStateOf<com.droiddeck.launcher.storage.FlatpakUsage?>(null) }
    var confirmPrune by remember { mutableStateOf(false) }
    SubHeader(stringResource(R.string.storage_desktop), stringResource(R.string.storage_desktop_detail, gb(report.flatpak)), onBack) {
        PrimaryButton(stringResource(R.string.storage_desktop_prune), compact = true, enabled = !busy && report.flatpakRuntimes + report.flatpakCache >= ONE_MB) { confirmPrune = true }
    }
    ActionStatus()
    if (sessionRunning) { Note(stringResource(R.string.storage_session_running)); Spacer(Modifier.height(4.dp)) }
    SectionTitle(stringResource(R.string.storage_desktop_apps_title), null)
    ListCard {
        if (report.flatpakApps.isEmpty()) Text(stringResource(R.string.storage_desktop_none), fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
        report.flatpakApps.forEachIndexed { i, app ->
            ItemRow(app.name, app.id, app.bytes, i == report.flatpakApps.lastIndex,
                action = { SecondaryButton(stringResource(R.string.storage_uninstall), compact = true, enabled = !busy) { confirm = app } })
        }
    }
    SectionTitle(stringResource(R.string.storage_desktop_shared_title), null)
    ListCard {
        ItemRow(stringResource(R.string.storage_desktop_runtimes), stringResource(R.string.storage_desktop_runtimes_detail), report.flatpakRuntimes, false)
        ItemRow(stringResource(R.string.storage_desktop_cache), stringResource(R.string.storage_desktop_cache_detail), report.flatpakCache, true)
    }
    confirm?.let { app ->
        ConfirmDialog(stringResource(R.string.storage_uninstall_title, app.name), stringResource(R.string.storage_flatpak_uninstall_body, gb(app.bytes)),
            stringResource(R.string.storage_uninstall), onConfirm = { StorageState.uninstallFlatpak(ctx, app.id) }, onDismiss = { confirm = null })
    }
    if (confirmPrune) ConfirmDialog(stringResource(R.string.storage_desktop_prune), stringResource(R.string.storage_desktop_prune_body),
        stringResource(R.string.storage_desktop_prune), danger = false, onConfirm = { StorageState.pruneFlatpak(ctx) }, onDismiss = { confirmPrune = false })
}
