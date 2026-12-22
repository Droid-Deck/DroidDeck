package com.droiddeck.launcher.store

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.UserAppShortcuts
import com.droiddeck.launcher.runtime.UserApps
import com.droiddeck.launcher.session.SessionState

object UserAppsState {
    private val main = Handler(Looper.getMainLooper())

    var items by mutableStateOf<List<UserApps.App>>(emptyList())
        private set
    var working by mutableStateOf<String?>(null)
        private set
    /** The app whose files [working] changes, if it is one app's. */
    var workingKey by mutableStateOf<String?>(null)
        private set
    var stage by mutableStateOf<String?>(null)
        private set
    var percent by mutableStateOf(-1)
        private set
    var lastError by mutableStateOf<String?>(null)
        private set
    var checking by mutableStateOf<String?>(null)
        private set
    var updates by mutableStateOf<Map<String, UserApps.UpdateCheck>>(emptyMap())
        private set
    var migrationAsk by mutableStateOf<Pair<UserApps.App, () -> Unit>?>(null)
        private set
    // the activity whose launch [migrationAsk] continues
    private var askOwner: Any? = null
    // the launch that waits for [working] to end
    private var waitingLaunch: (() -> Unit)? = null
    private var listing = 0
    // the check whose result is still wanted
    private var check: Any? = null
    private val migrationAsked = mutableSetOf<String>()

    fun refresh(context: Context) {
        val app = context.applicationContext
        val seq = ++listing
        Thread({
            val list = runCatching { UserApps.list(app) }.getOrDefault(emptyList())
            main.post { if (seq == listing) items = list }
        }, "user-apps-list").start()
    }

    fun add(context: Context, request: UserApps.Request, label: String) =
        run(context, label, R.string.user_apps_added) { app, progress -> UserApps.add(app, request, progress) }

    fun remove(context: Context, target: UserApps.App) {
        // another app may be given this one's key
        forgetCheck(target.key)
        run(context, target.name, R.string.user_apps_removed, key = target.key) { app, progress ->
            UserApps.remove(app, target, { UserAppShortcuts.disable(app, target) }, progress)
        }
    }

    /** Drops what a check found for [key], and a check that still runs: it was of the release before. */
    internal fun forgetCheck(key: String) {
        updates = updates - key
        if (checking != key) return
        checking = null
        check = null
    }

    fun edit(context: Context, target: UserApps.App, name: String, icon: String?, fex: String? = null) =
        run(context, name, R.string.user_apps_saved, key = target.key) { app, _ -> UserApps.edit(app, target, name, icon, fex) }

    /**
     * Runs [launch] at once, or after asking a single time whether to migrate an import from before images
     * were kept. Not while the app's own files are being changed: a launch that waits for that is replaced by this one.
     * True when [launch] is still to come.
     */
    fun launch(context: Context, target: UserApps.App, launch: () -> Unit): Boolean {
        if (workingKey == target.key) {
            if (waitingLaunch == null) {
                Toast.makeText(context, context.getString(R.string.add_app_busy, target.name), Toast.LENGTH_LONG).show()
                return false
            }
            waitingLaunch = launch
            return true
        }
        val asks = target.migratable && !target.migrateAsked && !SessionState.running
        val asking = migrationAsk?.first
        if (asks && asking != null) {
            Toast.makeText(context, context.getString(R.string.add_app_busy, asking.name), Toast.LENGTH_LONG).show()
            return false
        }
        // a migration unpacks the app again, which a running session may still be loading files from
        if (!asks || !migrationAsked.add(target.key)) {
            launch()
            return false
        }
        askOwner = context
        migrationAsk = target to launch
        return true
    }

    /** [owner] is going away with the launch the question would continue: it is asked again at the next launch. */
    fun dropMigrationAsk(owner: Any) {
        if (askOwner !== owner) return
        migrationAsk?.let { migrationAsked.remove(it.first.key) }
        migrationAsk = null
        askOwner = null
    }

    fun answerMigration(context: Context, migrate: Boolean) {
        val (target, launch) = migrationAsk ?: return
        migrationAsk = null
        askOwner = null
        if (migrate && (working != null || SessionState.running)) {
            // asked again at the next launch
            migrationAsked.remove(target.key)
            launch()
            return
        }
        if (migrate) {
            // not marked: one that fails, or that the end of the process stops, is asked about again
            migrate(context, target, launch)
            return
        }
        val app = context.applicationContext
        Thread({ UserApps.markMigrationAsked(app, target) }, "user-apps-asked").start()
        launch()
    }

    internal var migration: (Context, UserApps.App, (String, Int) -> Unit) -> String? = UserApps::migrate

    fun migrate(context: Context, target: UserApps.App, then: (() -> Unit)? = null) =
        run(context, target.name, R.string.user_apps_migrated, then, target.key) { app, progress ->
            var problem: String? = ""
            try {
                migration(app, target, progress).also { problem = it }
            } finally {
                main.post { if (problem == null) forgetCheck(target.key) else migrationAsked.remove(target.key) }
            }
        }

    fun checkUpdate(context: Context, target: UserApps.App) {
        if (checking != null || workingKey == target.key) return
        val app = context.applicationContext
        val current = Any()
        check = current
        checking = target.key
        updates = updates - target.key
        Thread({
            val result = try {
                UserApps.checkUpdate(app, target)
            } catch (e: Exception) {
                UserApps.UpdateCheck.Failed(e.message ?: e.toString())
            }
            main.post {
                if (check !== current) return@post
                check = null
                checking = null
                updates = updates + (target.key to result)
                // a check can adopt the release an app updated itself to, which changes the version shown
                if (result is UserApps.UpdateCheck.Current) refresh(app)
            }
        }, "user-apps-check").start()
    }

    fun update(context: Context, target: UserApps.App, release: UserApps.Release) =
        run(context, target.name, R.string.user_apps_updated, key = target.key) { app, progress ->
            try {
                UserApps.update(app, target, release, onProgress = progress).also { if (it == null) main.post { forgetCheck(target.key) } }
            } catch (e: UserApps.OtherRelease) {
                main.post { updates = updates + (target.key to e.found) }
                app.getString(R.string.store_update_available_prefix, e.found.release.tag)
            }
        }

    private fun run(
        context: Context, label: String, done: Int, then: (() -> Unit)? = null, key: String? = null,
        work: (Context, (String, Int) -> Unit) -> String?,
    ) {
        if (working != null) return
        val app = context.applicationContext
        working = label; workingKey = key; stage = null; percent = -1; lastError = null
        waitingLaunch = then
        Thread({
            val problem = try {
                work(app) { s, p -> main.post { stage = s; percent = p } }
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            main.post {
                working = null; workingKey = null; stage = null; percent = -1
                lastError = problem?.let { "$label: $it" }
                if (problem == null) Toast.makeText(app, app.getString(done, label), Toast.LENGTH_SHORT).show()
                waitingLaunch.also { waitingLaunch = null }?.invoke()
                refresh(app)
                StoreState.refresh(app)
            }
        }, "user-apps-work").start()
    }
}
