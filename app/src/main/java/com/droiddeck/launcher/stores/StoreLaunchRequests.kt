package com.droiddeck.launcher.stores

import android.content.Context
import android.os.FileObserver
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File
import org.json.JSONObject

object StoreLaunchRequests {
    private const val TAG = "StoreLaunchRequests"
    private val lock = Any()
    private var observer: FileObserver? = null

    @Volatile var lastLaunched: Pair<Store, String>? = null

    fun dir(context: Context) = File(LinuxRuntime.sessionRoot(context), "stores")

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            observer?.stopWatching()
            val root = dir(app)
            root.deleteRecursively()
            lastLaunched = null
            val req = File(root, "req").apply { mkdirs() }
            File(root, "resp").mkdirs()
            @Suppress("DEPRECATION")
            observer = object : FileObserver(req.path, MOVED_TO or CLOSE_WRITE) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null || !path.endsWith(".json")) return
                    val file = File(req, path)
                    Thread({ answer(app, file) }, "store-launch-request").start()
                }
            }.also { it.startWatching() }
        }
    }

    fun stop() {
        com.droiddeck.launcher.stores.xbox.XboxRuntime.stop()
        com.droiddeck.launcher.stores.ea.EaLsx.stop()
        synchronized(lock) {
            observer?.stopWatching()
            observer = null
        }
    }

    private fun answer(app: Context, file: File) {
        val resp = File(dir(app), "resp").apply { mkdirs() }
        val rid = file.name.removeSuffix(".json")
        val taken = File(resp, "$rid.taken")
        val writing = File(resp, "$rid.writing")
        if (!file.renameTo(taken)) return
        val request = try {
            JSONObject(taken.readText())
        } catch (e: Exception) {
            taken.delete()
            return
        }
        val claim = { taken.renameTo(writing) }
        val reply = handle(app, request, claim)
        try {
            val tmp = File(resp, file.name + ".tmp")
            tmp.writeText(reply.toString())
            tmp.renameTo(File(resp, file.name))
        } catch (e: Exception) {
            Log.w(TAG, "could not answer ${file.name}: ${e.message}")
        } finally {
            taken.delete()
            writing.delete()
        }
    }

    internal fun handle(app: Context, request: JSONObject, claim: () -> Boolean = { true }): JSONObject = when (request.optString("op")) {
            "xbox-released" -> {
                com.droiddeck.launcher.stores.xbox.XboxRuntime.released(request.optString("lease"))
                JSONObject().put("ok", true)
            }
            "xbox-renew" -> JSONObject().put("ok", com.droiddeck.launcher.stores.xbox.XboxRuntime.renew(app, request.optString("id"), request.optString("lease")))
            "xbox-prepare" -> runCatching { com.droiddeck.launcher.stores.xbox.XboxRuntime.prepare(app, request.getString("id")) }
                .getOrElse {
                    StoresState.logLine("Xbox: launch prepare failed (${it.javaClass.simpleName}: ${it.message})")
                    JSONObject().put("ok", false).put("reason", reasonFor(it))
                }
            "ea-prepare" -> runCatching { lastLaunched = Store.EA to request.optString("id"); com.droiddeck.launcher.stores.ea.EaLaunch.prepare(app, request) }
                .getOrElse { JSONObject().put("ok", false).put("reason", "error-" + it.javaClass.simpleName) }
            "ea-launcher" -> runCatching { com.droiddeck.launcher.stores.ea.EaLaunch.launcher(app, request) }
                .getOrElse { JSONObject().put("ok", false).put("reason", "error-" + it.javaClass.simpleName) }
            "ea-signed-in" -> JSONObject().put("ok", true).put("signedIn", com.droiddeck.launcher.stores.ea.EaAuth.signedIn(app))
            "ea-exited" -> {
                com.droiddeck.launcher.stores.ea.EaLsx.stop(request.optString("id"))
                JSONObject().put("ok", true)
            }
            "gog-achievements" -> runCatching { com.droiddeck.launcher.stores.gog.GogComet.prepare(app, request.optString("id")) }
                .getOrElse { JSONObject().put("ok", false).put("ready", false).put("reason", "service-unavailable") }
            "epic-code" -> {
                val id = request.optString("id")
                if (id.isEmpty()) JSONObject().put("ok", false).put("reason", "no-id")
                else {
                    lastLaunched = Store.EPIC to id
                    val code = StoreLaunch.epicCode(app, id, claim = claim)
                    JSONObject().put("ok", true).put("code", code.written).put("reason", code.reason)
                }
            }
            "rockstar-launch" -> runCatching {
                lastLaunched = Store.ROCKSTAR to request.optString("id")
                com.droiddeck.launcher.stores.rockstar.RockstarLaunch.prepare(app, request.optString("id"))
            }.getOrElse { JSONObject().put("ok", false).put("reason", "error-" + it.javaClass.simpleName) }
            "rockstar-sdk" -> runCatching { com.droiddeck.launcher.stores.rockstar.RockstarLaunch.sdkInstaller(app, request.optString("id")) }
                .getOrElse { JSONObject().put("ok", false).put("reason", "error-" + it.javaClass.simpleName) }
            "store-service" -> runCatching {
                val root = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app)
                if (com.droiddeck.launcher.session.SessionFiles.awaitStoreService(app, request.optString("store"), root)) JSONObject().put("ok", true)
                else JSONObject().put("ok", false).put("reason", "service-unavailable")
            }.getOrElse { JSONObject().put("ok", false).put("reason", "error-" + it.javaClass.simpleName) }
            "rockstar-exited" -> {
                if (lastLaunched == (Store.ROCKSTAR to request.optString("id"))) lastLaunched = null
                JSONObject().put("ok", true)
            }
            "ubisoft-launch" -> {
                val id = request.optString("id")
                if (id.isEmpty()) JSONObject().put("ok", false).put("reason", "no-id")
                else {
                    lastLaunched = Store.UBISOFT to id
                    runCatching { com.droiddeck.launcher.stores.ubisoft.UbisoftLaunch.prepare(app, id) }
                        .getOrElse { JSONObject().put("ok", false).put("reason", it.javaClass.simpleName) }
                }
            }
            "battlenet-launch" -> {
                val id = request.optString("id")
                if (id.isEmpty()) JSONObject().put("ok", false).put("reason", "no-id")
                else {
                    lastLaunched = Store.BATTLENET to id
                    runCatching { com.droiddeck.launcher.stores.battlenet.BattleNetLaunch.prepare(app, request) }
                        .getOrElse { JSONObject().put("ok", false).put("reason", it.javaClass.simpleName) }
                }
            }
            "cloud-down" -> {
                val store = Store.byId(request.optString("store"))
                val id = request.optString("id")
                val steam = request.optJSONObject("steam")
                if (store == null || id.isEmpty()) JSONObject().put("ok", false).put("reason", "no-game")
                else if (store == Store.EA && steam != null)
                    CloudSaves.steamDownload(app, id, steam, claim).let { JSONObject().put("ok", it.ok).put("result", it.result).put("files", it.files).put("reason", it.reason) }
                else {
                    lastLaunched = store to id
                    CloudSaves.markDirty(app, store, id)
                    CloudSaves.downloadOrDefer(app, store, id, claim).let { JSONObject().put("ok", it.ok).put("result", it.result).put("files", it.files).put("reason", it.reason) }
                }
            }
            "cloud-up" -> {
                val store = Store.byId(request.optString("store"))
                val id = request.optString("id")
                val steam = request.optJSONObject("steam")
                if (store == Store.EA && id.isNotEmpty() && steam != null) Thread({ CloudSaves.steamUpload(app, id, steam) }, "cloud-up").start()
                else if (store != null && id.isNotEmpty()) Thread({ CloudSaves.uploadDirty(app, store, id, "exit") }, "cloud-up").start()
                JSONObject().put("ok", true)
            }
            "open-url" -> {
                val url = request.optString("url")
                if (!(url.startsWith("https://") || url.startsWith("http://"))) JSONObject().put("ok", false).put("reason", "not-http")
                else if (runCatching { com.droiddeck.launcher.stores.epic.EpicClient.activate(app, url) }.getOrDefault(false)) JSONObject().put("ok", true)
                else try {
                    com.droiddeck.launcher.session.SessionState.openPage(android.os.SystemClock.uptimeMillis()) {
                        app.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    com.droiddeck.launcher.session.SessionService.holdForBrowserHandoff(app)
                    Log.i(TAG, "open-url: " + StoreLog.redactUrl(url))
                    JSONObject().put("ok", true)
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("reason", e.javaClass.simpleName)
                }
            }
            "epic-sign-in" -> {
                val url = request.optString("url")
                try {
                    if (com.droiddeck.launcher.stores.epic.EpicClient.signIn(app, url, request.optBoolean("auto"))) JSONObject().put("ok", true)
                    else JSONObject().put("ok", false).put("reason", "not-sign-in")
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("reason", e.javaClass.simpleName)
                }
            }
            "epic-play-in-steam" -> {
                val id = request.optString("id")
                if (id.isEmpty()) JSONObject().put("ok", false).put("reason", "no-id")
                else try {
                    com.droiddeck.launcher.stores.epic.EpicClient.playInSteam(app, id)
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("reason", e.javaClass.simpleName)
                }
            }
            "steam-run" -> try {
                com.droiddeck.launcher.stores.epic.EpicClient.runSteamGame(app, request.optString("id"))
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("reason", e.javaClass.simpleName)
            }
            "epic-signed-out" -> {
                val signedIn = com.droiddeck.launcher.stores.epic.EpicCredentialStore.isLoggedIn(app)
                if (signedIn) {
                    Log.i(TAG, "the Epic Games Launcher was signed out; signing the Epic store out too")
                    StoresState.signOut(app, Store.EPIC)
                }
                JSONObject().put("ok", true).put("signedOut", signedIn)
            }
            "epic-client-handoff" -> {
                if (com.droiddeck.launcher.stores.epic.EpicClient.canHandOff(app)) JSONObject().put("ok", true)
                else JSONObject().put("ok", false).put("reason", "no-account")
            }
            else -> JSONObject().put("ok", false).put("reason", "unknown-op")
        }

    /// What the guest prints when a launch is refused.
    ///
    /// The message is the only thing that separates a stale sign-in from a title
    /// that is not installed, so it is kept, minus anything that could carry a
    /// device path or a token: segments looking like a path are dropped and the
    /// rest is folded to plain text.
    internal fun reasonFor(error: Throwable): String {
        val text = error.message.orEmpty()
            .split(' ')
            .filterNot { it.contains('/') || it.startsWith("http") }
            .joinToString(" ")
            .filter { it.isLetterOrDigit() || it in " .,:;_-()'" }
            .trim()
            .take(160)
        return if (text.isEmpty()) "Xbox account service is unavailable. Sign in again and retry." else text
    }
}
