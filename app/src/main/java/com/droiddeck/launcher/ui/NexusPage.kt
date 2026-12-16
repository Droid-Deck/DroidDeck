package com.droiddeck.launcher.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.nexus.NexusAccount
import com.droiddeck.launcher.nexus.NexusApi
import com.droiddeck.launcher.nexus.NexusGames
import com.droiddeck.launcher.nexus.NexusInstaller
import com.droiddeck.launcher.nexus.NexusMods
import com.droiddeck.launcher.nexus.NexusPrefs
import com.droiddeck.launcher.nexus.NexusOAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat

internal const val NEXUS_TAB = "nexus"

/** A game of the user's that Nexus Mods has, and where its files are. */
internal data class NexusTarget(val game: NexusGames.Game, val target: NexusInstaller.Target, val art: Any?)

internal object NexusView {
    var game by mutableStateOf<Long?>(null)
    var query by mutableStateOf("")
    var sort by mutableStateOf(NexusMods.Sort.POPULAR)
    var installedOnly by mutableStateOf(false)
    /** The mod whose page is open, and the game it was opened for. */
    var open by mutableStateOf<Pair<NexusMods.Mod, Long>?>(null)
    val grid = LazyGridState()
    /** Set while the browser is scrolled down, when the title, search and chips give their room to the grid. */
    var tucked by mutableStateOf(false)
    /** Steam app id to its Nexus game, filled as each is looked up; a game Nexus lacks maps to null, a failed lookup stays out. */
    val games = mutableStateMapOf<Long, NexusGames.Game?>()
}

/** The user's games on Nexus Mods found so far; [done] once every installed game has been looked up. */
/** [failed] is set while some game could not be looked up, which is not the same as it having no Nexus page. */
internal data class NexusTargets(val list: List<NexusTarget>, val done: Boolean, val failed: Boolean = false)

private val NexusTileWidth = 200.dp

internal fun Library.SteamGame.nexusTarget(game: NexusGames.Game): NexusTarget? {
    val dir = gameFiles?.takeIf { it.isDirectory } ?: return null
    return NexusTarget(game, NexusInstaller.Target(gameId, name, dir, protonPrefix), art)
}

/** The user's installed games, from Steam or a store, that are on Nexus Mods, looked up in the background on first use. */
@Composable
internal fun rememberNexusTargets(games: List<Library.SteamGame>): NexusTargets {
    val context = LocalContext.current
    val local = remember(games) { games.filter { it.gameFiles?.isDirectory == true }.distinctBy { it.gameId } }
    var asked by remember(local) { mutableStateOf(false) }
    var failed by remember(local) { mutableStateOf(false) }
    LaunchedEffect(local) {
        // A lookup Nexus could not answer is asked again until it is answered.
        while (true) {
            val missed = withContext(Dispatchers.IO) {
                local.filter { it.gameId !in NexusView.games }.count { g ->
                    val found = NexusGames.find(context, g.gameId, g.name)
                    if (!found.failed) withContext(Dispatchers.Main) { NexusView.games[g.gameId] = found.game }
                    found.failed
                }
            }
            failed = missed > 0
            asked = true
            if (!failed) break
            delay(30_000)
        }
    }
    val found = local.sortedWith(compareByDescending<Library.SteamGame> { it.lastPlayed }.thenBy { it.name.lowercase() })
        .mapNotNull { g -> NexusView.games[g.gameId]?.let { g.nexusTarget(it) } }
    return NexusTargets(found, asked || local.all { g -> g.gameId in NexusView.games }, failed)
}

