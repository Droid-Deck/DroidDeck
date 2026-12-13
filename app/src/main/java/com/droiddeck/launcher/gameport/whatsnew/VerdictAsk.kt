package com.droiddeck.launcher.gameport.whatsnew

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): app/app/gameport/whatsnew/VerdictAsk.kt

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.gameport.di.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.droiddeck.launcher.R
import com.droiddeck.launcher.gameport.core.designsystem.BackdropDialog
import com.droiddeck.launcher.gameport.core.designsystem.CompatGlyph
import com.droiddeck.launcher.gameport.core.designsystem.GameImage
import com.droiddeck.launcher.gameport.core.designsystem.Glyph
import com.droiddeck.launcher.gameport.core.designsystem.GlassButton
import com.droiddeck.launcher.gameport.core.designsystem.KindBlue
import com.droiddeck.launcher.gameport.core.designsystem.dialogMaxHeight
import com.droiddeck.launcher.gameport.core.model.AuthState
import com.droiddeck.launcher.gameport.core.model.Verdict
import com.droiddeck.launcher.gameport.core.settings.GameVerdicts
import com.droiddeck.launcher.gameport.core.model.Symptom
import com.droiddeck.launcher.gameport.core.designsystem.SymptomPicker
import com.droiddeck.launcher.gameport.core.sync.ProblemReporter
import com.droiddeck.launcher.gameport.core.sync.ReportDescription
import com.droiddeck.launcher.gameport.core.sync.ReportSender
import com.droiddeck.launcher.gameport.core.sync.ReportStatus
import com.droiddeck.launcher.gameport.core.sync.state
import com.droiddeck.launcher.gameport.core.steam.SteamAuthRepository
import com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository
import com.droiddeck.launcher.gameport.di.HiltViewModel
import com.droiddeck.launcher.gameport.di.ApplicationContext
import java.time.LocalDate
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The game the player is asked about, and whether the answer will be sent to the project. */
data class VerdictQuestion(val appId: Int, val name: String, val shared: Boolean, val cover: com.droiddeck.launcher.gameport.core.model.Art, val incompatible: Boolean = false)

/** Why a negative answer is not counted: GamePort is not up to date ([UPDATE_APP], the game is then patched again after the update), the game is being patched again ([PATCHING]), or it is behind and could not be patched now ([PATCH_LATER]: it is running, or something else is going on). */
enum class StaleKind { UPDATE_APP, PATCHING, PATCH_LATER }

data class StaleNotice(val appId: Int, val name: String, val kind: StaleKind, val failed: Boolean = false)

/** Where the notice sends the player: the page of a game (its patch is shown there), or the page of the updates of GamePort. Set by the app that holds the navigation. */
class VerdictNavigation(val openGame: (Int) -> Unit, val openUpdates: () -> Unit)

val LocalVerdictNavigation = androidx.compose.runtime.staticCompositionLocalOf<VerdictNavigation?> { null }

/** A run shorter than this says little in its files: the report asks what was seen. */
private const val SHORT_RUN_SECONDS = 60L

/**
 * The window that follows the answer "it did not work": what became of the technical report, and the two ways to take it. [status] is null while the
 * report is being made. [busy] is true while the player's own request is being dealt with.
 */
data class ReportFollowUp(
    val appId: Int,
    val status: ReportStatus?,
    val busy: Boolean = false,
    val savedName: String? = null,
    val saveFailed: Boolean = false,
    val offlineOnly: Boolean = false,
    /** The game works but its controls do not: the report goes by itself, with its libraries, and the window only says it is being sent. */
    val automatic: Boolean = false,
    val describedAndSent: Boolean = false,
    /** The run that just ended lasted under a minute: what the player saw says more than the files then. */
    val shortRun: Boolean = false,
    /** The report is made and kept on the device, not sent yet: it goes with the answer when the player is done. */
    val ready: Boolean = false,
    /** The report and the answer have gone (or are kept for the next start): closing the window sends nothing more. */
    val delivered: Boolean = false,
    /** The box that adds the game's libraries to the report is ticked. */
    val withLibraries: Boolean = false,
)

