package com.droiddeck.launcher.gameport

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle

// What GamePort's own Application did at start-up, run once and only after the player has opened the GamePort tab: nothing
// here may sign in to Steam for someone who never uses it, since a second connection of the account would take the Steam
// client's session.
object GamePortStartup {
    private const val PREFS = "gameport"
    private const val USED = "used"
    @Volatile private var started = false

    fun inUse(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(USED, false)

    // The player opened the tab: from now on GamePort's services start with DroidDeck.
    fun markUsed(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(USED, true).apply()
        // First use: the window showing the tab was created before the callbacks below were registered, so count it here, or the
        // connection keeper takes the app for closed and stops every download five seconds later.
        if (start(context)) activityOf(context)?.let { GamePortGraph.connectionKeeper.screenOpened() }
    }

    private fun activityOf(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    // Called when the app starts, and when the tab is first opened. True when this call started the services.
    fun start(context: Context): Boolean {
        val app = context.applicationContext as Application
        GamePortGraph.init(app)
        if (!inUse(app)) return false
        synchronized(this) {
            if (started) return false
            started = true
        }
        val g = GamePortGraph
        g.achievementNotifier.restore()
        g.steamAchievementSync.start()
        g.saveCatchUp.start()
        g.connectionKeeper.start()
        g.verdictSender.start()
        g.controllerFeedbackSender.start()
        g.reportSender.start()
        g.compatRepository.start()
        g.gameDefaults.start()
        g.verdictAsker.start()
        g.verdictAsker.checkRuns()
        g.expansionVerifier.start()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                g.connectionKeeper.screenShown()
                g.verdictAsker.checkRuns()
                g.steamLibraryRepository.refreshLibrary(manual = false)
                g.gameDefaults.start()
            }
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = g.connectionKeeper.screenOpened()
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) = g.connectionKeeper.screenClosed()
        })
        return true
    }
}