@Composable
internal fun NexusPage(s: FrontEndState, modifier: Modifier) {
    val context = LocalContext.current
    remember { NexusPrefs.load(context) }
    val targets = rememberNexusTargets(s.steamGames)
    val revision = NexusInstaller.revision.intValue
    val installed = remember(revision) { NexusInstaller.installed(context) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { NexusAccount.signedIn(context); NexusAccount.refresh(context) } }
    val current = targets.list.firstOrNull { it.target.key == NexusView.game } ?: targets.list.firstOrNull()
    // A link from the site's download button installs into the game it is for. It stays pending while another job runs
    // or an installer's options wait, and while games are still being looked up, and is cleared only once handled.
    val incoming = NexusInstaller.incoming
    LaunchedEffect(incoming, targets, NexusInstaller.busy, NexusInstaller.choosing) {
        val link = incoming ?: return@LaunchedEffect
        if (NexusInstaller.busy != null || NexusInstaller.choosing != null) return@LaunchedEffect
        // A file the user installed already answered the request this link comes from.
        if (withContext(Dispatchers.IO) { NexusInstaller.takeSuperseded(context, link) }) {
            if (NexusInstaller.incoming == link) NexusInstaller.incoming = null
            return@LaunchedEffect
        }
        val match = targets.list.firstOrNull { it.game.domain == link.domain }
        val target = withContext(Dispatchers.IO) { NexusInstaller.waitingFor(context, link) } ?: match?.target
        if (target == null) {
            if (!targets.done) return@LaunchedEffect
            if (targets.failed) {
                NexusPageNotes.note = context.getString(R.string.nexus_link_waiting)
                return@LaunchedEffect
            }
            val name = match?.game?.name ?: withContext(Dispatchers.IO) { NexusGames.byDomain(link.domain)?.name } ?: link.domain
            if (NexusInstaller.incoming == link) {
                NexusInstaller.incoming = null
                NexusPageNotes.note = context.getString(R.string.nexus_no_game_for, name)
            }
            return@LaunchedEffect
        }
        val accepted = NexusInstaller.install(context, target, link) {
            val game = match?.game ?: NexusGames.byDomain(link.domain)
                ?: throw IllegalStateException(context.getString(R.string.nexus_no_game_for, link.domain))
            NexusInstaller.Request(game, link.modId, link.fileId)
        }
        if (accepted && NexusInstaller.incoming == link) NexusInstaller.incoming = null
    }
    val opened = NexusView.open
    val openFor = opened?.let { (_, key) -> targets.list.firstOrNull { it.target.key == key } }
    if (opened != null && openFor != null) {
        BackHandler { NexusView.open = null }
        NexusModDetail(opened.first, openFor, installed, modifier)
        return
    }
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        AnimatedVisibility(!(NexusView.tucked && current != null), enter = expandVertically(), exit = shrinkVertically()) {
            ModeHeader(
                stringResource(R.string.rail_nexus), NexusView.query, { NexusView.query = it },
                placeholder = stringResource(R.string.nexus_search), inlineWhenStacked = true,
                lead = {
                    Text(stringResource(R.string.rail_nexus), fontSize = if (LocalNarrowPane.current) 20.sp else 24.sp, fontWeight = FontWeight.Bold,
                        color = colors.onBackground, maxLines = 1, modifier = Modifier.padding(end = 4.dp))
                },
            ) { DisplayButton() }
        }
        when {
            // Until a first match comes in, the page waits rather than saying none of the games are on Nexus.
            current == null && !targets.done -> {
                Note(stringResource(R.string.nexus_finding_games))
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp).height(3.dp))
            }
            current == null -> Column(Modifier.verticalScroll(rememberScrollState())) {
                NexusStatus(-1)
                Box(Modifier.padding(top = 8.dp)) { Note(stringResource(R.string.nexus_no_games)) }
                NexusAccountGroup()
            }
            else -> NexusBrowser(targets.list, current, installed)
        }
    }
}

/** Messages that outlive a page visit, such as a site link for a game that is not installed. */
internal object NexusPageNotes {
    var note by mutableStateOf<String?>(null)
}