/**
 * Asks, once a game has closed, whether it worked. The game waits in [GameVerdicts] (see `VerdictAsker`) until GamePort is on screen and the
 * other windows are closed. Only a game of the library can be asked about, so its name can be shown.
 */
@HiltViewModel
class VerdictAskViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    auth: SteamAuthRepository,
    private val library: SteamLibraryRepository,
    private val verdicts: GameVerdicts,
    private val reports: ReportSender,
    private val reporter: ProblemReporter,
    private val expansionVerifier: com.droiddeck.launcher.gameport.core.sync.ExpansionVerifier,
    private val incompatibleGames: com.droiddeck.launcher.gameport.core.settings.IncompatibleGames,
    private val installer: com.droiddeck.launcher.gameport.core.install.GameInstallRepository,
    private val updater: com.droiddeck.launcher.gameport.core.install.AppUpdater,
    device: com.droiddeck.launcher.gameport.core.device.DeviceProfile,
) : ViewModel() {
    /** "The game works, but not the controls" only makes sense where there are controllers to map (a device with VR). */
    val offersNoControls: Boolean = device.isHeadset

    private val version: String get() = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    private val today: String get() = LocalDate.now().toString()

    val question: StateFlow<VerdictQuestion?> = combine(auth.authState, library.observeLibrary(), verdicts.book, verdicts.share) { authState, loaded, book, share ->
        if (authState !is AuthState.SignedIn) null
        else loaded.games.filter { it.appId in book.pending }.minByOrNull { it.name.lowercase() }?.let { VerdictQuestion(it.appId, it.name, share, it.capsuleArt, incompatible = incompatibleGames.list.game(it.appId) != null) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _followUp = MutableStateFlow<ReportFollowUp?>(null)
    val followUp: StateFlow<ReportFollowUp?> = _followUp.asStateFlow()

    /** The Discord name kept from an earlier answer: it fills the field of the window, and goes with the answers to talk about them on the Discord. */
    val discordName: StateFlow<String> = verdicts.discordName

    fun onDiscordName(typed: String) = verdicts.setDiscordName(typed)

    /** The libraries that would go with the report of this game (null when it is not installed). */
    suspend fun librariesPlan(appId: Int) = gameOf(appId)?.let { reports.librariesPlan(it) }

    /** The box that adds the game's libraries to the report was ticked or cleared. */
    fun onLibraries(on: Boolean) = _followUp.update { it?.copy(withLibraries = on) }

    /** Whether the libraries go: the box is ticked and a Discord name is there, which the project needs to talk about them. */
    private fun librariesGo(current: ReportFollowUp) = current.withLibraries && com.droiddeck.launcher.gameport.core.model.DiscordName.clean(verdicts.discordName.value).isNotEmpty()

    /**
     * What stands in the way of a negative answer meaning something: GamePort itself is behind (a newer version fixes much of what goes wrong), or the game was patched by an older one.
     * The answer is then not counted and no report goes: the player is told, and the question comes back at the end of the next run.
     */
    private val _stale = MutableStateFlow<StaleNotice?>(null)
    val stale: StateFlow<StaleNotice?> = _stale.asStateFlow()

    /** Games patched again on purpose after a negative answer in this session: a patch that did not take must not keep their answers from ever counting. */
    private val patchedOnPurpose = mutableSetOf<Int>()

    fun onStaleClosed() { _stale.value = null }

    /** The button of the notice of a game that could not be patched at once: patches it now. True when the patch started; false keeps the notice, which then says it did not. */
    fun onPatchNow(appId: Int): Boolean {
        val started = installer.repatchStarted(appId)
        if (started) {
            patchedOnPurpose += appId
            _stale.value = null
        } else {
            _stale.update { it?.copy(failed = true) }
        }
        return started
    }

    fun onUpdateApp() {
        updater.update()
        _stale.value = null
    }

    /** [noControls]: the game worked but its controls did not (the verdict is "it worked", and the answer carries that one code). */
    fun onAnswer(verdict: Verdict, noControls: Boolean = false) {
        val asked = question.value ?: return
        val noControlsAnswer = noControls && verdict == Verdict.WORKS
        if (verdict != Verdict.WORKS || noControlsAnswer) {
            // A second press while the first is being looked at does nothing.
            if (checkingStale) return
            checkingStale = true
            viewModelScope.launch {
                try {
                    val notice = staleNotice(asked.appId, asked.name)
                    if (notice != null) {
                        // Nothing is counted nor sent: the game is tried again once GamePort is up to date and the game patched.
                        verdicts.update { it.setAside(asked.appId) }
                        _stale.value = notice
                    } else {
                        answer(asked, verdict, noControlsAnswer)
                    }
                } finally {
                    checkingStale = false
                }
            }
            return
        }
        answer(asked, verdict, noControlsAnswer)
    }

    @Volatile private var checkingStale = false

    /**
     * The notice to give instead of counting a negative answer, or null when it can be counted. GamePort behind comes first (the patch of a newer one is the one to have), and only where it can
     * update itself (a development build cannot, so it never holds an answer back for that). A game behind is patched again at once when that can start; otherwise the notice says it is to be done.
     */
    private suspend fun staleNotice(appId: Int, name: String): StaleNotice? {
        val state = updater.state.value
        val newer = when (state) {
            is com.droiddeck.launcher.gameport.core.model.AppUpdateState.Available, is com.droiddeck.launcher.gameport.core.model.AppUpdateState.Downloading, is com.droiddeck.launcher.gameport.core.model.AppUpdateState.Installing -> true
            is com.droiddeck.launcher.gameport.core.model.AppUpdateState.Failed -> state.release != null
            else -> false
        }
        if (newer && updater.canUpdateInPlace) return StaleNotice(appId, name, StaleKind.UPDATE_APP)
        val behind = try {
            installer.observePatchOutdated(appId).first()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        // A game already patched again on purpose and still behind: the patch did not take, its answer counts.
        if (!behind || appId in patchedOnPurpose) return null
        // A game that is being played again is not touched.
        if (appId in verdicts.book.value.openRuns) return StaleNotice(appId, name, StaleKind.PATCH_LATER)
        return if (installer.repatchStarted(appId)) {
            patchedOnPurpose += appId
            StaleNotice(appId, name, StaleKind.PATCHING)
        } else StaleNotice(appId, name, StaleKind.PATCH_LATER)
    }

    private fun answer(asked: VerdictQuestion, verdict: Verdict, noControlsAnswer: Boolean) {
        // A game that did not work, whose online part does not, or whose controls do not, leaves something to look at in the report: the report goes first, and the answer waits to say what became of it.
        val withReport = verdict == Verdict.FAILS || verdict == Verdict.OFFLINE_ONLY || noControlsAnswer
        // How steadily the run went and what it measured, read when the player answers (counted by the hook of GamePort in the game, see `Steadiness`): sent only when they share, and nothing in it says who played.
        val steady = if (asked.shared) reporter.lastRunSteadiness(asked.appId) else null
        verdicts.answer(asked.appId, verdict, version, today, holdForReport = withReport, steadiness = steady, noControls = noControlsAnswer)
        if (noControlsAnswer) sendControlsReport(asked.appId)
        else if (withReport) prepareReport(asked.appId, offlineOnly = verdict == Verdict.OFFLINE_ONLY)
    }

    /**
     * "Works, but not the controls": nothing to fill in. The report is made and sent at once with the game's libraries (the Discord name kept in the settings goes with them; without one,
     * or when they cannot go, the plain report goes), and the answer leaves with what became of it. The window only says the report is being sent, then closes by itself.
     */
    private fun sendControlsReport(appId: Int) {
        _followUp.value = ReportFollowUp(appId, status = null, automatic = true)
        viewModelScope.launch {
            val symptoms = setOf(Symptom.NO_CONTROLS)
            // Whatever goes wrong while the report is made or sent, the answer is let go and the window ends: it never stays on "sending".
            val status = if (!verdicts.share.value) ReportStatus.OFF
            else runCatching { gameOf(appId)?.let { reports.sendByHand(it, symptoms = symptoms, withLibraries = true) } }.getOrNull() ?: ReportStatus.UNAVAILABLE
            verdicts.reportStated(appId, status.state())
            _followUp.update { it?.copy(status = status, delivered = true) }
        }
    }

    /**
     * "It did not work", or "works offline only": the report is made from the run that just ended and kept on the device. Nothing goes yet: the answer is held, and the player says what
     * went wrong in the window that opens. The answer and the report leave together, once, when the player sends the report or closes the window ([onSendReport], [onCloseReport]),
     * with what was ticked and written. When no report can be made, the answer is let go at once, saying so.
     */
    private fun prepareReport(appId: Int, offlineOnly: Boolean) {
        _followUp.value = ReportFollowUp(appId, status = null, offlineOnly = offlineOnly, shortRun = reporter.lastRunSeconds(appId)?.let { it < SHORT_RUN_SECONDS } == true)
        // A game that does not work may have lost its large files since it was last looked at: it is looked at again, and a card says so on its page.
        viewModelScope.launch { expansionVerifier.recheck(appId) }
        viewModelScope.launch {
            val kept = gameOf(appId)?.let { reports.prepareAfterFailure(it, trigger = if (offlineOnly) "vote:offline-only" else "vote:fails") } ?: false
            if (kept) {
                _followUp.update { it?.copy(ready = true) }
            } else {
                verdicts.reportStated(appId, ReportStatus.UNAVAILABLE.state())
                _followUp.update { it?.copy(status = ReportStatus.UNAVAILABLE, delivered = true) }
            }
        }
    }

    private suspend fun gameOf(appId: Int) = library.observeLibrary().first().games.firstOrNull { it.appId == appId }

    /**
     * The player sends the report. With a description, the report is made again with it and replaces the one that went first (the relay keeps one
     * report for a player and a game); without one, the report that was made goes.
     */
    fun onSendReport(description: String, symptoms: Set<Symptom>) {
        val current = _followUp.value?.takeIf { !it.busy } ?: return
        _followUp.value = current.copy(busy = true)
        // What went wrong goes with the answer itself, so that it can be counted (the report keeps the detail).
        verdicts.setIssues(current.appId, symptoms)
        val libraries = librariesGo(current)
        val detailed = ReportDescription.of(description) != null || symptoms.isNotEmpty() || libraries
        viewModelScope.launch {
            val status = if (!detailed) reports.sendNow(current.appId)
            else gameOf(current.appId)?.let { reports.sendByHand(it, description = description, symptoms = symptoms, withLibraries = libraries) } ?: ReportStatus.UNAVAILABLE
            // The answer, held until now, leaves with what became of the report: one answer, once.
            verdicts.reportStated(current.appId, status.state())
            _followUp.update { it?.copy(status = status, busy = false, delivered = true, describedAndSent = it.describedAndSent || (detailed && (status == ReportStatus.SENT || status == ReportStatus.WAITING))) }
        }
    }

    fun onDownloadReport(description: String, symptoms: Set<Symptom>) {
        val current = _followUp.value?.takeIf { !it.busy } ?: return
        _followUp.value = current.copy(busy = true, saveFailed = false)
        verdicts.setIssues(current.appId, symptoms)
        viewModelScope.launch {
            val saved = gameOf(current.appId)?.let { reporter.save(it, description = description, symptoms = symptoms) }
            _followUp.update { it?.copy(busy = false, savedName = saved?.fileName, saveFailed = saved == null) }
        }
    }

    /**
     * Closing the window is how the player is done: when the report and the answer have not gone yet, they go now, once, with what was ticked and written (the report is made again
     * with it). When the player lets nothing go (sending is off in Settings), the report stays on the device and the answer is let go without it.
     */
    fun onCloseReport(description: String, symptoms: Set<Symptom>) {
        val current = _followUp.value
        _followUp.value = null
        if (current == null || current.delivered) return
        verdicts.setIssues(current.appId, symptoms)
        val libraries = librariesGo(current)
        val written = ReportDescription.of(description) != null || symptoms.isNotEmpty() || libraries
        viewModelScope.launch {
            val status = when {
                !verdicts.share.value -> ReportStatus.OFF
                written -> gameOf(current.appId)?.let { reports.sendByHand(it, description = description, symptoms = symptoms, withLibraries = libraries) } ?: ReportStatus.UNAVAILABLE
                current.ready -> reports.sendNow(current.appId)
                else -> ReportStatus.UNAVAILABLE
            }
            verdicts.reportStated(current.appId, status.state())
        }
    }

    fun onLater() {
        val asked = question.value ?: return
        verdicts.update { it.dismissed(asked.appId, version, today) }
    }
}

/** The question "did it work?", as a window: it is closed by one of its three buttons, never by a press outside or by Back. */
@Composable
fun VerdictAskHost(viewModel: VerdictAskViewModel = hiltViewModel()) {
    val asked by viewModel.question.collectAsStateWithLifecycle()
    val followUp by viewModel.followUp.collectAsStateWithLifecycle()
    val discordName by viewModel.discordName.collectAsStateWithLifecycle()
    val plan by androidx.compose.runtime.produceState<com.droiddeck.launcher.gameport.core.model.LibraryChoice.Pick?>(null, followUp?.appId) { value = followUp?.appId?.let { viewModel.librariesPlan(it) } }
    followUp?.let { ReportFollowUpDialog(it, discordName, viewModel::onDiscordName, plan, viewModel::onLibraries, viewModel::onDownloadReport, viewModel::onSendReport, viewModel::onCloseReport) }
    // The question waits behind the window that follows an answer: only one of the two is on screen.
    val stale by viewModel.stale.collectAsStateWithLifecycle()
    val navigation = LocalVerdictNavigation.current
    stale?.let {
        StaleNoticeDialog(
            it,
            onUpdate = { viewModel.onUpdateApp(); navigation?.openUpdates?.invoke() },
            onPatch = { id -> if (viewModel.onPatchNow(id)) navigation?.openGame?.invoke(id) },
            onProgress = { id -> viewModel.onStaleClosed(); navigation?.openGame?.invoke(id) },
            onClose = viewModel::onStaleClosed,
        )
    }
    if (followUp != null || stale != null) return
    val question = asked ?: return
    if (question.incompatible) {
        IncompatibleAskDialog(question, onWorked = { viewModel.onAnswer(Verdict.WORKS) }, onClose = viewModel::onLater)
        return
    }
    BackdropDialog(
        onDismissRequest = {},
        maxHeight = dialogMaxHeight(),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.Info, contentDescription = null, tint = KindBlue, modifier = Modifier.size(24.dp))
                Text(stringResource(R.string.gp_verdict_title, question.name))
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    GameImage(
                        art = question.cover,
                        contentDescription = null,
                        modifier = Modifier.width(64.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp)),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(if (question.shared) R.string.gp_verdict_shared else R.string.gp_verdict_kept))
                        Text(
                            stringResource(R.string.gp_verdict_where),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            // The buttons are stacked, each as wide as the window, so no label is cut or wraps: the answers, then "not now" in white.
            // A button reserves an invisible margin to reach 48 dp of touch area, which adds to the space between them: it is taken away here, so the
            // space between the buttons is the one that is written.
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Answer(R.string.gp_verdict_worked, glyph = Glyph.CHECK, tint = WorksGreen) { viewModel.onAnswer(Verdict.WORKS) }
                    if (viewModel.offersNoControls) Answer(R.string.gp_verdict_no_controls, glyph = Glyph.EXCLAMATION, tint = OfflineOrange) { viewModel.onAnswer(Verdict.WORKS, noControls = true) }
                    Answer(R.string.gp_verdict_offline_only, glyph = Glyph.NO_NETWORK, tint = OfflineOrange) { viewModel.onAnswer(Verdict.OFFLINE_ONLY) }
                    Answer(R.string.gp_verdict_failed, glyph = Glyph.CROSS, tint = FailsRed) { viewModel.onAnswer(Verdict.FAILS) }
                    NotNow(viewModel::onLater)
                }
            }
        },
    )
}

