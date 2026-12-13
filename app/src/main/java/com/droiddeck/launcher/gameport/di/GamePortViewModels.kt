package com.droiddeck.launcher.gameport.di

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.createSavedStateHandle
import com.droiddeck.launcher.gameport.GamePortGraph
import com.droiddeck.launcher.gameport.app.AppViewModel
import com.droiddeck.launcher.gameport.feature.auth.AuthViewModel
import com.droiddeck.launcher.gameport.feature.compat.CompatViewModel
import com.droiddeck.launcher.gameport.feature.downloads.DownloadsViewModel
import com.droiddeck.launcher.gameport.feature.game.AchievementsViewModel
import com.droiddeck.launcher.gameport.feature.game.ControllersViewModel
import com.droiddeck.launcher.gameport.feature.game.GameCompatViewModel
import com.droiddeck.launcher.gameport.feature.game.GamePerformanceViewModel
import com.droiddeck.launcher.gameport.feature.game.GameSettingsViewModel
import com.droiddeck.launcher.gameport.feature.game.GameViewModel
import com.droiddeck.launcher.gameport.feature.game.SavesViewModel
import com.droiddeck.launcher.gameport.feature.game.SteamPageViewModel
import com.droiddeck.launcher.gameport.feature.game.WorkshopViewModel
import com.droiddeck.launcher.gameport.feature.library.AlertsViewModel
import com.droiddeck.launcher.gameport.feature.library.LibraryViewModel
import com.droiddeck.launcher.gameport.feature.settings.AgeViewModel
import com.droiddeck.launcher.gameport.feature.settings.AlertsSettingViewModel
import com.droiddeck.launcher.gameport.feature.settings.SettingsViewModel
import com.droiddeck.launcher.gameport.feature.store.StoreGameViewModel
import com.droiddeck.launcher.gameport.feature.store.StoreViewModel
import com.droiddeck.launcher.gameport.feature.sync.SyncViewModel
import com.droiddeck.launcher.gameport.whatsnew.ExpansionNoticeViewModel
import com.droiddeck.launcher.gameport.whatsnew.IncompatibleNoticeViewModel
import com.droiddeck.launcher.gameport.whatsnew.VerdictAskViewModel
import com.droiddeck.launcher.gameport.whatsnew.WhatsNewViewModel

