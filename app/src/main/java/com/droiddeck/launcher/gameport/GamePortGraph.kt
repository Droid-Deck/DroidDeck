package com.droiddeck.launcher.gameport

import android.content.Context
import com.droiddeck.launcher.gameport.core.model.AchievementLanguage
import com.droiddeck.launcher.gameport.core.steam.KnownAndroidApps
import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import com.droiddeck.launcher.gameport.core.install.AppUpdater
import com.droiddeck.launcher.gameport.core.install.ExpansionHandoff
import com.droiddeck.launcher.gameport.core.install.ExpansionVerdicts
import com.droiddeck.launcher.gameport.core.install.GameEventLog
import com.droiddeck.launcher.gameport.core.install.GameFootprints
import com.droiddeck.launcher.gameport.core.install.GameInstallRepository
import com.droiddeck.launcher.gameport.core.install.GamePortNotifications
import com.droiddeck.launcher.gameport.core.install.GameUpdatesRepository
import com.droiddeck.launcher.gameport.core.install.InGameDlc
import com.droiddeck.launcher.gameport.core.install.IncompleteInstalls
import com.droiddeck.launcher.gameport.core.install.InstalledBuilds
import com.droiddeck.launcher.gameport.core.install.InstalledGames
import com.droiddeck.launcher.gameport.core.install.MemoryNotice
import com.droiddeck.launcher.gameport.core.install.PackageGateway
import com.droiddeck.launcher.gameport.core.install.UpdateGate
import com.droiddeck.launcher.gameport.core.install.WorkshopRepository
import com.droiddeck.launcher.gameport.core.settings.AdultApps
import com.droiddeck.launcher.gameport.core.settings.AgeStore
import com.droiddeck.launcher.gameport.core.settings.AndroidAlertStore
import com.droiddeck.launcher.gameport.core.settings.ControllerFeedbackStore
import com.droiddeck.launcher.gameport.core.settings.ControllerMappingStore
import com.droiddeck.launcher.gameport.core.settings.ControllerProfilesStore
import com.droiddeck.launcher.gameport.core.settings.GameDefaults
import com.droiddeck.launcher.gameport.core.settings.GameNotices
import com.droiddeck.launcher.gameport.core.settings.GameSettingsStore
import com.droiddeck.launcher.gameport.core.settings.GameVerdicts
import com.droiddeck.launcher.gameport.core.settings.IncompatibleGames
import com.droiddeck.launcher.gameport.core.settings.LaunchRecords
import com.droiddeck.launcher.gameport.core.settings.NewFeaturesRequest
import com.droiddeck.launcher.gameport.core.settings.PlayHistoryStore
import com.droiddeck.launcher.gameport.core.settings.PlaytimeStore
import com.droiddeck.launcher.gameport.core.settings.ReinstallNoticeStore
import com.droiddeck.launcher.gameport.core.settings.TourController
import com.droiddeck.launcher.gameport.core.settings.UserSettings
import com.droiddeck.launcher.gameport.core.steam.AccountRegion
import com.droiddeck.launcher.gameport.core.steam.AchievementUploader
import com.droiddeck.launcher.gameport.core.steam.AchievementsRepository
import com.droiddeck.launcher.gameport.core.steam.DownloadRegion
import com.droiddeck.launcher.gameport.core.steam.FreeLicenseRepository
import com.droiddeck.launcher.gameport.core.steam.GameDownloader
import com.droiddeck.launcher.gameport.core.steam.JavaSteamAuthRepository
import com.droiddeck.launcher.gameport.core.steam.JavaSteamFreeLicenseRepository
import com.droiddeck.launcher.gameport.core.steam.JavaSteamGameDownloader
import com.droiddeck.launcher.gameport.core.steam.JavaSteamLibraryRepository
import com.droiddeck.launcher.gameport.core.steam.LaunchOptionsRepository
import com.droiddeck.launcher.gameport.core.steam.ShopDlcIds
import com.droiddeck.launcher.gameport.core.steam.SteamAuthRepository
import com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository
import com.droiddeck.launcher.gameport.core.steam.SteamWebSession
import com.droiddeck.launcher.gameport.core.steam.WebWishlistRepository
import com.droiddeck.launcher.gameport.core.steam.WishlistRepository
import com.droiddeck.launcher.gameport.core.steam.cache.AchievementCache
import com.droiddeck.launcher.gameport.core.steam.cache.FileLibraryCacheStore
import com.droiddeck.launcher.gameport.core.steam.cache.LaunchOptionsStore
import com.droiddeck.launcher.gameport.core.steam.cache.LibraryCacheStore
import com.droiddeck.launcher.gameport.core.steam.session.KeystoreTokenStore
import com.droiddeck.launcher.gameport.core.steam.session.SteamIdentityStore
import com.droiddeck.launcher.gameport.core.steam.session.SteamSessionHolder
import com.droiddeck.launcher.gameport.core.steam.session.TokenStore
import com.droiddeck.launcher.gameport.core.sync.AchievementNotifier
import com.droiddeck.launcher.gameport.core.sync.AndroidAlertChecker
import com.droiddeck.launcher.gameport.core.sync.BaselineStore
import com.droiddeck.launcher.gameport.core.sync.CloudSyncCoordinator
import com.droiddeck.launcher.gameport.core.sync.CompatRepository
import com.droiddeck.launcher.gameport.core.sync.ConnectionKeeper
import com.droiddeck.launcher.gameport.core.sync.ControllerFeedbackSender
import com.droiddeck.launcher.gameport.core.sync.ExpansionVerifier
import com.droiddeck.launcher.gameport.core.sync.GameIssuesRepository
import com.droiddeck.launcher.gameport.core.sync.LibrarySender
import com.droiddeck.launcher.gameport.core.sync.LifeWatch
import com.droiddeck.launcher.gameport.core.sync.LocalSavesCleaner
import com.droiddeck.launcher.gameport.core.sync.LogRetention
import com.droiddeck.launcher.gameport.core.sync.PatchAllCoordinator
import com.droiddeck.launcher.gameport.core.sync.PcSaveBackups
import com.droiddeck.launcher.gameport.core.sync.PendingSyncStore
import com.droiddeck.launcher.gameport.core.sync.PlaytimeTracker
import com.droiddeck.launcher.gameport.core.sync.ProblemReporter
import com.droiddeck.launcher.gameport.core.sync.ReportSender
import com.droiddeck.launcher.gameport.core.sync.ReportStore
import com.droiddeck.launcher.gameport.core.sync.SaveCatchUp
import com.droiddeck.launcher.gameport.core.sync.SaveSnapshotStore
import com.droiddeck.launcher.gameport.core.sync.SaveSpaceStore
import com.droiddeck.launcher.gameport.core.sync.SaveStateRepository
import com.droiddeck.launcher.gameport.core.install.SavesBeforeRemoval
import com.droiddeck.launcher.gameport.core.sync.SharpeningNotifier
import com.droiddeck.launcher.gameport.core.sync.SteadierNotifier
import com.droiddeck.launcher.gameport.core.sync.SteamAchievementSync
import com.droiddeck.launcher.gameport.core.sync.SyncStatusStore
import com.droiddeck.launcher.gameport.core.sync.TicketDenials
import com.droiddeck.launcher.gameport.core.sync.VerdictAsker
import com.droiddeck.launcher.gameport.core.sync.VerdictSender
import com.droiddeck.launcher.gameport.core.sync.AndroidCatalogRepository
import com.droiddeck.launcher.gameport.core.sync.CatalogTextsRepository
import com.droiddeck.launcher.gameport.core.sync.MediaRepository
import com.droiddeck.launcher.gameport.core.sync.PlayDecisions
import com.droiddeck.launcher.gameport.core.sync.PriceRepository
import com.droiddeck.launcher.gameport.feature.library.AndroidCatalogSource
import com.droiddeck.launcher.gameport.feature.library.AppearancePreference
import com.droiddeck.launcher.gameport.feature.library.AttentionSource
import com.droiddeck.launcher.gameport.feature.library.DeviceHeadsetDetector
import com.droiddeck.launcher.gameport.feature.library.HeadsetDetector
import com.droiddeck.launcher.gameport.feature.library.HistorySource
import com.droiddeck.launcher.gameport.feature.library.InstallAttentionSource
import com.droiddeck.launcher.gameport.feature.library.InstalledGamesUpdatesSource
import com.droiddeck.launcher.gameport.feature.library.InstallerLibraryActions
import com.droiddeck.launcher.gameport.feature.library.LibraryActions
import com.droiddeck.launcher.gameport.feature.library.RepositoryAndroidCatalogSource
import com.droiddeck.launcher.gameport.feature.library.StoredHistorySource
import com.droiddeck.launcher.gameport.feature.library.UpdatesSource
import com.droiddeck.launcher.gameport.feature.library.UserAppearancePreference
import com.droiddeck.launcher.gameport.feature.store.StoreFilterStore
import com.droiddeck.launcher.gameport.whatsnew.WhatsNewCatalog
import com.droiddeck.launcher.gameport.whatsnew.WhatsNewPostponed
import com.droiddeck.launcher.gameport.whatsnew.WhatsNewPreview
import com.droiddeck.launcher.gameport.patch.GamePatcher
import com.droiddeck.launcher.gameport.core.steam.AppNameRepository
import com.droiddeck.launcher.gameport.core.sync.StoreDlcRepository
import java.util.Locale