/**
 * Said instead of counting a negative answer when GamePort is behind or the game was patched by an older version: much of what goes wrong is fixed there, and a report about a
 * stale game only costs a look for nothing. Nothing is sent. With a newer GamePort the button starts the update; otherwise the game is already being patched.
 */
@Composable
private fun StaleNoticeDialog(notice: StaleNotice, onUpdate: () -> Unit, onPatch: (Int) -> Unit, onProgress: (Int) -> Unit, onClose: () -> Unit) {
    BackdropDialog(
        onDismissRequest = {},
        maxHeight = dialogMaxHeight(),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = OfflineOrange, modifier = Modifier.size(36.dp))
                Text(stringResource(if (notice.kind == StaleKind.UPDATE_APP) R.string.gp_stale_update_title else R.string.gp_stale_patch_title, notice.name), color = OfflineOrange)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(when (notice.kind) {
                        StaleKind.UPDATE_APP -> R.string.gp_stale_update_body
                        StaleKind.PATCHING -> R.string.gp_stale_patch_body
                        StaleKind.PATCH_LATER -> R.string.gp_stale_later_body
                    }),
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (notice.failed) Text(stringResource(R.string.gp_stale_patch_failed), color = OfflineOrange, style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.gp_stale_not_counted), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The one thing to press is in orange, filled, so it cannot be missed.
                    val action: Triple<Int, androidx.compose.ui.graphics.vector.ImageVector, () -> Unit>? = when (notice.kind) {
                        StaleKind.UPDATE_APP -> Triple(R.string.gp_stale_update_action, Icons.Filled.Download, onUpdate)
                        StaleKind.PATCH_LATER -> Triple(R.string.gp_stale_patch_action, Icons.Filled.Build, { onPatch(notice.appId) })
                        StaleKind.PATCHING -> Triple(R.string.gp_stale_progress_action, Icons.Filled.Build, { onProgress(notice.appId) })
                    }
                    action?.let { (label, icon, click) ->
                        Button(
                            onClick = click,
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = OfflineOrange, contentColor = Color.Black),
                        ) {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(label), maxLines = 1, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                    NotNow(onClose, R.string.gp_verdict_close, Icons.Filled.Close)
                }
            }
        },
    )
}

