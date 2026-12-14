package com.droiddeck.launcher.gameport

import android.content.Context
import com.droiddeck.launcher.gameport.core.model.AchievementLanguage
import com.droiddeck.launcher.gameport.core.steam.KnownAndroidApps
import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import com.droiddeck.launcher.gameport.core.install.ExpansionHandoff
import com.droiddeck.launcher.gameport.core.install.ExpansionVerdicts
import com.droiddeck.launcher.gameport.core.install.GameEventLog
import com.droiddeck.launcher.gameport.core.install.GameInstallRepository
import com.droiddeck.launcher.gameport.core.install.GamePortNotifications
import com.droiddeck.launcher.gameport.core.install.GameUpdatesRepository
import com.droiddeck.launcher.gameport.core.install.InGameDlc
import com.droiddeck.launcher.gameport.core.install.IncompleteInstalls
import com.droiddeck.launcher.gameport.core.install.InstalledBuilds
import com.droiddeck.launcher.gameport.core.install.InstalledGames
import com.droiddeck.launcher.gameport.core.install.PackageGateway
import com.droiddeck.launcher.gameport.core.settings.PlaytimeStore
import com.droiddeck.launcher.gameport.core.steam.AchievementUploader
import com.droiddeck.launcher.gameport.core.steam.AchievementsRepository
import com.droiddeck.launcher.gameport.core.steam.DownloadRegion
import com.droiddeck.launcher.gameport.core.steam.FreeLicenseRepository
import com.droiddeck.launcher.gameport.core.steam.GameDownloader
import com.droiddeck.launcher.gameport.core.steam.JavaSteamAuthRepository
import com.droiddeck.launcher.gameport.core.steam.JavaSteamFreeLicenseRepository
import com.droiddeck.launcher.gameport.core.steam.JavaSteamGameDownloader
import com.droiddeck.launcher.gameport.core.steam.JavaSteamLibraryRepository
import com.droiddeck.launcher.gameport.core.steam.ShopDlcIds
import com.droiddeck.launcher.gameport.core.steam.SteamAuthRepository
import com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository
import com.droiddeck.launcher.gameport.core.steam.cache.AchievementCache
import com.droiddeck.launcher.gameport.core.steam.cache.FileLibraryCacheStore
import com.droiddeck.launcher.gameport.core.steam.cache.LibraryCacheStore
import com.droiddeck.launcher.gameport.core.steam.session.KeystoreTokenStore
import com.droiddeck.launcher.gameport.core.steam.session.SteamIdentityStore
import com.droiddeck.launcher.gameport.core.steam.session.SteamSessionHolder
import com.droiddeck.launcher.gameport.core.steam.session.TokenStore
import com.droiddeck.launcher.gameport.core.sync.AchievementNotifier
import com.droiddeck.launcher.gameport.core.sync.BaselineStore
import com.droiddeck.launcher.gameport.core.sync.CloudSyncCoordinator
import com.droiddeck.launcher.gameport.core.sync.ConnectionKeeper
import com.droiddeck.launcher.gameport.core.sync.ExpansionVerifier
import com.droiddeck.launcher.gameport.core.sync.LifeWatch
import com.droiddeck.launcher.gameport.core.sync.PcSaveBackups
import com.droiddeck.launcher.gameport.core.sync.PendingSyncStore
import com.droiddeck.launcher.gameport.core.sync.PlaytimeTracker
import com.droiddeck.launcher.gameport.core.sync.SaveCatchUp
import com.droiddeck.launcher.gameport.core.sync.SaveSnapshotStore
import com.droiddeck.launcher.gameport.core.sync.SaveSpaceStore
import com.droiddeck.launcher.gameport.core.sync.SaveStateRepository
import com.droiddeck.launcher.gameport.core.install.SavesBeforeRemoval
import com.droiddeck.launcher.gameport.core.sync.SteamAchievementSync
import com.droiddeck.launcher.gameport.core.sync.SyncStatusStore
import com.droiddeck.launcher.gameport.core.sync.TicketDenials
import com.droiddeck.launcher.gameport.core.sync.AndroidCatalogRepository
import com.droiddeck.launcher.gameport.core.sync.PlayDecisions
import com.droiddeck.launcher.gameport.patch.GamePatcher
import java.util.Locale

// The objects Hilt gives GamePort's own app, wired by hand: DroidDeck has no dependency-injection framework.
// Everything is created on first use, from the application Context given to [init].
internal object GamePortGraph {
    private lateinit var app: Context

    fun init(context: Context) {
        if (!::app.isInitialized) {
            app = context.applicationContext
            // JavaSteam asks for its digests from the provider named "BC". Android's own provider of that name lacks SHA-1 on recent
            // versions, so the real one takes the name; it goes last, so nothing else changes which provider a digest or cipher comes from.
            java.security.Security.removeProvider("BC")
            java.security.Security.addProvider(org.bouncycastle.jce.provider.BouncyCastleProvider())
        }
    }

    val context: Context get() = app

    private val achievementLanguage: AchievementLanguage by lazy {
        AchievementLanguage { Locale.getDefault().let { com.droiddeck.launcher.gameport.core.model.SteamLanguage.of(it.language, it.country, it.script) } }
    }

    private val knownAndroidApps: KnownAndroidApps by lazy { KnownAndroidApps { androidCatalogRepository.knownAppIds() } }

