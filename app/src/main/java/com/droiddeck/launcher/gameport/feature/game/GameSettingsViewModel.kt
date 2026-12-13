package com.droiddeck.launcher.gameport.feature.game

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): feature/game/app/gameport/feature/game/GameSettingsViewModel.kt

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import com.droiddeck.launcher.gameport.core.install.GameInstallRepository
import com.droiddeck.launcher.gameport.core.model.InstallState
import com.droiddeck.launcher.gameport.core.model.LaunchOptions
import com.droiddeck.launcher.gameport.core.model.GameSettings
import com.droiddeck.launcher.gameport.core.model.PlayerDefaults
import com.droiddeck.launcher.gameport.core.settings.GameSettingsStore
import com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository
import com.droiddeck.launcher.gameport.di.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class GameSettingsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val store: GameSettingsStore,
    private val library: SteamLibraryRepository,
    private val installer: GameInstallRepository,
    device: DeviceProfile,
    private val launchOptionsRepository: com.droiddeck.launcher.gameport.core.steam.LaunchOptionsRepository,
    gameDefaults: com.droiddeck.launcher.gameport.core.settings.GameDefaults,
    private val librarySender: com.droiddeck.launcher.gameport.core.sync.LibrarySender,
    verdicts: com.droiddeck.launcher.gameport.core.settings.GameVerdicts,
) : ViewModel() {
    private val route = savedStateHandle.toRoute<GameSettingsRoute>()
    private val appId = route.appId

    /** True when the page was opened straight on the comfort options. */
    val opensOnComfort: Boolean = route.comfort

    init {
        viewModelScope.launch { launchOptionsRepository.refresh(appId) }
    }

    /** The arguments Steam lists for starting the game. */
    val launchOptions: StateFlow<List<com.droiddeck.launcher.gameport.core.model.LaunchOption>> = launchOptionsRepository.observe(appId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), launchOptionsRepository.cached(appId))

    /** The arguments the developer's list gives the game, or null when it says nothing, or when the game is not a VR game on a headset. */
    val listedArguments: StateFlow<String?> = combine(gameDefaults.lists, library.observeGame(appId)) { list, game ->
        LaunchOptions.applicable(list.launchArgs[appId], device.isHeadset && game?.androidBuild?.isVr == true)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    /** The height and seated options only mean something on a headset. */
    val isHeadset: Boolean = device.isHeadset

    /** False for a flat game, which has no VR settings whatever the device. */
    val isVrGame: StateFlow<Boolean> = library.observeGame(appId)
        .map { it?.androidBuild?.isVr != false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), true)

    val gameName: StateFlow<String> = library.observeGame(appId)
        .map { it?.name.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), "")

    val settings: StateFlow<GameSettings> = store.observe(appId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, store.get(appId))

    /** What every game uses unless it has its own height. */
    val defaults: StateFlow<PlayerDefaults> = store.defaults

    /** An Unreal game keeps shader caches that a crash or an update can spoil: its settings offer to put them aside. Other engines have none to offer. */
    val offersGraphicsCache: Boolean = installer.isUnrealGame(appId)

    private val cacheRequested = kotlinx.coroutines.flow.MutableStateFlow(store.graphicsCacheClearRequested(appId))

    /** The request is made and the game has not taken it yet: it does it at its next start. */
    val graphicsCacheRequested: StateFlow<Boolean> = cacheRequested

    fun onClearGraphicsCache() {
        store.requestGraphicsCacheClear(appId)
        cacheRequested.value = true
    }

    /** True when the game is installed and was patched by an older patcher. */
    val patchOutdated: StateFlow<Boolean> = installer.observePatchOutdated(appId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    val installState: StateFlow<InstallState> = installer.observe(appId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), InstallState.NotInstalled)

    /** True when the player took the patch off this game. */
    val patchRemoved: StateFlow<Boolean> = installer.observePatchRemoved(appId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), false)

    fun onUninstall() = installer.uninstall(appId)

    fun appSettingsIntent() = installer.appSettingsIntent(appId)

    /** The extra content (DLC) of the game that the account has, with what is on the device and the work in progress. */
    val extraContent: StateFlow<com.droiddeck.launcher.gameport.core.model.ExtraContent> = combine(
        library.observeGame(appId),
        installer.observeInstalledDlc(appId),
        installer.observeDlcWork(appId),
    ) { game, (installed, removable), work ->
        com.droiddeck.launcher.gameport.core.model.ExtraContent.of(game?.androidBuild?.dlc.orEmpty(), installed, removable, work)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), com.droiddeck.launcher.gameport.core.model.ExtraContent())

    /** The channels of the game on Steam that hold an Android build, the normal one included, in the order to show them. */
    val channels: StateFlow<List<com.droiddeck.launcher.gameport.core.model.UpdateChannel>> = library.observeGame(appId)
        .map { it?.androidBuild?.channels.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    /** The channel this game is fetched from: the one picked, the normal one by default. */
    val channelInUse: StateFlow<String> = store.observe(appId)
        .map { it.channelName }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), store.get(appId).channelName)

    /**
     * The player picks the channel the game is fetched from. An installed game is then installed again from it, over the one on the device (the saves stay, as in any update); a game that is
     * not installed will be fetched from it when it is.
     */
    fun onUseChannel(name: String) {
        val picked = if (name == com.droiddeck.launcher.gameport.core.model.UpdateChannels.NORMAL) null else name
        if (store.get(appId).channel == picked) return
        store.set(appId, store.get(appId).copy(channel = picked))
        viewModelScope.launch {
            val game = library.observeGame(appId).first() ?: return@launch
            if (installer.installedPackage(appId) != null) installer.update(game)
        }
    }

    fun onInstallDlc(dlcAppId: Int) {
        viewModelScope.launch { library.observeGame(appId).first()?.let { installer.installDlc(it, dlcAppId) } }
    }

    fun onRemoveDlc(dlcAppId: Int) {
        viewModelScope.launch { library.observeGame(appId).first()?.let { installer.removeDlc(it, dlcAppId) } }
    }

    fun onDismissDlcError() = installer.clearDlcError(appId)

    fun onRepatch() = installer.repatch(appId)

    /** The Discord name given with an earlier report: it fills the field of the page that sends the game's libraries. Empty when none. */
    val discordName: StateFlow<String> = verdicts.discordName

    private val _librarySend = kotlinx.coroutines.flow.MutableStateFlow<LibrarySend>(LibrarySend.Idle)

    /** Where the sending of the game's libraries stands, for its page and the window that asks first. */
    internal val librarySend: StateFlow<LibrarySend> = _librarySend

    /** The player asks to send the libraries: the window lists the files that would go. */
    internal fun onAskLibraries() {
        if (_librarySend.value is LibrarySend.Working) return
        viewModelScope.launch {
            val game = library.observeGame(appId).first() ?: return@launch
            _librarySend.value = LibrarySend.Asking(librarySender.plan(game))
        }
    }

    /** The player agreed: the report is made with the libraries and sent, and the window follows both steps. */
    internal fun onSendLibraries(discord: String) {
        if (_librarySend.value is LibrarySend.Working) return
        viewModelScope.launch {
            val game = library.observeGame(appId).first() ?: return@launch
            _librarySend.value = LibrarySend.Working(com.droiddeck.launcher.gameport.core.sync.LibraryProgress(com.droiddeck.launcher.gameport.core.sync.LibraryStage.PREPARING, 0f))
            val result = librarySender.send(game, discord) { _librarySend.value = LibrarySend.Working(it) }
            _librarySend.value = LibrarySend.Done(result)
        }
    }

    /** The window is closed (not while the sending goes on). */
    internal fun onCloseLibraries() {
        if (_librarySend.value !is LibrarySend.Working) _librarySend.value = LibrarySend.Idle
    }

    fun onRemovePatch() = installer.removePatch(appId)

    /** The player picks the arguments to start the game with; null goes back to what Steam suggests. */
    fun onLaunchArgumentsChanged(picked: Set<String>?) = store.set(appId, settings.value.copy(launchArguments = picked))

    fun onSeatedChanged(seated: Boolean) = store.set(appId, settings.value.copy(seated = seated))

    /** Moving the slider gives this game its own height. */
    fun onHeightChanged(heightCm: Int) = store.set(appId, settings.value.copy(heightCm = heightCm))

    /** Drops this game's own height, so it follows the global configuration again. */
    fun onUseGlobalConfiguration() = store.set(appId, settings.value.copy(heightCm = null))

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