/**
 * The question for a game known as incompatible, which was launched all the same: it is not expected to work, so the only thing asked is whether it did. Closing the window
 * sends nothing, and the question is not asked again for this version of GamePort.
 */
@Composable
private fun IncompatibleAskDialog(question: VerdictQuestion, onWorked: () -> Unit, onClose: () -> Unit) {
    BackdropDialog(
        onDismissRequest = {},
        maxHeight = dialogMaxHeight(),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.Info, contentDescription = null, tint = KindBlue, modifier = Modifier.size(24.dp))
                Text(stringResource(R.string.gp_verdict_incompatible_title, question.name))
            }
        },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                GameImage(
                    art = question.cover,
                    contentDescription = null,
                    modifier = Modifier.width(64.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp)),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.gp_verdict_incompatible_body))
                    Text(
                        stringResource(if (question.shared) R.string.gp_verdict_incompatible_sent else R.string.gp_verdict_kept),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Answer(R.string.gp_verdict_worked, glyph = Glyph.CHECK, tint = WorksGreen, onClick = onWorked)
                    NotNow(onClose, R.string.gp_verdict_close, Icons.Filled.Close)
                }
            }
        },
    )
}

/** After "works, but not the controls": the report goes by itself, the window says so and closes once it is done. Nothing to fill in. */
@Composable
private fun AutomaticReportDialog(state: ReportFollowUp, onClose: (String, Set<Symptom>) -> Unit) {
    androidx.compose.runtime.LaunchedEffect(state.delivered) {
        if (state.delivered) {
            kotlinx.coroutines.delay(2_000L)
            onClose("", emptySet())
        }
    }
    BackdropDialog(
        onDismissRequest = {},
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.Info, contentDescription = null, tint = KindBlue, modifier = Modifier.size(24.dp))
                Text(stringResource(R.string.gp_report_title))
            }
        },
        text = {
            if (state.status == ReportStatus.SENT) com.droiddeck.launcher.gameport.core.designsystem.ReportSentMark()
            else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.status == null) androidx.compose.material3.CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(
                    stringResource(
                        when (state.status) {
                            null -> R.string.gp_report_auto_sending
                            ReportStatus.SENT -> R.string.gp_report_status_sent
                            ReportStatus.WAITING -> R.string.gp_report_status_waiting
                            ReportStatus.OFF -> R.string.gp_report_status_off
                            ReportStatus.REFUSED -> R.string.gp_report_status_refused
                            ReportStatus.UNAVAILABLE -> R.string.gp_report_status_unavailable
                        },
                    ),
                )
            }
        },
    )
}