// What Hilt's view-model factory did for GamePort's own app, wired by hand from GamePortGraph.
internal object GamePortViewModels : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
        val g = GamePortGraph
        val app = g.context
        val handle = extras.createSavedStateHandle()
        return when (modelClass) {
            AppViewModel::class.java -> AppViewModel(g.steamAuthRepository, g.gameInstallRepository, g.installedGames, g.userSettings, g.tourController)
            WhatsNewViewModel::class.java -> WhatsNewViewModel(app, g.steamAuthRepository, g.gameInstallRepository, g.steamLibraryRepository, g.userSettings, g.installedGames, g.playtimeTracker, g.whatsNewPreview, g.whatsNewPostponed, g.newFeaturesRequest, g.whatsNewCatalog)
            VerdictAskViewModel::class.java -> VerdictAskViewModel(app, g.steamAuthRepository, g.steamLibraryRepository, g.gameVerdicts, g.reportSender, g.problemReporter, g.expansionVerifier, g.incompatibleGames, g.gameInstallRepository, g.appUpdater, g.deviceProfile)
            ExpansionNoticeViewModel::class.java -> ExpansionNoticeViewModel(g.userSettings, g.steamAuthRepository, g.gameInstallRepository, g.steamLibraryRepository)
            IncompatibleNoticeViewModel::class.java -> IncompatibleNoticeViewModel(g.steamAuthRepository, g.steamLibraryRepository, g.incompatibleGames)
            AuthViewModel::class.java -> AuthViewModel(g.steamAuthRepository)
            CompatViewModel::class.java -> CompatViewModel(g.compatRepository, g.steamLibraryRepository, g.appNameRepository, g.deviceProfile, g.adultApps, g.androidCatalogRepository)
            DownloadsViewModel::class.java -> DownloadsViewModel(g.steamLibraryRepository, g.gameInstallRepository, g.gameUpdatesRepository, g.userSettings, g.adultApps)
            AchievementsViewModel::class.java -> AchievementsViewModel(handle, g.steamLibraryRepository, g.achievementsRepository)
            SteamPageViewModel::class.java -> SteamPageViewModel(handle, g.steamWebSession)
            WorkshopViewModel::class.java -> WorkshopViewModel(handle, g.steamWebSession, g.gameInstallRepository, g.playtimeTracker, g.steamLibraryRepository)
            GameSettingsViewModel::class.java -> GameSettingsViewModel(handle, g.gameSettingsStore, g.steamLibraryRepository, g.gameInstallRepository, g.deviceProfile, g.launchOptionsRepository, g.gameDefaults, g.librarySender, g.gameVerdicts)
            GamePerformanceViewModel::class.java -> GamePerformanceViewModel(handle, g.steamLibraryRepository, g.gameSettingsStore, g.gameInstallRepository, g.deviceProfile, g.reportStore)
            ControllersViewModel::class.java -> ControllersViewModel(handle, g.controllerMappingStore, g.controllerProfilesStore, g.steamLibraryRepository, g.deviceProfile, g.controllerFeedbackStore, g.controllerFeedbackSender, g.gameSettingsStore, g.gameInstallRepository)
            GameViewModel::class.java -> GameViewModel(handle, g.steamLibraryRepository, g.gameInstallRepository, g.gameIssuesRepository, g.saveSpaceStore, g.controllerMappingStore, g.controllerFeedbackStore, g.gameSettingsStore, g.deviceProfile, g.userSettings, g.playHistoryStore, g.playtimeStore, g.playtimeTracker, g.steamAuthRepository, g.reportStore, g.problemReporter, g.reportSender, g.achievementsRepository, g.saveStateRepository, g.compatRepository, g.incompatibleGames, g.gameNotices, g.launchOptionsRepository, g.gameDefaults, g.gameVerdicts, g.mediaRepository, app)
            GameCompatViewModel::class.java -> GameCompatViewModel(handle, g.steamLibraryRepository, g.controllerMappingStore, g.gameSettingsStore, g.gameDefaults, g.gameInstallRepository, g.deviceProfile)
            SavesViewModel::class.java -> SavesViewModel(handle, g.saveStateRepository, g.steamLibraryRepository)
            LibraryViewModel::class.java -> LibraryViewModel(g.steamLibraryRepository, g.headsetDetector, g.attentionSource, g.appearancePreference, g.historySource, g.libraryActions, g.updatesSource, g.androidCatalogSource)
            AlertsViewModel::class.java -> AlertsViewModel(g.androidAlertStore, g.androidAlertChecker, g.androidCatalogRepository, g.gameFootprints)
            AlertsSettingViewModel::class.java -> AlertsSettingViewModel(g.androidAlertStore)
            AgeViewModel::class.java -> AgeViewModel(g.ageStore)
            SettingsViewModel::class.java -> SettingsViewModel(g.userSettings, g.steamAuthRepository, g.gameInstallRepository, g.cloudSyncCoordinator, g.gameSettingsStore, g.appUpdater, g.patchAllCoordinator, g.steamLibraryRepository, g.adultApps, g.playHistoryStore, g.incompatibleGames, g.gameVerdicts, g.tourController, g.newFeaturesRequest, g.gameFootprints, g.gameUpdatesRepository, g.downloadRegion, g.deviceProfile)
            StoreGameViewModel::class.java -> StoreGameViewModel(handle, g.androidCatalogRepository, g.catalogTextsRepository, g.steamLibraryRepository, g.compatRepository, g.priceRepository, g.accountRegion, g.freeLicenseRepository, g.wishlistRepository, g.mediaRepository, g.storeDlcRepository)
            StoreViewModel::class.java -> StoreViewModel(g.androidCatalogRepository, g.catalogTextsRepository, g.storeFilterStore, g.userSettings, g.compatRepository, g.accountRegion, g.priceRepository, g.steamLibraryRepository, g.deviceProfile, g.ageStore)
            SyncViewModel::class.java -> SyncViewModel(handle, g.cloudSyncCoordinator, g.playDecisions)
            else -> error("No GamePort view model for " + modelClass.name)
        } as T
    }
}