// The objects Hilt gives GamePort's own app, wired by hand: DroidDeck has no dependency-injection framework.
// Everything is created on first use, from the application Context given to [init].
internal object GamePortGraph {
    private lateinit var app: Context

    fun init(context: Context) {
        if (!::app.isInitialized) app = context.applicationContext
    }

    val context: Context get() = app

    private val achievementLanguage: AchievementLanguage by lazy {
        AchievementLanguage {
            val tag = userSettings.language.value.tag
            if (tag != null) com.droiddeck.launcher.gameport.core.model.SteamLanguage.of(tag)
            else Locale.getDefault().let { com.droiddeck.launcher.gameport.core.model.SteamLanguage.of(it.language, it.country, it.script) }
        }
    }

    private val knownAndroidApps: KnownAndroidApps by lazy { KnownAndroidApps { androidCatalogRepository.knownAppIds() } }

    val accountRegion by lazy { AccountRegion(app) }
    val achievementCache by lazy { AchievementCache(app) }
    val achievementNotifier by lazy { AchievementNotifier(app, installedGames, achievementsRepository, gamePortNotifications) }
    val achievementUploader by lazy { AchievementUploader(steamAuthRepository, steamSessionHolder) }
    val achievementsRepository by lazy { AchievementsRepository(steamAuthRepository, steamSessionHolder, achievementCache, achievementLanguage) }
    val adultApps by lazy { AdultApps(ageStore) }
    val ageStore by lazy { AgeStore(app) }
    val androidAlertChecker by lazy { AndroidAlertChecker(app, androidCatalogRepository, steamLibraryRepository, wishlistRepository, androidAlertStore, gamePortNotifications) }
    val androidAlertStore by lazy { AndroidAlertStore(app) }
    val appUpdater by lazy { AppUpdater(app, userSettings, packageGateway, updateGate, steamAuthRepository) }
    val baselineStore by lazy { BaselineStore(app) }
    val cloudSyncCoordinator by lazy { CloudSyncCoordinator(app, steamSessionHolder, steamAuthRepository, libraryCacheStore, installedGames, baselineStore, syncStatusStore, saveSnapshotStore, pendingSyncStore, updateGate, playDecisions, gameEventLog, ticketDenials, saveSpaceStore, pcSaveBackups, packageGateway, userSettings) }
    val compatRepository by lazy { CompatRepository(app, deviceProfile, incompatibleGames, gameNotices) }
    val connectionKeeper by lazy { ConnectionKeeper(steamAuthRepository, playtimeTracker, updateGate, gameInstallRepository) }
    val controllerFeedbackSender by lazy { ControllerFeedbackSender(app, controllerFeedbackStore, gameVerdicts, deviceProfile) }
    val controllerFeedbackStore by lazy { ControllerFeedbackStore(app, controllerMappingStore) }
    val controllerMappingStore by lazy { ControllerMappingStore(app, gameDefaults, deviceProfile) }
    val controllerProfilesStore by lazy { ControllerProfilesStore(app) }
    val deviceProfile by lazy { DeviceProfile(app) }
    val downloadRegion by lazy { DownloadRegion(app) }
    val expansionHandoff by lazy { ExpansionHandoff(app) }
    val expansionVerdicts by lazy { ExpansionVerdicts(app) }
    val expansionVerifier by lazy { ExpansionVerifier(app, steamAuthRepository, gameInstallRepository, installedGames, installedBuilds, expansionVerdicts, steamSessionHolder, packageGateway, cloudSyncCoordinator, reportStore) }
    val fileLibraryCacheStore by lazy { FileLibraryCacheStore(app) }
    val libraryCacheStore: LibraryCacheStore get() = fileLibraryCacheStore
    val gameDefaults by lazy { GameDefaults(app) }
    val gameEventLog by lazy { GameEventLog(app) }
    val gameFootprints by lazy { GameFootprints(app, installedGames, packageGateway, expansionHandoff, gameInstallRepository, installedBuilds) }
    val gameInstallRepository by lazy { GameInstallRepository(app, gameDownloader, steamAuthRepository, gamePatcher, packageGateway, installedGames, incompleteInstalls, expansionHandoff, installedBuilds, expansionVerdicts, gameUpdatesRepository, steamLibraryRepository, achievementsRepository, playHistoryStore, updateGate, gameEventLog, launchOptionsRepository, shopDlcIds, gameSettingsStore, gameDefaults, launchRecords, reinstallNoticeStore, userSettings, memoryNotice, savesBeforeRemoval) }
    val gameIssuesRepository by lazy { GameIssuesRepository(app, gameInstallRepository, cloudSyncCoordinator, syncStatusStore, installedGames, gameUpdatesRepository, controllerMappingStore, deviceProfile, reportStore, reinstallNoticeStore, gameEventLog, androidCatalogRepository, ticketDenials) }
    val gameNotices by lazy { GameNotices(app, deviceProfile) }
    val gamePortNotifications by lazy { GamePortNotifications(app, deviceProfile) }
    val gameSettingsStore by lazy { GameSettingsStore(app) }
    val gameUpdatesRepository by lazy { GameUpdatesRepository(installedGames, installedBuilds, steamSessionHolder, steamLibraryRepository, gameSettingsStore, packageGateway) }
    val gameVerdicts by lazy { GameVerdicts(app, launchRecords) }
    val inGameDlc by lazy { InGameDlc(installedGames, gameInstallRepository, steamLibraryRepository, gameEventLog) }
    val incompatibleGames by lazy { IncompatibleGames(app, deviceProfile) }
    val incompleteInstalls by lazy { IncompleteInstalls(app) }
    val installedBuilds by lazy { InstalledBuilds(app) }
    val installedGames by lazy { InstalledGames(app) }
    val javaSteamAuthRepository by lazy { JavaSteamAuthRepository(tokenStore, steamSessionHolder, libraryCacheStore, steamIdentityStore, achievementCache, downloadRegion, accountRegion) }
    val steamAuthRepository: SteamAuthRepository get() = javaSteamAuthRepository
    val javaSteamFreeLicenseRepository by lazy { JavaSteamFreeLicenseRepository(steamSessionHolder, javaSteamLibraryRepository) }
    val freeLicenseRepository: FreeLicenseRepository get() = javaSteamFreeLicenseRepository
    val javaSteamGameDownloader by lazy { JavaSteamGameDownloader(steamSessionHolder) }
    val gameDownloader: GameDownloader get() = javaSteamGameDownloader
    val javaSteamLibraryRepository by lazy { JavaSteamLibraryRepository(steamSessionHolder, libraryCacheStore, steamAuthRepository, ageStore, adultApps, knownAndroidApps) }
    val steamLibraryRepository: SteamLibraryRepository get() = javaSteamLibraryRepository
    val keystoreTokenStore by lazy { KeystoreTokenStore(app) }
    val clientLoginTokenStore by lazy { ClientLoginTokenStore(app, keystoreTokenStore) }
    val tokenStore: TokenStore get() = clientLoginTokenStore
    val launchOptionsRepository by lazy { LaunchOptionsRepository(steamSessionHolder, launchOptionsStore) }
    val launchOptionsStore by lazy { LaunchOptionsStore(app) }
    val launchRecords by lazy { LaunchRecords(app) }
    val librarySender by lazy { LibrarySender(app, problemReporter, gameVerdicts, deviceProfile, packageGateway, installedGames) }
    val lifeWatch by lazy { LifeWatch(playtimeTracker, verdictAsker, reportStore) }
    val localSavesCleaner by lazy { LocalSavesCleaner(app, installedGames, playtimeTracker, cloudSyncCoordinator) }
    val logRetention by lazy { LogRetention(reportStore, gameEventLog, gameInstallRepository, installedGames) }
    val memoryNotice by lazy { MemoryNotice(app, gamePortNotifications) }
    val newFeaturesRequest by lazy { NewFeaturesRequest() }
    val packageGateway by lazy { PackageGateway(app, deviceProfile) }
    val patchAllCoordinator by lazy { PatchAllCoordinator(gameInstallRepository, installedGames, playtimeTracker) }
    val pcSaveBackups by lazy { PcSaveBackups(app) }
    val pendingSyncStore by lazy { PendingSyncStore(app) }
    val playHistoryStore by lazy { PlayHistoryStore(app) }
    val playtimeStore by lazy { PlaytimeStore(app) }
    val playtimeTracker by lazy { PlaytimeTracker(steamSessionHolder, steamAuthRepository, installedGames, playtimeStore, userSettings) }
    val problemReporter by lazy { ProblemReporter(app, installedGames, gameInstallRepository, packageGateway, deviceProfile, gameDefaults, steamAuthRepository, reportStore, gameEventLog, gameSettingsStore, controllerMappingStore, syncStatusStore, userSettings, launchRecords, launchOptionsRepository) }
    val reinstallNoticeStore by lazy { ReinstallNoticeStore(app) }
    val reportSender by lazy { ReportSender(app, problemReporter, gameVerdicts, deviceProfile, librarySender) }
    val reportStore by lazy { ReportStore(app) }
    val saveCatchUp by lazy { SaveCatchUp(app, steamAuthRepository, syncStatusStore, installedGames, playtimeTracker, cloudSyncCoordinator) }
    val savesBeforeRemoval: SavesBeforeRemoval get() = saveCatchUp
    val saveSnapshotStore by lazy { SaveSnapshotStore(app) }
    val saveSpaceStore by lazy { SaveSpaceStore(app) }
    val saveStateRepository by lazy { SaveStateRepository(saveSnapshotStore, pendingSyncStore, cloudSyncCoordinator, saveSpaceStore, pcSaveBackups, localSavesCleaner) }
    val sharpeningNotifier by lazy { SharpeningNotifier(app, gamePortNotifications) }
    val shopDlcIds by lazy { ShopDlcIds() }
    val steadierNotifier by lazy { SteadierNotifier(app, reportStore, gameSettingsStore, deviceProfile, gamePortNotifications) }
    val steamAchievementSync by lazy { SteamAchievementSync(app, installedGames, userSettings, achievementUploader, steamAuthRepository, achievementsRepository, gameEventLog) }
    val steamIdentityStore by lazy { SteamIdentityStore(app) }
    val steamSessionHolder by lazy { SteamSessionHolder() }
    val steamWebSession by lazy { SteamWebSession(steamSessionHolder) }
    val syncStatusStore by lazy { SyncStatusStore(app) }
    val ticketDenials by lazy { TicketDenials(app) }
    val tourController by lazy { TourController(userSettings) }
    val updateGate by lazy { UpdateGate() }
    val userSettings by lazy { UserSettings(app) }
    val verdictAsker by lazy { VerdictAsker(app, installedGames, gameVerdicts, incompatibleGames, playDecisions, cloudSyncCoordinator, steamAuthRepository, playtimeTracker, userSettings, controllerFeedbackStore, steadierNotifier) }
    val verdictSender by lazy { VerdictSender(app, gameVerdicts, deviceProfile, gameInstallRepository, gameSettingsStore) }
    val webWishlistRepository by lazy { WebWishlistRepository(steamWebSession) }
    val wishlistRepository: WishlistRepository get() = webWishlistRepository
    val workshopRepository by lazy { WorkshopRepository(app, installedGames, gameDownloader, gameEventLog) }

