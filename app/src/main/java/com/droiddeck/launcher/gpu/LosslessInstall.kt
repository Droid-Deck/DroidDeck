package com.droiddeck.launcher.gpu

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.download.DownloadEntry
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadState
import com.droiddeck.launcher.stores.steam.SteamClient
import com.droiddeck.launcher.stores.steam.SteamStore
import org.json.JSONObject

/** Installs the user's own Lossless Scaling from their Steam library, so LSFG can read its Lossless.dll. */
object LosslessInstall {
    const val APP_ID = 993090
    private const val TAG = "LosslessInstall"
    private const val NAME = "Lossless Scaling"
    private const val WIZARD_WAIT_MS = 2 * 60_000L
    private const val RETRY_MS = 5 * 60_000L
    private const val POLL_MS = 4_000L
    private const val EVAL_TIMEOUT_MS = 15_000L

    private const val BUSY_RETRY_MS = 30_000L
    private const val STARTED = -1L
    private const val PREFS = "lossless_install"
    private const val KEY_DECLINED = "declined"

    @Volatile private var askedAt = 0L
    @Volatile private var holdUntil = 0L
    @Volatile private var watcher: Thread? = null

    /** Counts the installs started here, so a watcher ends only the one whose end it saw. */
    @Volatile private var generation = 0

    /**
     * An install is started here once per run of the app, so one that failed (no room, no network) is not retried in
     * a loop; the next run tries again. One the user cancelled stays cancelled, see [declined].
     */
    @Volatile private var attempted = false

    internal enum class Answer { ASKED, INSTALLED, NOT_OWNED, UNKNOWN }

    fun installing(context: Context): Boolean = queued() || clientInstalling(context)

    /** Until Steam writes the app manifest, only the wizard's own wait tells an asked install from a cancelled one. */
    private fun clientInstalling(context: Context): Boolean {
        if (askedAt == 0L || !SessionState.running) return false
        return SystemClock.elapsedRealtime() - askedAt < WIZARD_WAIT_MS || Lossless.steamInstallPending(context)
    }

    private fun download() = DownloadQueue.entry(SteamStore.key(APP_ID))

    private fun queued(): Boolean = download()?.isActive == true

    /** The cancelled download the user overrode by picking LSFG, so it does not count as declining again. */
    @Volatile private var overridden: DownloadEntry? = null

    private fun cancelled(): Boolean = download()?.let { it.state == DownloadState.CANCELLED && it !== overridden } == true

    /** The user cancelled an install of Lossless Scaling; nothing installs it by itself again until it is installed. */
    private fun declined(context: Context) = prefs(context).getBoolean(KEY_DECLINED, false)