@Composable
private fun NexusBrowser(targets: List<NexusTarget>, current: NexusTarget, installed: List<NexusInstaller.Installed>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val adult = NexusPrefs.showAdult.value
    val mods = remember(current.game.domain, NexusView.query, NexusView.sort, adult) { mutableStateListOf<NexusMods.Mod>() }
    var total by remember(current.game.domain, NexusView.query, NexusView.sort, adult) { mutableStateOf(-1) }
    var failed by remember(current.game.domain, NexusView.query, NexusView.sort, adult) { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    fun load() {
        if (loading) return
        loading = true
        scope.launch {
            try {
                val page = withContext(Dispatchers.IO) { NexusMods.search(current.game, NexusView.query, NexusView.sort, offset = mods.size, adult = adult) }
                mods.addAll(page.mods.filter { m -> mods.none { it.modId == m.modId } })
                total = page.total
                failed = null
            } catch (e: Exception) {
                failed = e.message ?: e.javaClass.simpleName
            } finally {
                loading = false
            }
        }
    }
    LaunchedEffect(current.game.domain, NexusView.query, NexusView.sort, adult) {
        // Typing settles before the search goes out.
        if (NexusView.query.isNotBlank()) delay(400)
        loading = false
        load()
    }
    val mine = installed.filter { it.key == current.target.key }
    // Scrolling down gives the header's room to the grid, and any scroll back up, or reaching the top, brings it back.
    DisposableEffect(Unit) { onDispose { NexusView.tucked = false } }
    LaunchedEffect(Unit) {
        var last = NexusView.grid.firstVisibleItemIndex to NexusView.grid.firstVisibleItemScrollOffset
        snapshotFlow { NexusView.grid.firstVisibleItemIndex to NexusView.grid.firstVisibleItemScrollOffset }.collect { now ->
            val down = now.first > last.first || (now.first == last.first && now.second > last.second + 12)
            val up = now.first < last.first || (now.first == last.first && now.second < last.second)
            if (now.first == 0 && now.second == 0) NexusView.tucked = false
            else if (down) NexusView.tucked = true
            else if (up) NexusView.tucked = false
            if (down || up) last = now
        }
    }
    AnimatedVisibility(!NexusView.tucked, enter = expandVertically(), exit = shrinkVertically()) {
        Column {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in targets) TabChip(t.target.name, t.target.key == current.target.key, Modifier.testTag("nexus-game-${t.target.key}")) {
                    NexusView.game = t.target.key
                    NexusPageNotes.note = null
                    NexusView.installedOnly = false
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (sort in NexusMods.Sort.entries) TabChip(sortLabel(sort), !NexusView.installedOnly && NexusView.sort == sort,
                    Modifier.testTag("nexus-sort-${sort.name.lowercase()}")) {
                    NexusView.sort = sort
                    NexusView.installedOnly = false
                }
                TabChip("${stringResource(R.string.nexus_section_installed)} · ${mine.size}", NexusView.installedOnly, Modifier.testTag("nexus-installed")) {
                    NexusView.installedOnly = true
                }
            }
        }
    }
    // An installer's options can be long, so they scroll with the grid instead of squeezing it. Options waiting for another
    // game show here too, since nothing else can start until they are installed or cancelled.
    val picking = NexusInstaller.choosing != null && NexusInstaller.busy == null
    if (!picking) NexusStatus(current.target.key)
    val level = LibraryDisplay.level
    LazyVerticalGrid(
        columns = remember(level) { LevelCells(NexusTileWidth, level) }, state = NexusView.grid,
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp), modifier = Modifier.fillMaxSize().testTag("nexus-list"),
    ) {
        if (picking) item(key = "choices", span = { GridItemSpan(maxLineSpan) }) { NexusStatus(current.target.key) }
        if (NexusView.installedOnly) {
            if (mine.isEmpty()) item(key = "none", span = { GridItemSpan(maxLineSpan) }) { Note(stringResource(R.string.nexus_none_installed)) }
            else item(key = "installed", span = { GridItemSpan(maxLineSpan) }) { NexusInstalledGroup(mine, current) }
        } else {
            failed?.let { item(key = "failed", span = { GridItemSpan(maxLineSpan) }) { Note(stringResource(R.string.nexus_offline, it)) } }
            if (total == 0) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) { Note(stringResource(R.string.nexus_no_mods)) }
            items(mods, key = { it.modId }) { mod ->
                NexusTile(mod, installed = mine.any { it.modId == mod.modId }, first = mod === mods.first()) { NexusView.open = mod to current.target.key }
            }
            if (loading) item(key = "loading", span = { GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp)) }
            else if (total > mods.size) item(key = "more", span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    SecondaryButton(stringResource(R.string.nexus_more), modifier = Modifier.testTag("nexus-more")) { load() }
                }
            }
        }
        item(key = "account", span = { GridItemSpan(maxLineSpan) }) { NexusAccountGroup(browsing = true) }
    }
}