    val androidCatalogRepository by lazy { AndroidCatalogRepository(app, ageStore, adultApps) }
    val priceRepository by lazy { PriceRepository(app) }
    val mediaRepository by lazy { MediaRepository(app, adultApps) }
    val catalogTextsRepository by lazy { CatalogTextsRepository(app) }
    val playDecisions by lazy { PlayDecisions(app) }

    val deviceHeadsetDetector by lazy { DeviceHeadsetDetector(deviceProfile) }
    val headsetDetector: HeadsetDetector get() = deviceHeadsetDetector
    val installAttentionSource by lazy { InstallAttentionSource(gameIssuesRepository) }
    val attentionSource: AttentionSource get() = installAttentionSource
    val installedGamesUpdatesSource by lazy { InstalledGamesUpdatesSource(gameUpdatesRepository, appUpdater, steamAuthRepository, patchAllCoordinator, gameInstallRepository) }
    val updatesSource: UpdatesSource get() = installedGamesUpdatesSource
    val installerLibraryActions by lazy { InstallerLibraryActions(userSettings, gameInstallRepository, playHistoryStore, gameNotices) }
    val libraryActions: LibraryActions get() = installerLibraryActions
    val repositoryAndroidCatalogSource by lazy { RepositoryAndroidCatalogSource(androidCatalogRepository, priceRepository, accountRegion) }
    val androidCatalogSource: AndroidCatalogSource get() = repositoryAndroidCatalogSource
    val storeFilterStore by lazy { StoreFilterStore(app) }
    val storedHistorySource by lazy { StoredHistorySource(playHistoryStore, installedGames, packageGateway, incompatibleGames, compatRepository) }
    val historySource: HistorySource get() = storedHistorySource
    val userAppearancePreference by lazy { UserAppearancePreference(userSettings) }
    val appearancePreference: AppearancePreference get() = userAppearancePreference
    val whatsNewCatalog by lazy { WhatsNewCatalog(app) }
    val whatsNewPostponed by lazy { WhatsNewPostponed() }
    val whatsNewPreview by lazy { WhatsNewPreview() }
    val gamePatcher by lazy { GamePatcher(app) }
    val appNameRepository by lazy { AppNameRepository(app, steamSessionHolder) }
    val storeDlcRepository by lazy { StoreDlcRepository(app) }
}