    private fun setDeclined(context: Context, declined: Boolean) {
        if (declined(context) != declined) prefs(context).edit().putBoolean(KEY_DECLINED, declined).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Starts an install when Lossless Scaling is missing: through the running Steam client, or with the Steam store
     * engine while no session can run the client. Reaches the client or the network; call off the main thread.
     * [userAsked] is the user picking LSFG: it tries again even after a failed or cancelled install, and lets the store
     * engine check the library when this device has not seen the user own it. Returns whether an install is under way.
     */
    @Synchronized
    fun request(context: Context, userAsked: Boolean = false): Boolean {
        val app = context.applicationContext
        // A user who closed the install wizard can open it again before its wait runs out.
        if (if (userAsked) queued() || Lossless.steamInstallPending(app) else installing(app)) return true
        if (Lossless.sync(app) == LsfgNative.STATUS_OK) {
            setDeclined(app, false)
            return false
        }
        if (userAsked) {
            overridden = download()?.takeIf { it.state == DownloadState.CANCELLED }
            setDeclined(app, false)
            attempted = false
            holdUntil = 0L
        } else if (cancelled()) {
            setDeclined(app, true)
        }
        if (attempted || declined(app) || SystemClock.elapsedRealtime() < holdUntil) return false
        val wait = when {
            clientRunning() -> askClient(app)
            !SteamClient.clientMayRun() && (Lossless.owned(app) || userAsked) -> queueDownload(app)
            else -> 0L
        }
        holdUntil = if (wait > 0) SystemClock.elapsedRealtime() + wait else 0L
        if (wait == STARTED) {
            generation++
            watch(app)
        }
        return wait == STARTED
    }

    private fun clientRunning(): Boolean =
        SessionState.running && SessionState.mode == SessionService.MODE_STEAM && !SessionState.stopRequested && !SessionState.suspended

    /** [STARTED], or how long to wait before asking again. */
    private fun askClient(app: Context): Long {
        val answer = try {
            AgentGuest.steamEval(app, script(Lossless.owned(app)), EVAL_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "client: ${e.javaClass.simpleName}: ${e.message}")
            return BUSY_RETRY_MS
        }
        return when (parse(answer)) {
            Answer.ASKED -> {
                Log.i(TAG, "asked the Steam client to install $NAME")
                askedAt = SystemClock.elapsedRealtime()
                attempted = true
                STARTED
            }
            Answer.INSTALLED -> {
                Log.i(TAG, "the Steam client lists $NAME as installed")
                Lossless.sync(app)
                RETRY_MS
            }
            Answer.NOT_OWNED -> { Log.i(TAG, "$NAME is not in this Steam library"); RETRY_MS }
            Answer.UNKNOWN -> { Log.w(TAG, "client could not install $NAME yet: $answer"); BUSY_RETRY_MS }
        }
    }

    internal fun parse(answer: JSONObject): Answer {
        if (!answer.optBoolean("ok")) return Answer.UNKNOWN
        return when (answer.opt("value")?.toString()) {
            "asked" -> Answer.ASKED
            "installed" -> Answer.INSTALLED
            "not_owned" -> Answer.NOT_OWNED
            else -> Answer.UNKNOWN
        }
    }

    /**
     * The install wizard's confirmation step (state 7) is answered only for an install asked here in the last two minutes.
     * An app overview's `installed` is true while any of the account's Steam clients has the app; only
     * `local_per_client_data` describes this one.
     */
    internal fun script(owned: Boolean): String = """
        (() => {
          const id = $APP_ID;
          const store = globalThis.appStore, installs = SteamClient.Installs;
          if (typeof store?.GetAppOverviewByAppID !== 'function' || !store.m_bIsInitialized ||
              typeof installs?.OpenInstallWizard !== 'function' || typeof installs?.RegisterForShowInstallWizard !== 'function' ||
              typeof installs?.ContinueInstall !== 'function') return 'unknown';
          const app = store.GetAppOverviewByAppID(id);
          if (!app && !$owned) return 'not_owned';
          if (app?.local_per_client_data?.installed === true) return 'installed';
          let self = window.__droiddeckLossless;
          if (!self) {
            self = window.__droiddeckLossless = { asked: 0 };
            installs.RegisterForShowInstallWizard((state) => {
              if (Number(state?.currentAppID) === id && state?.eInstallState === 7 && Date.now() - self.asked < 120000) {
                self.asked = 0;
                installs.ContinueInstall();
              }
            });
          }
          self.asked = Date.now();
          installs.OpenInstallWizard([id], "0");
          return 'asked';
        })()
    """.trimIndent()

    /** [STARTED], or how long to wait before trying again. */
    private fun queueDownload(app: Context): Long {
        val targets = runCatching { SteamClient.destinations(app).targets }.getOrDefault(emptyList())
        val target = targets.firstOrNull { it.library.main } ?: targets.firstOrNull() ?: run {
            Log.w(TAG, "no Steam library to install $NAME into")
            return RETRY_MS
        }
        val (plan, answer) = runCatching { SteamStore.plan(app, APP_ID) }.getOrElse {
            Log.w(TAG, "could not plan $NAME: ${it.javaClass.simpleName}: ${it.message}")
            return BUSY_RETRY_MS
        }
        if (plan == null) {
            Log.w(TAG, "Steam would not plan $NAME: ${answer.optString("error")}")
            return RETRY_MS
        }
        val item = CatalogItem(
            Store.STEAM, APP_ID.toString(), NAME,
            imageUrl = "https://cdn.cloudflare.steamstatic.com/steam/apps/$APP_ID/header.jpg",
            storeUrl = "https://store.steampowered.com/app/$APP_ID/", owned = true,
        )
        SteamStore.install(app, item, target)
        attempted = true
        // The store records a download it refuses, such as one without room, as failed in Downloads.
        if (!queued()) {
            Log.w(TAG, "the Steam store did not queue $NAME")
            return RETRY_MS
        }
        Log.i(TAG, "queued $NAME for ${target.label}")
        return STARTED
    }

    /** Prepares LSFG as soon as the files land, whether or not a menu is open, for as long as the install lasts. */
    private fun watch(app: Context) {
        if (watcher != null) return
        watcher = Thread({
            var seen = -1
            var throughClient = false
            var steamStarted = false
            while (true) {
                if (seen != generation) {
                    seen = generation
                    throughClient = askedAt != 0L
                    steamStarted = false
                }
                try {
                    Thread.sleep(POLL_MS)
                } catch (e: InterruptedException) {
                    if (finish(seen) { askedAt = 0L }) break else continue
                }
                val busy = installing(app)
                steamStarted = steamStarted || Lossless.steamInstallPending(app)
                if (Lossless.sync(app) == LsfgNative.STATUS_OK) {
                    Log.i(TAG, "$NAME installed; LSFG is ready")
                    synchronized(this) { askedAt = 0L; watcher = null }
                    break
                }
                if (busy) continue
                // Steam writes the app manifest once its install wizard is accepted, so none means it was closed.
                val userCancelled = cancelled() || (throughClient && !steamStarted)
                val ended = finish(seen) {
                    if (userCancelled) setDeclined(app, true)
                    Log.i(TAG, "the install of $NAME ended without it" + if (userCancelled) " (cancelled)" else "")
                    askedAt = 0L
                }
                if (ended) break
            }
        }, "lossless-install").apply { isDaemon = true; start() }
    }

    /** Ends the watch with [end] unless an install started after [seen], which the same watcher then follows. */
    @Synchronized
    private fun finish(seen: Int, end: () -> Unit): Boolean {
        if (seen != generation) return false
        end()
        watcher = null
        return true
    }
}