    val achievementCache by lazy { AchievementCache(app) }
    val achievementNotifier by lazy { AchievementNotifier(app, installedGames, achievementsRepository, gamePortNotifications) }
    val achievementUploader by lazy { AchievementUploader(steamAuthRepository, steamSessionHolder) }
    val achievementsRepository by lazy { AchievementsRepository(steamAuthRepository, steamSessionHolder, achievementCache, achievementLanguage) }
    val baselineStore by lazy { BaselineStore(app) }
    val cloudSyncCoordinator by lazy { CloudSyncCoordinator(app, steamSessionHolder, steamAuthRepository, libraryCacheStore, installedGames, baselineStore, syncStatusStore, saveSnapshotStore, pendingSyncStore, playDecisions, gameEventLog, ticketDenials, saveSpaceStore, pcSaveBackups, packageGateway) }
    val connectionKeeper by lazy { ConnectionKeeper(steamAuthRepository, playtimeTracker, gameInstallRepository, cloudSyncCoordinator) }
    val deviceProfile by lazy { DeviceProfile(app) }
    val downloadRegion by lazy { DownloadRegion(app) }
    val expansionHandoff by lazy { ExpansionHandoff(app) }
    val expansionVerdicts by lazy { ExpansionVerdicts(app) }
    val expansionVerifier by lazy { ExpansionVerifier(app, steamAuthRepository, gameInstallRepository, installedGames, installedBuilds, expansionVerdicts, steamSessionHolder, packageGateway, cloudSyncCoordinator) }
    val fileLibraryCacheStore by lazy { FileLibraryCacheStore(app) }
    val libraryCacheStore: LibraryCacheStore get() = fileLibraryCacheStore
    val gameEventLog by lazy { GameEventLog(app) }
    val gameInstallRepository by lazy { GameInstallRepository(app, gameDownloader, steamAuthRepository, gamePatcher, packageGateway, installedGames, incompleteInstalls, expansionHandoff, installedBuilds, expansionVerdicts, gameUpdatesRepository, steamLibraryRepository, achievementsRepository, gameEventLog, shopDlcIds, savesBeforeRemoval) }
    val gamePortNotifications by lazy { GamePortNotifications(app, deviceProfile) }
    val gameUpdatesRepository by lazy { GameUpdatesRepository(installedGames, installedBuilds, steamSessionHolder, steamLibraryRepository, packageGateway) }
    val inGameDlc by lazy { InGameDlc(installedGames, gameInstallRepository, steamLibraryRepository, gameEventLog) }
    val incompleteInstalls by lazy { IncompleteInstalls(app) }
    val installedBuilds by lazy { InstalledBuilds(app) }
    val installedGames by lazy { InstalledGames(app) }
    val javaSteamAuthRepository by lazy { JavaSteamAuthRepository(tokenStore, steamSessionHolder, libraryCacheStore, steamIdentityStore, achievementCache, downloadRegion) }
    val steamAuthRepository: SteamAuthRepository get() = javaSteamAuthRepository
    val javaSteamFreeLicenseRepository by lazy { JavaSteamFreeLicenseRepository(steamSessionHolder, javaSteamLibraryRepository) }
    val freeLicenseRepository: FreeLicenseRepository get() = javaSteamFreeLicenseRepository
    val javaSteamGameDownloader by lazy { JavaSteamGameDownloader(steamSessionHolder) }
    val gameDownloader: GameDownloader by lazy { RustFirstGameDownloader(app, javaSteamGameDownloader) }
    val javaSteamLibraryRepository by lazy { JavaSteamLibraryRepository(steamSessionHolder, libraryCacheStore, steamAuthRepository, knownAndroidApps) }
    val steamLibraryRepository: SteamLibraryRepository get() = javaSteamLibraryRepository
    val keystoreTokenStore by lazy { KeystoreTokenStore(app) }
    val clientLoginTokenStore by lazy { ClientLoginTokenStore(app, keystoreTokenStore) }
    val tokenStore: TokenStore get() = clientLoginTokenStore
    val lifeWatch by lazy { LifeWatch(playtimeTracker) }
    val packageGateway by lazy { PackageGateway(app, deviceProfile) }
    val pcSaveBackups by lazy { PcSaveBackups(app) }
    val pendingSyncStore by lazy { PendingSyncStore(app) }
    val playtimeStore by lazy { PlaytimeStore(app) }
    val playtimeTracker by lazy { PlaytimeTracker(steamSessionHolder, steamAuthRepository, installedGames, playtimeStore) }
    val saveCatchUp by lazy { SaveCatchUp(app, steamAuthRepository, syncStatusStore, installedGames, playtimeTracker, cloudSyncCoordinator) }
    val savesBeforeRemoval: SavesBeforeRemoval get() = saveCatchUp
    val saveSnapshotStore by lazy { SaveSnapshotStore(app) }
    val saveSpaceStore by lazy { SaveSpaceStore(app) }
    val saveStateRepository by lazy { SaveStateRepository(saveSnapshotStore, pendingSyncStore, cloudSyncCoordinator) }
    val shopDlcIds by lazy { ShopDlcIds() }
    val steamAchievementSync by lazy { SteamAchievementSync(app, installedGames, achievementUploader, steamAuthRepository, achievementsRepository, gameEventLog) }
    val steamIdentityStore by lazy { SteamIdentityStore(app) }
    val steamSessionHolder by lazy { SteamSessionHolder() }
    val syncStatusStore by lazy { SyncStatusStore(app) }
    val ticketDenials by lazy { TicketDenials(app) }

    val androidCatalogRepository by lazy { AndroidCatalogRepository(app) }
    val playDecisions by lazy { PlayDecisions(app) }
    val priceRepository by lazy { com.droiddeck.launcher.gameport.core.sync.PriceRepository(app) }

    val gamePatcher by lazy { GamePatcher(app) }
}