@Composable
private fun sortLabel(sort: NexusMods.Sort) = stringResource(when (sort) {
    NexusMods.Sort.POPULAR -> R.string.nexus_sort_popular
    NexusMods.Sort.DOWNLOADS -> R.string.nexus_sort_downloads
    NexusMods.Sort.UPDATED -> R.string.nexus_sort_updated
    NexusMods.Sort.NEW -> R.string.nexus_sort_new
})

/** What the installer is doing, or what it last did for [game]. */
@Composable
internal fun NexusStatus(game: Long) {
    val busy = NexusInstaller.busy
    NexusInstaller.choosing?.takeIf { busy == null }?.let { choice ->
        Column(Modifier.fillMaxWidth().padding(top = 4.dp).testTag("nexus-status")) {
            NexusInstaller.note?.let { Note(it) }
            if (choice.target.key != game) Note(stringResource(R.string.nexus_installs_in, choice.target.name))
            key(choice) { NexusFomodChoices(choice) }
        }
        return
    }
    val text = busy ?: NexusInstaller.note?.takeIf { NexusInstaller.noteFor == game } ?: NexusPageNotes.note ?: return
    Column(Modifier.fillMaxWidth().padding(top = 4.dp).testTag("nexus-status")) {
        // A finished job's note stays until the user is done with it.
        if (busy == null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.weight(1f)) { Note(text) }
            Box(Modifier.testTag("nexus-status-dismiss")) {
                SmallIconButton(Icons.Filled.Close, stringResource(R.string.common_close), MaterialTheme.colorScheme.onSurfaceVariant) {
                    NexusInstaller.dismissNote()
                    NexusPageNotes.note = null
                }
            }
        } else Note(text)
        if (busy != null) {
            val p = NexusInstaller.progress
            if (p >= 0f) LinearProgressIndicator({ p }, Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp))
            else LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp))
            if (NexusInstaller.cancellable) Box(Modifier.fillMaxWidth().padding(top = 6.dp), contentAlignment = Alignment.CenterEnd) {
                SecondaryButton(stringResource(R.string.common_cancel), compact = true, modifier = Modifier.testTag("nexus-cancel")) { NexusInstaller.cancel() }
            }
        }
    }
}

private fun count(n: Int): String = NumberFormat.getIntegerInstance().format(n)