/** After "it did not work": the report that goes with the answer, what became of it, and the two ways to take it by hand. Closed by its button only. */
@Composable
private fun ReportFollowUpDialog(state: ReportFollowUp, discordName: String, onDiscordName: (String) -> Unit, plan: com.droiddeck.launcher.gameport.core.model.LibraryChoice.Pick?, onLibraries: (Boolean) -> Unit, onDownload: (String, Set<Symptom>) -> Unit, onSend: (String, Set<Symptom>) -> Unit, onClose: (String, Set<Symptom>) -> Unit) {
    if (state.automatic) {
        AutomaticReportDialog(state, onClose)
        return
    }
    // What the player writes goes in the report, in their own words: the files show how the game ran, not what was seen.
    var description by rememberSaveable { mutableStateOf("") }
    // The Discord name is kept as it is typed, so the answer that leaves when the window closes carries it; it is filled in from the last time, and never asked again.
    var discord by rememberSaveable { mutableStateOf(discordName) }
    // What was ticked as going wrong goes in the report as fixed codes, which the project can count.
    var codes by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val symptoms = Symptom.parse(codes)
    // The libraries go when the box is ticked, and a Discord name is then required: without one, nothing is sent.
    val libraries = state.withLibraries && plan?.included?.isNotEmpty() == true
    val nameMissing = libraries && com.droiddeck.launcher.gameport.core.model.DiscordName.clean(discord).isEmpty()
    val written = ReportDescription.of(description) != null || symptoms.isNotEmpty() || libraries
    val ready = state.ready || (state.status != null && state.status != ReportStatus.UNAVAILABLE)
    // The report is sent by itself when the window opens; only a send the player asked for closes the window, once the project has it (with the description, if one was written).
    var sentByHand by rememberSaveable { mutableStateOf(false) }
    val sentNow = sentByHand && !state.busy && state.status == ReportStatus.SENT && (!written || state.describedAndSent)
    androidx.compose.runtime.LaunchedEffect(sentByHand, state.busy, state.status, state.describedAndSent) {
        if (sentNow) {
            kotlinx.coroutines.delay(1_500L)
            onClose(description, symptoms)
        }
    }
    // There is no Close button: the window ends by itself once the report has been saved on the device, or when none could be made (the answer has gone already, saying so), after a moment to read it.
    androidx.compose.runtime.LaunchedEffect(state.savedName, state.busy) {
        if (state.savedName != null && !state.busy) {
            kotlinx.coroutines.delay(2_000L)
            onClose(description, symptoms)
        }
    }
    androidx.compose.runtime.LaunchedEffect(state.status, state.delivered) {
        if (state.status == ReportStatus.UNAVAILABLE && state.delivered) {
            kotlinx.coroutines.delay(3_000L)
            onClose(description, symptoms)
        }
    }
    BackdropDialog(
        // A tap outside the window, or "back", is the way out for a player who wants neither: what was due goes, as it did with the Close button.
        onDismissRequest = { onClose(description, symptoms) },
        maxHeight = dialogMaxHeight(),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.Info, contentDescription = null, tint = KindBlue, modifier = Modifier.size(24.dp))
                Text(stringResource(R.string.gp_report_title))
            }
        },
        text = {
            if (sentNow) com.droiddeck.launcher.gameport.core.designsystem.ReportSentMark() else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(if (state.offlineOnly) R.string.gp_report_intro_offline else R.string.gp_report_intro))
                if (state.shortRun) Text(stringResource(R.string.gp_report_short_run), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                val (message, color) = when (state.status) {
                    null -> (if (state.ready) R.string.gp_report_status_ready else R.string.gp_report_status_working) to MaterialTheme.colorScheme.onSurfaceVariant
                    ReportStatus.SENT -> R.string.gp_report_status_sent to WorksGreen
                    ReportStatus.WAITING -> R.string.gp_report_status_waiting to MaterialTheme.colorScheme.onSurfaceVariant
                    ReportStatus.OFF -> R.string.gp_report_status_off to MaterialTheme.colorScheme.onSurfaceVariant
                    ReportStatus.REFUSED -> R.string.gp_report_status_refused to FailsRed
                    ReportStatus.UNAVAILABLE -> R.string.gp_report_status_unavailable to MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(stringResource(message), color = color)
                SymptomPicker(selected = symptoms, onToggle = { symptom -> codes = Symptom.toggled(symptoms, symptom).map { it.code } })
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it.take(ReportDescription.MAX) },
                    label = { Text(stringResource(R.string.gp_report_description_label)) },
                    supportingText = { Text(stringResource(R.string.gp_report_description_why)) },
                    minLines = 2,
                    maxLines = 5,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
                    colors = com.droiddeck.launcher.gameport.core.designsystem.glassTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                com.droiddeck.launcher.gameport.core.designsystem.LibrariesTick(plan, state.withLibraries, onLibraries)
                if (libraries) com.droiddeck.launcher.gameport.core.designsystem.DiscordNameField(discord, { discord = it; onDiscordName(it) }, label = R.string.gp_discord_name_label_required)
                else com.droiddeck.launcher.gameport.core.designsystem.DiscordNameField(discord, { discord = it; onDiscordName(it) })
                state.savedName?.let { Text(stringResource(R.string.gp_report_saved, it), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                if (state.saveFailed) Text(stringResource(R.string.gp_report_save_failed), color = FailsRed, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                // The two ways to take the report, side by side at the bottom of the window and nothing else, so the content keeps its room. They wait until the report is made.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The send is not offered once the relay has the report, unless there is a description it does not have yet.
                    if (state.status != ReportStatus.SENT || (written && !state.describedAndSent)) {
                        GlassButton(onClick = { sentByHand = true; onSend(description, symptoms) }, enabled = ready && !state.busy && !nameMissing, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.gp_report_send), maxLines = 1)
                        }
                    }
                    GlassButton(onClick = { onDownload(description, symptoms) }, enabled = ready && !state.busy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.gp_report_download), maxLines = 1)
                    }
                }
            }
        },
    )
}

@Composable
private fun Answer(text: Int, glyph: Glyph, tint: Color, onClick: () -> Unit) {
    GlassButton(onClick = onClick, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
        // The marks are the ones of the labels of the games; only they are in colour, the buttons are the same as everywhere else.
        CompatGlyph(glyph, tint, height = 14.dp)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(text), maxLines = 1)
    }
}

/** The way out, in white: a plain filled button, so it stands apart from the three answers. */
@Composable
private fun NotNow(onClick: () -> Unit, label: Int = R.string.gp_verdict_later, icon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Filled.Schedule) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(label), maxLines = 1)
    }
}

private val WorksGreen = Color(0xFF66BB6A)
private val FailsRed = Color(0xFFE57373)
private val OfflineOrange = Color(0xFFFFB74D)
