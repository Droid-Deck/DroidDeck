package com.droiddeck.launcher.gameport.app

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): app/app/gameport/GamePortApplication.kt

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class GamePortApplication : Application() {
    @Inject lateinit var achievements: com.droiddeck.launcher.gameport.core.sync.AchievementNotifier
    @Inject lateinit var steamAchievements: com.droiddeck.launcher.gameport.core.sync.SteamAchievementSync
    @Inject lateinit var saveCatchUp: com.droiddeck.launcher.gameport.core.sync.SaveCatchUp
    @Inject lateinit var connectionKeeper: com.droiddeck.launcher.gameport.core.sync.ConnectionKeeper
    @Inject lateinit var verdictSender: com.droiddeck.launcher.gameport.core.sync.VerdictSender
    @Inject lateinit var controllerFeedbackSender: com.droiddeck.launcher.gameport.core.sync.ControllerFeedbackSender
    @Inject lateinit var reportSender: com.droiddeck.launcher.gameport.core.sync.ReportSender
    @Inject lateinit var compat: com.droiddeck.launcher.gameport.core.sync.CompatRepository
    @Inject lateinit var gameDefaults: com.droiddeck.launcher.gameport.core.settings.GameDefaults
    @Inject lateinit var verdictAsker: com.droiddeck.launcher.gameport.core.sync.VerdictAsker
    @Inject lateinit var expansionVerifier: com.droiddeck.launcher.gameport.core.sync.ExpansionVerifier
    @Inject lateinit var library: com.droiddeck.launcher.gameport.core.steam.SteamLibraryRepository

    override fun onCreate() {
        super.onCreate()
        // A headset stops GamePort when a game is left, which removes its notifications: the achievements not yet removed come back.
        achievements.restore()
        // Achievements waiting to be added to the Steam account are sent as soon as Steam can be reached.
        steamAchievements.start()
        // Saves of a game played without a connection are sent once Steam can be reached again.
        saveCatchUp.start()
        // Quitting GamePort closes its connection to Steam too (see [ConnectionKeeper]).
        connectionKeeper.start()
        // The answers the player gave about games are sent to the relay of the project (if they chose to share them).
        verdictSender.start()
        // What the player says about the controls of a game goes the same way.
        controllerFeedbackSender.start()
        reportSender.start()
        // What the players say about the games is read when GamePort starts (and when a page opens, if what is kept is old).
        compat.start()
        // What the developer's console says about the games (passthrough, launch arguments) is read when GamePort starts, and again when it comes back to the screen.
        gameDefaults.start()
        // The end of a game is also seen from the follow-up of the time played, for a game the system kills without it saying so.
        verdictAsker.start()
        // A game killed while GamePort was not looking (a minute or a day ago) is found out now.
        verdictAsker.checkRuns()
        // The games that may be missing their large files are asked whether they are, once Steam can be reached.
        expansionVerifier.start()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                connectionKeeper.screenShown()
                verdictAsker.checkRuns()
                // Back in front: Steam is asked what changed in the library (new games, a game that got an Android build). At most once a minute.
                library.refreshLibrary(manual = false)
                gameDefaults.start()
            }
            override fun onActivityStopped(activity: android.app.Activity) {}
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = connectionKeeper.screenOpened()
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) = connectionKeeper.screenClosed()
        })
    }
}