@Composable
private fun NexusTile(mod: NexusMods.Mod, installed: Boolean, first: Boolean, onOpen: () -> Unit) {
    val pal = LocalPalette.current
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    Column(
        Modifier.fillMaxWidth().testTag("nexus-mod-${mod.modId}").paneItem("nexus:${mod.modId}").then(if (first) Modifier.paneEntry() else Modifier)
            .clip(RoundedCornerShape(10.dp)).glideBorder(hot, RoundedCornerShape(10.dp), pal.signal, pal.line)
            .hoverable(src).clickable(role = Role.Button, interactionSource = src, indication = LocalIndication.current, onClick = onOpen)
            .controllerConfirm(onClick = onOpen),
    ) {
        ArtCard(
            mod.name, wide = mod.thumbnail, tall = null, download = null, hot = hot, capsule = false, chip = null, showDetail = true,
            badge = if (!installed) null else ({
                Box(Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.7f))) {
                    StateChip(headingUppercase(stringResource(R.string.nexus_section_installed)), ChipTone.OK, small = true)
                }
            }),
        ) {
            // Mod pictures carry no title, so the name shows even when the library hides titles on art.
            if (!LibraryDisplay.title && !hot) Text(mod.name, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text("${mod.author} · ♥ ${count(mod.endorsements)}", fontSize = 10.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun NexusInstalledGroup(mine: List<NexusInstaller.Installed>, current: NexusTarget) {
    val context = LocalContext.current
    SettingsGroup(stringResource(R.string.nexus_section_installed), detail = current.target.name) {
        for (m in mine.sortedByDescending { it.at }) {
            val hint = listOf(m.fileName, m.version).filter { it.isNotEmpty() }.distinct().joinToString(" · ") +
                (if (!m.complete) "\n" + stringResource(R.string.nexus_incomplete) else "") +
                (if (m.missing.isNotEmpty()) "\n" + stringResource(R.string.nexus_missing_masters, m.missing.joinToString(", ")) else "")
            SettingsRow(m.modName, hint) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(stringResource(R.string.nexus_open), compact = true) {
                        NexusView.open = NexusMods.Mod(m.gameId, m.modId, m.modName, "", "", m.version, 0, 0, null, null) to current.target.key
                    }
                    SecondaryButton(stringResource(R.string.nexus_remove), enabled = NexusInstaller.busy == null, compact = true,
                        modifier = Modifier.testTag("nexus-remove-${m.modId}-${m.fileId}")) { NexusInstaller.remove(context, m, current.target.dir) }
                }
            }
        }
    }
}

@Composable
internal fun NexusAccountGroup(browsing: Boolean = false) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val user = NexusAccount.user.value
    var note by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val signing = NexusOAuth.status.value
    val waiting = signing is NexusOAuth.Status.Waiting
    Column {
        SettingsGroup(stringResource(R.string.nexus_account), tag = "nexus-account") {
            if (user == null) {
                val pasteKey = paste@{
                    val key = clipboard.getText()?.text?.trim().orEmpty()
                    if (key.isEmpty() || key.any(Char::isWhitespace)) {
                        note = context.getString(R.string.nexus_clipboard_empty)
                        return@paste
                    }
                    checking = true
                    NexusOAuth.cancel(context)
                    scope.launch {
                        note = try {
                            withContext(Dispatchers.IO) { NexusAccount.signIn(context, key) }
                            null
                        } catch (e: NexusApi.HttpError) {
                            context.getString(if (e.code == 401) R.string.nexus_key_rejected else R.string.nexus_offline, e.message)
                        } catch (e: Exception) {
                            context.getString(R.string.nexus_offline, e.message ?: e.javaClass.simpleName)
                        } finally {
                            checking = false
                        }
                    }
                }
                val browser = NexusOAuth.available
                SettingsRow(stringResource(R.string.nexus_signed_out), stringResource(if (browser) R.string.nexus_account_browser else R.string.nexus_account_none)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (browser) {
                            if (waiting) {
                                SecondaryButton(stringResource(R.string.common_cancel), compact = true, modifier = Modifier.testTag("nexus-sign-in-cancel")) {
                                    NexusOAuth.cancel(context)
                                }
                            } else {
                                PrimaryButton(stringResource(R.string.nexus_sign_in), enabled = !checking, compact = true, modifier = Modifier.testTag("nexus-sign-in")) {
                                    note = null
                                    try {
                                        val page = android.net.Uri.parse(NexusOAuth.start(context))
                                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, page)
                                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                                    } catch (e: Exception) {
                                        NexusOAuth.cancel(context)
                                        note = context.getString(R.string.nexus_sign_in_failed, e.message ?: e.javaClass.simpleName)
                                    }
                                }
                            }
                            SecondaryButton(stringResource(R.string.nexus_paste_key), enabled = !checking, compact = true, modifier = Modifier.testTag("nexus-paste-key")) {
                                pasteKey()
                            }
                        } else {
                            SecondaryButton(stringResource(R.string.nexus_get_key), compact = true, modifier = Modifier.testTag("nexus-get-key")) {
                                openUrl(context, NexusAccount.KEY_PAGE)
                            }
                            PrimaryButton(stringResource(R.string.nexus_paste_key), enabled = !checking, compact = true, modifier = Modifier.testTag("nexus-paste-key")) {
                                pasteKey()
                            }
                        }
                    }
                }
            } else {
                SettingsRow(user.name, stringResource(if (user.premium) R.string.nexus_premium else R.string.nexus_free)) {
                    SecondaryButton(stringResource(R.string.nexus_sign_out), compact = true, modifier = Modifier.testTag("nexus-sign-out")) {
                        scope.launch { withContext(Dispatchers.IO) { NexusAccount.signOut(context) } }
                    }
                }
            }
            if (browsing) {
                val label = stringResource(R.string.nexus_show_adult)
                SettingsRow(label, stringResource(R.string.nexus_show_adult_hint)) {
                    ToggleSwitch(NexusPrefs.showAdult.value, label = label, modifier = Modifier.testTag("nexus-show-adult")) {
                        NexusPrefs.setShowAdult(context, it)
                    }
                }
            }
        }
        val shown = note ?: when (signing) {
            is NexusOAuth.Status.Waiting -> if (user == null) stringResource(R.string.nexus_sign_in_waiting) else null
            is NexusOAuth.Status.Failed -> stringResource(R.string.nexus_sign_in_failed, signing.message)
            NexusOAuth.Status.Idle -> null
        }
        shown?.let { Box(Modifier.padding(top = 8.dp)) { Note(it) } }
    }
}

@Composable
private fun NexusModDetail(summary: NexusMods.Mod, current: NexusTarget, installed: List<NexusInstaller.Installed>, modifier: Modifier) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var detail by remember(summary.modId) { mutableStateOf<NexusMods.Detail?>(null) }
    var failed by remember(summary.modId) { mutableStateOf<String?>(null) }
    var olderShown by remember(summary.modId) { mutableStateOf(false) }
    var fullText by remember(summary.modId) { mutableStateOf(false) }
    LaunchedEffect(summary.modId) {
        try {
            detail = withContext(Dispatchers.IO) { NexusMods.detail(current.game.id, summary.modId) }
        } catch (e: Exception) {
            failed = e.message ?: e.javaClass.simpleName
        }
    }
    val mod = detail?.mod ?: summary
    // A mod installed from the site can be adult while browsing hides adult mods; its pictures and text stay hidden too.
    val veiled = mod.adult && !NexusPrefs.showAdult.value
    val mine = installed.filter { it.key == current.target.key && it.modId == mod.modId }
    val busy = NexusInstaller.busy != null
    val site = "${NexusApi.SITE}/${current.game.domain}/mods/${mod.modId}"
    BoxWithConstraints(modifier) {
        val stacked = maxWidth < 640.dp
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("nexus-detail-${mod.modId}")) {
            Box(Modifier.testTag("nexus-back")) { BackLink(stringResource(R.string.rail_nexus)) { NexusView.open = null } }
            Row(horizontalArrangement = Arrangement.spacedBy(if (stacked) 14.dp else 22.dp), modifier = Modifier.padding(top = 8.dp)) {
                Box(Modifier.width(if (stacked) 150.dp else 300.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)).background(artBrush(hueOf(mod.name)))) {
                    (mod.picture ?: mod.thumbnail)?.takeUnless { veiled }?.let { AsyncImage(model = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(mod.name, fontSize = if (stacked) 22.sp else 26.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                    Text(listOf(mod.author, mod.version).filter { it.isNotEmpty() }.joinToString(" · "), fontSize = 14.sp, color = colors.onSurfaceVariant)
                    if (mod.summary.isNotBlank() && !veiled) Text(mod.summary, fontSize = 14.sp, lineHeight = 20.sp, color = colors.onBackground)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (mod.endorsements > 0) Chip(stringResource(R.string.nexus_endorsements, count(mod.endorsements)), ok = false)
                        if (mod.downloads > 0) Chip(stringResource(R.string.nexus_downloads_count, count(mod.downloads)), ok = false)
                        if (mine.isNotEmpty()) Chip(stringResource(R.string.nexus_section_installed), ok = true)
                    }
                }
            }
            NexusStatus(current.target.key)
            if (NexusAccount.user.value == null) NexusAccountGroup()
            failed?.let { Box(Modifier.padding(top = 8.dp)) { Note(stringResource(R.string.nexus_offline, it)) } }
            val files = detail?.files
            if (files == null && failed == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp).height(3.dp))
            if (files != null) {
                val (now, older) = files.partition { it.current }
                SettingsGroup(stringResource(R.string.nexus_section_files), detail = stringResource(R.string.nexus_installs_in, current.target.name)) {
                    for (f in now + if (olderShown) older else emptyList()) {
                        val have = mine.firstOrNull { it.fileId == f.fileId }
                        val size = android.text.format.Formatter.formatShortFileSize(context, f.size)
                        val hint = listOf(f.version, fileCategory(f.category), size).filter { it.isNotEmpty() }.joinToString(" · ") +
                            if (f.description.isNotBlank() && !veiled) "\n" + f.description.lineSequence().first().take(160) else ""
                        SettingsRow(f.name, hint, hintLines = 3) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (have != null) SecondaryButton(stringResource(R.string.nexus_remove), enabled = !busy, compact = true,
                                    modifier = Modifier.testTag("nexus-remove-${f.fileId}")) { NexusInstaller.remove(context, have, current.target.dir) }
                                else PrimaryButton(stringResource(R.string.nexus_install), enabled = !busy && NexusAccount.user.value != null, compact = true,
                                    modifier = Modifier.testTag("nexus-install-${f.fileId}")) {
                                    NexusInstaller.install(context, current.target) { NexusInstaller.Request(current.game, mod.modId, f.fileId) }
                                }
                            }
                        }
                    }
                    if (older.isNotEmpty()) SettingsRow(stringResource(R.string.nexus_older_files, older.size), null) {
                        SecondaryButton(stringResource(if (olderShown) R.string.nexus_hide else R.string.nexus_show), compact = true,
                            modifier = Modifier.testTag("nexus-older")) { olderShown = !olderShown }
                    }
                }
            }
            SettingsGroup(stringResource(R.string.nexus_section_about)) {
                SettingsRow(stringResource(R.string.nexus_open_site), site.removePrefix("https://")) {
                    SecondaryButton(stringResource(R.string.nexus_open), compact = true, modifier = Modifier.testTag("nexus-site")) { openUrl(context, site) }
                }
                val text = detail?.description.orEmpty().takeUnless { veiled }.orEmpty()
                if (text.isNotBlank()) {
                    Text(if (fullText || text.length <= 1200) text else text.take(1200).substringBeforeLast(' ') + " …", fontSize = 13.sp, lineHeight = 19.sp,
                        color = colors.onBackground, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp))
                    if (text.length > 1200) SettingsRow(stringResource(R.string.nexus_description), null) {
                        SecondaryButton(stringResource(if (fullText) R.string.nexus_hide else R.string.nexus_show), compact = true) { fullText = !fullText }
                    }
                }
            }
        }
    }
}

@Composable
private fun fileCategory(category: String): String = when (category) {
    "MAIN" -> stringResource(R.string.nexus_file_main)
    "UPDATE" -> stringResource(R.string.nexus_file_update)
    "OPTIONAL" -> stringResource(R.string.nexus_file_optional)
    "MISCELLANEOUS" -> stringResource(R.string.nexus_file_misc)
    "OLD_VERSION", "ARCHIVED" -> stringResource(R.string.nexus_file_old)
    else -> ""
}
