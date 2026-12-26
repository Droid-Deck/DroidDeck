package com.droiddeck.launcher.stores

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.ea.EaAuth
import com.droiddeck.launcher.stores.ea.EaCloud
import com.droiddeck.launcher.stores.ea.EaLibrary
import com.droiddeck.launcher.stores.ea.EaPrefs
import com.droiddeck.launcher.stores.ea.EaSaveRules
import com.droiddeck.launcher.stores.epic.EpicApiClient
import com.droiddeck.launcher.stores.epic.EpicCredentialStore
import com.droiddeck.launcher.stores.epic.EpicPrefs
import com.droiddeck.launcher.stores.epic.EpicSaveRules
import com.droiddeck.launcher.stores.gog.GogAuth
import com.droiddeck.launcher.stores.gog.GogPrefs
import com.droiddeck.launcher.stores.ubisoft.UbisoftAuth
import com.droiddeck.launcher.stores.ubisoft.UbisoftCloud
import com.droiddeck.launcher.stores.ubisoft.UbisoftCloudTransport
import com.droiddeck.launcher.stores.ubisoft.UbisoftConnect
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.json.JSONObject
import org.json.JSONTokener

object CloudSaves {
    private const val TAG = "CloudSaves"
    private const val BACKUPS = 3
    private const val PARALLEL = 6
    private const val CLOUD_LAYOUT = 2
    internal const val MANIFEST_MODE_REASON = "manifest-mode"
    private const val MAX_JSON_MANIFEST_PROBE = 4 * 1024 * 1024

    private val EPIC_CLOUD_ATTRS = listOf("CloudSaveFolder", "CloudIncludeList", "CloudExcludeList")
    private val EPIC_FILTER_ATTRS = listOf("CloudIncludeList", "CloudExcludeList")
    private val EPIC_MANIFEST_MAGIC = byteArrayOf(0x0c, 0xc0.toByte(), 0xbe.toByte(), 0x44)
    private val EPIC_CHUNK_MAGIC = byteArrayOf(0xa2.toByte(), 0x3a, 0xfe.toByte(), 0xb1.toByte())
    private val syncLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val activeLaunchSessions = ConcurrentHashMap<String, String>()
    private val notifiedManifestSessions = ConcurrentHashMap<String, String>()

    internal var manifestToast: (Context, String) -> Unit = { ctx, text ->
        StoresState.post { android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_LONG).show() }
    }

    internal fun syncLock(store: Store, id: String): ReentrantLock = syncLocks.computeIfAbsent("${store.id}:$id") { ReentrantLock() }

    internal fun epicManifestScope(id: String, accountId: String, dir: File): String {
        val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        return "$id:${md5("$accountId\n$canon".toByteArray()).take(12)}"
    }

    private fun epicManifestKey(id: String, accountId: String, dir: File): String =
        "cloud_epic_manifest_${epicManifestScope(id, accountId, dir)}"

    internal fun isEpicManifestMode(context: Context, id: String, accountId: String, dir: File): Boolean =
        prefs(context, Store.EPIC).getBoolean(epicManifestKey(id, accountId, dir), false)

    internal fun setEpicManifestMode(context: Context, id: String, accountId: String, dir: File, active: Boolean) {
        if (accountId.isEmpty()) return
        val editor = prefs(context, Store.EPIC).edit()
        val key = epicManifestKey(id, accountId, dir)
        if (active) editor.putBoolean(key, true) else editor.remove(key)
        editor.apply()
    }

    internal fun resetManifestNotificationsForTest() {
        activeLaunchSessions.clear()
        notifiedManifestSessions.clear()
    }

    private fun notifyManifestMode(context: Context, store: Store, id: String, session: String) {
        val key = "${store.id}:$id"
        if (notifiedManifestSessions.put(key, session) == session) return
        manifestToast(context.applicationContext, context.getString(com.droiddeck.launcher.R.string.cloud_manifest_mode))
    }

    class Result(val result: String, val files: Int, val bytes: Long, val reason: String, val conflicts: Int = 0, val detail: String = "") {
        val ok: Boolean get() = result != "failed"
        val line: String get() = "result=$result files=$files bytes=$bytes reason=$reason" +
            (if (conflicts > 0) " conflicts=$conflicts" else "") +
            if (detail.isNotEmpty()) " detail=\"$detail\"" else ""
    }

    class Status(val supported: Boolean, val folder: File?, val lastSync: Long, val reason: String, val conflicts: List<String> = emptyList(), val signedIn: Boolean = true)

    private fun game(context: Context, store: Store, id: String, anyState: Boolean = false): Pair<File, StoreGameSidecar>? {
        fun match(f: File) = StoreGameSidecar.read(f)?.takeIf { it.store == store && it.id == id && (anyState || it.isInstalled) }?.let { f to it }
        return StoreInstallRoot.gameFolders(context).firstNotNullOfOrNull(::match)
            ?: if (store != Store.UBISOFT) null
            else com.droiddeck.launcher.session.SessionPrefs.storeGameFolder(context, "${store.id}:$id")?.let { match(File(it)) }
    }

    fun supports(store: Store?): Boolean = store == Store.GOG || store == Store.EPIC || store == Store.EA || store == Store.UBISOFT

    fun prefix(context: Context, folder: File): File? {
        val appId = AddedGames.scan(context).firstOrNull { it.folder.absolutePath == folder.absolutePath }?.appId ?: return null
        return Library.protonPrefix(context, appId and 0xFFFFFFFFL)
    }

    private fun prefs(context: Context, store: Store) = when (store) {
        Store.GOG -> GogPrefs.get(context)
        Store.EA -> EaPrefs.get(context)
        else -> EpicPrefs.get(context)
    }

    /** The macOS build saves elsewhere and may have other files, so its sync state is its own. */
    private fun stateId(id: String, sidecar: StoreGameSidecar?): String = if (sidecar?.isMac == true) "$id@mac" else id

    private fun macHome(context: Context, folder: File): File? {
        val game = AddedGames.scan(context).firstOrNull { it.folder.absolutePath == folder.absolutePath } ?: return null
        return Library.compatdata(context, game.appId and 0xFFFFFFFFL)?.let { File(it, "machlator/home") }
    }

    fun lastSync(context: Context, store: Store, id: String): Long = prefs(context, store).getLong("cloud_sync_$id", 0L)

    private fun markSynced(context: Context, store: Store, id: String) = prefs(context, store).edit().putLong("cloud_sync_$id", System.currentTimeMillis()).apply()


    private const val TEMPLATE_NONE = "none"
    private const val UBISOFT_TEMPLATE = "ubisoft"
    internal const val TEMPLATE_NONE_TTL_MS = 24 * 60 * 60 * 1000L

    internal fun noneTemplateIsCurrent(storedAtMs: Long, nowMs: Long) =
        storedAtMs > 0L && nowMs - storedAtMs < TEMPLATE_NONE_TTL_MS

    private fun rememberNoCloud(p: SharedPreferences, id: String) {
        p.edit().putString("cloud_template_$id", TEMPLATE_NONE)
            .putLong("cloud_template_at_$id", System.currentTimeMillis()).apply()
    }

    fun template(context: Context, store: Store, gameId: String, folder: File, sidecar: StoreGameSidecar): String? {
        val p = prefs(context, store)
        val id = stateId(gameId, sidecar)
        if (store == Store.EA) eaRules(context, id)?.let { fresh ->
            if (fresh.isEmpty()) rememberNoCloud(p, id) else p.edit().putString("cloud_template_$id", fresh).remove("cloud_template_at_$id").apply()
            return fresh
        }
        var retryNone = false
        if (p.contains("cloud_template_$id")) {
            val cached = p.getString("cloud_template_$id", "") ?: ""
            if (cached == TEMPLATE_NONE) {
                if (noneTemplateIsCurrent(p.getLong("cloud_template_at_$id", 0L), System.currentTimeMillis())) return ""
                retryNone = true
            } else if (cached.isNotEmpty()) {
                if (store == Store.EPIC) refreshEpicFilters(context, p, id, sidecar)
                return cached
            }
        }
        var gogLocation = ""
        val fetched = when (store) {
            Store.GOG -> {
                val config = gogConfig(context, gameId, folder, sidecar.isMac)
                if (config == null) {
                    if (retryNone) { rememberNoCloud(p, id); return "" }
                    return null
                }
                gogLocation = config.name
                config.location
            }
            Store.EPIC -> {
                val token = EpicCredentialStore.getValidAccessToken(context) ?: return null
                val ns = sidecar.extra["namespace"].orEmpty()
                val item = sidecar.extra["catalogItemId"].orEmpty()
                if (ns.isEmpty() || item.isEmpty()) "" else {
                    val attrs = EpicApiClient.getCustomAttributes(token, ns, item, EPIC_CLOUD_ATTRS) ?: return null
                    val folder = attrs["CloudSaveFolder"].orEmpty()
                    if (folder.isNotEmpty()) {
                        p.edit()
                            .putString("cloud_include_$id", attrs["CloudIncludeList"].orEmpty())
                            .putString("cloud_exclude_$id", attrs["CloudExcludeList"].orEmpty())
                            .apply()
                    }
                    folder
                }
            }
            Store.UBISOFT -> UBISOFT_TEMPLATE
            Store.EA -> eaRules(context, id) ?: return null
            Store.AMAZON, Store.ITCH, Store.GAMEJOLT, Store.HUMBLE, Store.XBOX, Store.BATTLENET, Store.ROCKSTAR, Store.STEAM -> ""
        } ?: return null
        p.edit()
            .putString("cloud_template_$id", fetched.ifEmpty { TEMPLATE_NONE })
            .apply {
                if (fetched.isEmpty()) putLong("cloud_template_at_$id", System.currentTimeMillis())
                else remove("cloud_template_at_$id")
                if (store == Store.GOG && gogLocation.isNotEmpty()) putString("cloud_location_$id", gogLocation)
            }
            .apply()
        Log.i(TAG, "cloud ${store.id} $id template ${if (fetched.isEmpty()) "none" else "found"}")
        return fetched
    }

    private fun refreshEpicFilters(context: Context, p: SharedPreferences, id: String, sidecar: StoreGameSidecar) {
        if (p.contains("cloud_include_$id") && p.contains("cloud_exclude_$id")) return
        val token = EpicCredentialStore.getValidAccessToken(context) ?: return
        val ns = sidecar.extra["namespace"].orEmpty()
        val item = sidecar.extra["catalogItemId"].orEmpty()
        if (ns.isEmpty() || item.isEmpty()) return
        val attrs = runCatching { EpicApiClient.getCustomAttributes(token, ns, item, EPIC_FILTER_ATTRS) }.getOrNull() ?: return
        val include = attrs["CloudIncludeList"].orEmpty()
        val exclude = attrs["CloudExcludeList"].orEmpty()
        p.edit()
            .putString("cloud_include_$id", include)
            .putString("cloud_exclude_$id", exclude)
            .apply()
        Log.i(TAG, "cloud epic $id filters $include / $exclude")
    }

    private fun gogClientId(context: Context, id: String, folder: File): String? =
        GogPrefs.get(context).getString("client_id_$id", null)?.ifEmpty { null }
            ?: runCatching { JSONObject((File(folder, "goggame-$id.info").takeIf { it.isFile }
                ?: File(com.droiddeck.launcher.stores.gog.GogMac.installRoot(folder, id), "Contents/Resources/goggame-$id.info")).readText()).optString("clientId").ifEmpty { null } }.getOrNull()

    private class GogConfig(val name: String, val location: String)

    private fun gogConfig(context: Context, id: String, folder: File, mac: Boolean): GogConfig? {
        val clientId = gogClientId(context, id, folder) ?: return GogConfig("", "")
        return try {
            val c = URL("https://remote-config.gog.com/components/galaxy_client/clients/$clientId?component_version=2.0.45").openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 15_000
            c.setRequestProperty("User-Agent", "GOG Galaxy")
            if (c.responseCode !in 200..299) { c.disconnect(); return null }
            val cloud = JSONObject(c.inputStream.bufferedReader().readText()).optJSONObject("content")?.optJSONObject(if (mac) "MacOS" else "Windows")?.optJSONObject("cloudStorage")
            c.disconnect()
            val locations = cloud?.optJSONArray("locations")
            val picked = CloudSavePaths.gogSaveFromRemote(
                enabled = cloud?.optBoolean("enabled", false) == true,
                locations = (0 until (locations?.length() ?: 0)).mapNotNull { i ->
                    locations!!.optJSONObject(i)?.let { it.optString("name") to it.optString("location") }
                },
                clientId = if (mac) "" else clientId,
            )
            if (picked == null) GogConfig("", "") else GogConfig(picked.name, picked.template)
        } catch (e: Exception) {
            Log.w(TAG, "gog remote-config: ${cloudFailureDetail(e)}")
            null
        }
    }

    private fun gogLocationName(context: Context, gameId: String, folder: File, sidecar: StoreGameSidecar): String? {
        val p = GogPrefs.get(context)
        val id = stateId(gameId, sidecar)
        p.getString("cloud_location_$id", null)?.ifEmpty { null }?.let { return it }
        if (p.getString("cloud_template_$id", null)?.let { it.isEmpty() || it == TEMPLATE_NONE } == true) return null
        val config = gogConfig(context, gameId, folder, sidecar.isMac) ?: return null
        if (config.name.isNotEmpty()) p.edit().putString("cloud_location_$id", config.name).apply()
        return config.name.ifEmpty { null }
    }

    private fun saveFolder(context: Context, store: Store, id: String,
        record: Pair<File, StoreGameSidecar>? = game(context, store, id)): Pair<File?, String> {
        val (folder, sidecar) = record ?: return null to "not-installed"
        val template = template(context, store, id, folder, sidecar) ?: return null to "store-unreachable"
        if (template.isEmpty()) return null to "no-cloud-saves"
        if (store == Store.UBISOFT) {
            val user = UbisoftAuth.load(context)?.userId?.takeIf { it.isNotEmpty() } ?: return null to "not-signed-in"
            val product = sidecar.extra["productId"]?.toLongOrNull() ?: return null to "unresolved"
            return File(UbisoftConnect.prefix(context), "pfx/drive_c/users/steamuser/Saved Games/Ubisoft/$user/$product") to "ok"
        }
        if (store == Store.GOG && sidecar.isMac) {
            val home = macHome(context, folder) ?: return null to "no-prefix"
            val dir = CloudSavePaths.gogMac(template, home, com.droiddeck.launcher.stores.gog.GogMac.installRoot(folder, id))
            return dir to (if (dir == null) "unresolved" else "ok")
        }
        val pfx = prefix(context, folder) ?: return null to "no-prefix"
        val dir = when (store) {
            Store.GOG -> CloudSavePaths.gog(template, pfx, folder)
            Store.EPIC -> CloudSavePaths.epic(template, pfx, folder, EpicCredentialStore.load(context)?.accountId.orEmpty(), id)
            Store.EA -> if (sidecar.extra["masterTitleId"].isNullOrEmpty()) null
                else EaSaveRules.parse(template)?.base()?.let(EaSaveRules::template)?.let { CloudSavePaths.gog(it, pfx, folder) }
            Store.AMAZON, Store.ITCH, Store.GAMEJOLT, Store.HUMBLE, Store.XBOX, Store.BATTLENET, Store.UBISOFT, Store.ROCKSTAR, Store.STEAM -> null
        }
        return dir to (if (dir == null) "unresolved" else "ok")
    }

    fun status(context: Context, store: Store, id: String): Status {
        val (dir, reason) = saveFolder(context, store, id)
        val state = stateId(id, game(context, store, id)?.second)
        val effectiveReason = if (store == Store.EPIC && dir != null && reason == "ok") {
            val account = EpicCredentialStore.load(context)?.accountId.orEmpty()
            if (account.isNotEmpty() && isEpicManifestMode(context, id, account, dir)) MANIFEST_MODE_REASON else reason
        } else reason
        return Status(reason != "no-cloud-saves" && reason != "not-installed", dir, lastSync(context, store, state), effectiveReason, conflicts(context, store, state, dir), signedIn(context, store))
    }


    private fun transport(context: Context, store: Store, id: String, folder: File, sidecar: StoreGameSidecar): CloudTransport? = when (store) {
        Store.GOG -> {
            val account = StoreAccounts.read(context, Store.GOG)
            val userId = account?.optString("user_id").orEmpty()
            val galaxy = GogAuth.validToken(context)
            val clientId = gogClientId(context, id, folder)
            if (userId.isEmpty() || galaxy == null || clientId == null) null
            else GogCloud(userId, clientId, gogScopedToken(context, id, clientId) ?: galaxy, gogLocationName(context, id, folder, sidecar), tempDir = context.cacheDir)
        }
        Store.EPIC -> {
            val token = EpicCredentialStore.getValidAccessToken(context)
            val account = EpicCredentialStore.load(context)?.takeIf { it.accessToken == token }?.accountId.orEmpty()
            if (token == null || account.isEmpty()) null else {
                val p = prefs(context, store)
                if (!p.contains("cloud_include_$id") || !p.contains("cloud_exclude_$id")) {
                    throw IOException("Epic cloud save filters are not available yet")
                }
                val rules = EpicSaveRules(p.getString("cloud_include_$id", "").orEmpty(), p.getString("cloud_exclude_$id", "").orEmpty())
                EpicCloud(account, id, token, rules)
            }
        }
        Store.UBISOFT -> {
            val session = UbisoftAuth.current(context)
            val product = sidecar.extra["productId"]?.toLongOrNull()
            if (session == null || product == null) null else UbisoftCloudTransport(UbisoftCloud(session, product), session.userId)
        }
        Store.EA -> {
            val rules = template(context, store, id, folder, sidecar)?.let(EaSaveRules::parse)
            val base = rules?.base()
            val token = EaAuth.accessToken(context)
            val uid = EaAuth.load(context)?.userId.orEmpty()
            val master = sidecar.extra["masterTitleId"].orEmpty()
            if (rules == null || base == null || token == null || uid.isEmpty() || master.isEmpty()) null
            else EaCloud(token, uid, EaCloud.keys(master, sidecar.extra["multiplayerId"].orEmpty()), base, rules, saveFolder(context, store, id, folder to sidecar).first)
        }
        Store.AMAZON, Store.ITCH, Store.GAMEJOLT, Store.HUMBLE, Store.XBOX, Store.BATTLENET, Store.ROCKSTAR, Store.STEAM -> null
    }

    private fun signedIn(context: Context, store: Store): Boolean = when (store) {
        Store.EA -> EaAuth.signedIn(context)
        else -> true
    }

    private fun eaRules(context: Context, id: String): String? {
        val games = EaLibrary.cached(context)
        if (games.isEmpty()) return null
        return games.firstOrNull { it.offerId == id }?.cloudSaves.orEmpty()
    }

    private fun gogScopedToken(context: Context, id: String, clientId: String): String? {
        val secret = GogPrefs.get(context).getString("client_secret_$id", null)?.ifEmpty { null } ?: return null
        return GogAuth.gameToken(context, clientId, secret)?.accessToken
    }


    /** Ubisoft saves belong to an account and product, so their sync state is kept per save folder. */
    internal fun scope(store: Store, id: String, dir: File): String =
        if (store == Store.UBISOFT) "$id:${dir.parentFile?.name.orEmpty()}:${dir.name}" else id

    internal fun baseline(context: Context, store: Store, key: String): Map<String, CloudPlan.Entry>? =
        CloudPlan.fromJson(prefs(context, store).getString("cloud_baseline_$key", null))

    private fun saveBaseline(context: Context, store: Store, key: String, b: Map<String, CloudPlan.Entry>) =
        prefs(context, store).edit().putString("cloud_baseline_$key", CloudPlan.toJson(b)).apply()

    private fun saveState(context: Context, store: Store, key: String, b: Map<String, CloudPlan.Entry>, conflicts: Collection<String>) =
        prefs(context, store).edit()
            .putString("cloud_baseline_$key", CloudPlan.toJson(b))
            .putString("cloud_conflicts_$key", conflicts.joinToString("\n"))
            .apply()

    internal class Migration(val baseline: Map<String, CloudPlan.Entry>, val moved: Int, val cleaned: Int, val failed: Int)

    internal fun migrateNested(dir: File, name: String, base: Map<String, CloudPlan.Entry>): Migration? {
        if (name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) return null
        val nested = File(dir, name)
        if (!nested.isDirectory) return null
        val root = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        if (runCatching { nested.canonicalFile }.getOrNull()?.parentFile != root) return null
        val prefix = "$name/"
        val next = HashMap(base)
        var moved = 0
        var cleaned = 0
        var failed = 0
        for (src in nested.walkTopDown().filter { it.isFile }.toList()) {
            if (runCatching { java.nio.file.Files.isSymbolicLink(src.toPath()) }.getOrDefault(true)) continue
            val srcCanon = runCatching { src.canonicalFile }.getOrNull() ?: continue
            if (!srcCanon.path.startsWith(root.path + File.separator)) continue
            val rel = src.relativeTo(nested).path.replace(File.separatorChar, '/')
            val key = prefix + rel
            val entry = base[key] ?: continue
            val dest = File(dir, rel)
            val destCanon = runCatching { dest.canonicalFile }.getOrNull() ?: continue
            if (!destCanon.path.startsWith(root.path + File.separator)) continue
            if (dest.isFile && runCatching { md5(dest) == md5(src) }.getOrDefault(false)) {
                if (!src.delete()) { failed++; continue }
                cleaned++
                next[rel] = entry
                next.remove(key)
                continue
            }
            if (dest.exists()) continue
            val copied = runCatching {
                dest.parentFile?.mkdirs()
                val tmp = File.createTempFile(dest.name + ".", ".migrate", dest.parentFile)
                try {
                    src.copyTo(tmp, overwrite = true)
                    if (md5(tmp) != md5(src)) false
                    else {
                        java.nio.file.Files.move(tmp.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                        true
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }.getOrDefault(false)
            if (!copied) { failed++; continue }
            if (!src.delete()) { failed++; continue }
            moved++
            next[rel] = entry
            next.remove(key)
        }
        if (nested.walkTopDown().none { it.isFile }) nested.deleteRecursively()
        return Migration(next, moved, cleaned, failed)
    }

    private fun migrateGogNested(context: Context, id: String, folder: File, sidecar: StoreGameSidecar, dir: File) {
        val p = GogPrefs.get(context)
        if (p.getInt("cloud_layout_$id", 0) >= CLOUD_LAYOUT) return
        val name = gogLocationName(context, id, folder, sidecar) ?: return
        val base = baseline(context, Store.GOG, id).orEmpty()
        val result = migrateNested(dir, name, base)
        if (result != null) {
            if (result.baseline != base) saveBaseline(context, Store.GOG, id, result.baseline)
            if (result.moved + result.cleaned > 0) {
                StoresState.logLine("cloud gog $id migrate result=ok moved=${result.moved} cleaned=${result.cleaned} from=$name")
            }
        }
        if (result == null || result.failed == 0) p.edit().putInt("cloud_layout_$id", CLOUD_LAYOUT).apply()
    }

    private fun isAsciiWhitespace(b: Byte): Boolean =
        b == 0x20.toByte() || b == 0x09.toByte() || b == 0x0a.toByte() || b == 0x0d.toByte() || b == 0x0c.toByte()

    private fun startsWithMagic(bytes: ByteArray, magic: ByteArray): Boolean {
        if (bytes.size < magic.size) return false
        for (i in magic.indices) if (bytes[i] != magic[i]) return false
        return true
    }

    private fun readHead(file: File, count: Int): ByteArray = file.inputStream().use { input ->
        val head = ByteArray(count)
        var read = 0
        while (read < head.size) {
            val n = input.read(head, read, head.size - read)
            if (n <= 0) break
            read += n
        }
        if (read == head.size) head else head.copyOf(read)
    }

    private fun looksLikeJsonManifest(bytes: ByteArray): Boolean {
        var start = 0
        while (start < bytes.size && isAsciiWhitespace(bytes[start])) start++
        if (start >= bytes.size || bytes[start] != '{'.code.toByte()) return false
        val text = String(bytes, start, bytes.size - start, Charsets.UTF_8)
        return runCatching {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue() as? JSONObject ?: return@runCatching false
            if (tokener.nextClean() != '\u0000') return@runCatching false
            value.optJSONObject("ChunkHashList") != null && value.optJSONArray("FileManifestList") != null
        }.getOrDefault(false)
    }

    private fun isEpicMechanicalHead(name: String, head: ByteArray): Boolean? {
        if (!EpicCloud.mechanical(name)) return false
        val norm = EpicCloud.normalizeMechanicalPath(name)
        val isManifest = norm.startsWith("manifests/") && norm.endsWith(".manifest")
        val isChunk = norm.startsWith("chunks/") || norm.startsWith("chunksv2/") || norm.startsWith("chunksv3/") ||
            norm.startsWith("chunksv4/") || norm.startsWith("chunksv5/") || norm.endsWith(".chunk")
        if (!isManifest && !isChunk) return false
        if (isChunk) return startsWithMagic(head, EPIC_CHUNK_MAGIC)
        if (startsWithMagic(head, EPIC_MANIFEST_MAGIC)) return true
        if (head.isEmpty() || (head[0] != '{'.code.toByte() && !isAsciiWhitespace(head[0]))) return false
        return null
    }

    internal fun isEpicMechanicalFile(name: String, file: File): Boolean {
        if (!EpicCloud.mechanical(name)) return false
        val head = readHead(file, 4)
        isEpicMechanicalHead(name, head)?.let { return it }
        if (file.length() > MAX_JSON_MANIFEST_PROBE) {
            throw IOException("Epic manifest probe exceeded size limit for $name")
        }
        return looksLikeJsonManifest(file.readBytes())
    }

    internal fun isEpicMechanicalData(name: String, data: ByteArray): Boolean {
        if (!EpicCloud.mechanical(name)) return false
        isEpicMechanicalHead(name, data)?.let { return it }
        if (data.size > MAX_JSON_MANIFEST_PROBE) {
            throw IOException("Epic manifest probe exceeded size limit for $name")
        }
        return looksLikeJsonManifest(data)
    }

    private fun hasMagic(file: File, magic: ByteArray): Boolean = runCatching {
        startsWithMagic(readHead(file, magic.size), magic)
    }.getOrDefault(false)

    private fun isConfirmedEpicMechanical(name: String, file: File): Boolean {
        if (!EpicCloud.mechanical(name)) return false
        val norm = EpicCloud.normalizeMechanicalPath(name)
        return when {
            norm.startsWith("manifests/") && norm.endsWith(".manifest") -> hasMagic(file, EPIC_MANIFEST_MAGIC)
            norm.startsWith("chunks/") || norm.startsWith("chunksv2/") || norm.startsWith("chunksv3/") ||
                norm.startsWith("chunksv4/") || norm.startsWith("chunksv5/") || norm.endsWith(".chunk") -> hasMagic(file, EPIC_CHUNK_MAGIC)
            else -> false
        }
    }

    private fun safeBackupTarget(trustedRoot: File, backupDir: File, relPath: String): File? {
        val base = trustedRoot.toPath().toAbsolutePath().normalize()
        val dir = backupDir.toPath().toAbsolutePath().normalize()
        val path = dir.resolve(relPath).normalize()
        if (!dir.startsWith(base) || !path.startsWith(dir) || path == dir) return null
        if (Files.isSymbolicLink(base)) return null
        var current = base
        for (part in base.relativize(path)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return null
        }
        return current.toFile()
    }

    private fun backupEpicMigration(context: Context, store: Store, id: String, root: File, files: List<Pair<File, String>>): Boolean {
        if (files.isEmpty()) return true
        val base = root.path + File.separator
        val dest = File(backupRoot(context, store, id), "epic-migrate")
        return runCatching {
            for ((file, expectedMd5) in files) {
                check(file.canonicalPath.startsWith(base))
                val target = safeBackupTarget(context.filesDir, dest, file.relativeTo(root).path) ?: return false
                if (Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isSameFile(file.toPath(), target.toPath()) &&
                    md5(target) == expectedMd5
                ) continue
                val parent = target.parentFile ?: return false
                parent.mkdirs()
                val tmp = Files.createTempFile(parent.toPath(), ".epic-migrate-", ".tmp").toFile()
                try {
                    file.copyTo(tmp, overwrite = true)
                    if (md5(tmp) != expectedMd5) return false
                    try {
                        Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                        Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }
        }.isSuccess
    }

    internal fun migrateEpicManifest(
        context: Context,
        store: Store,
        id: String,
        dir: File,
        cloud: CloudTransport?,
        claim: () -> Boolean = { true },
    ): Result? {
        if (cloud == null) return null
        val base = baseline(context, store, id).orEmpty()
        val mechanical = base.filterKeys { EpicCloud.mechanical(it) }
        if (mechanical.isEmpty()) return null
        val root = dir.canonicalFile
        val tracked = mechanical.mapNotNull { (name, entry) ->
            val file = File(root, name)
            if (file != file.canonicalFile || !file.path.startsWith(root.path + File.separator)) null else Triple(name, file, entry)
        }
        val obsolete = tracked.filter { (name, file, entry) ->
            file.isFile && isConfirmedEpicMechanical(name, file) && md5(file) == entry.localMd5
        }
        val migrateBackup = File(backupRoot(context, store, id), "epic-migrate")
        val alreadyGone = tracked.filter { (name, file, entry) ->
            if (file.exists()) return@filter false
            val backup = safeBackupTarget(context.filesDir, migrateBackup, file.relativeTo(root).path) ?: return@filter false
            Files.isRegularFile(backup.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                isConfirmedEpicMechanical(name, backup) &&
                md5(backup) == entry.localMd5
        }
        if (obsolete.isNotEmpty() || alreadyGone.isNotEmpty()) {
            if (!claim()) return Result("skipped", 0, 0, "launch-moved-on")
        }
        if (obsolete.isNotEmpty()) {
            if (!backupEpicMigration(context, store, id, root, obsolete.map { it.second to it.third.localMd5 })) {
                StoresState.logLine("cloud epic $id migrate result=failed reason=backup-failed")
                return Result("failed", 0, 0, "backup-failed")
            }
        }
        val deleted = HashSet<String>()
        try {
            for ((name, file, entry) in obsolete) {
                if (file.isFile && isConfirmedEpicMechanical(name, file) && md5(file) == entry.localMd5) {
                    if (Files.deleteIfExists(file.toPath())) deleted += name
                }
            }
            val parents = (obsolete + alreadyGone).flatMap { (_, file, _) ->
                generateSequence(file.parentFile) { it.parentFile }.takeWhile { it != root }.toList()
            }.distinct().sortedByDescending { it.path.length }
            for (parent in parents) {
                if (!parent.isDirectory) continue
                try {
                    Files.deleteIfExists(parent.toPath())
                } catch (_: DirectoryNotEmptyException) {
                    continue
                }
            }
        } catch (e: IOException) {
            StoresState.logLine("cloud epic $id migrate result=failed reason=delete-failed detail=${cloudFailureDetail(e)}")
            return Result("failed", 0, 0, "delete-failed", detail = cloudFailureDetail(e))
        }
        val removedKeys = deleted + alreadyGone.map { it.first }
        if (removedKeys.isNotEmpty()) {
            saveState(context, store, id, base - removedKeys, savedConflicts(context, store, id) - removedKeys)
        }
        if (deleted.isNotEmpty()) StoresState.logLine("cloud epic $id migrate result=ok tracked=${deleted.size}")
        return null
    }

    fun conflicts(context: Context, store: Store, id: String, dir: File? = null): List<String> =
        if (store == Store.UBISOFT && dir == null) emptyList() else savedConflicts(context, store, dir?.let { scope(store, id, it) } ?: id)

    private fun savedConflicts(context: Context, store: Store, key: String): List<String> =
        prefs(context, store).getString("cloud_conflicts_$key", "").orEmpty().split('\n').filter { it.isNotEmpty() }

    private fun saveConflicts(context: Context, store: Store, key: String, names: Collection<String>) =
        prefs(context, store).edit().putString("cloud_conflicts_$key", names.joinToString("\n")).apply()

    private fun alike(cloud: CloudTransport, conflicts: List<String>, local: Map<String, CloudPlan.Local>, remote: Map<String, CloudFile>): List<String> =
        if (cloud.contentDigests) emptyList()
        else conflicts.filter { name ->
            val r = remote[name] ?: return@filter false
            val l = local[name] ?: return@filter false
            runCatching { md5(cloud.get(r).first) }.getOrNull()?.equals(l.md5, ignoreCase = true) == true
        }

    private fun settled(plan: CloudPlan.Plan, alike: List<String>): CloudPlan.Plan =
        if (alike.isEmpty()) plan else CloudPlan.Plan(plan.transfer, plan.conflicts - alike.toSet(), plan.same + alike, plan.refused)

    fun download(context: Context, store: Store, id: String, force: Boolean = false, claim: () -> Boolean = { true }): Result =
        downloadInternal(context, store, id, force, claim)

    private fun downloadInternal(context: Context, store: Store, id: String, force: Boolean, claim: () -> Boolean, launch: Boolean = false): Result =
        sync(context, store, id, "down", claim, launch = launch, deferEpicMigration = true) { state, dir, cloud, claimFn ->
            // A first macOS sync must not overwrite existing local saves.
            if (state != id && baseline(context, store, scope(store, state, dir)) == null) saveBaseline(context, store, scope(store, state, dir), emptyMap())
            val migrate: (((() -> Boolean) -> Result?))? = if (store == Store.EPIC) {
                { check -> migrateEpicManifest(context, store, id, dir, cloud, check) }
            } else null
            downWith(context, store, state, dir, cloud, force, claimFn, migrate)
        }

    fun upload(context: Context, store: Store, id: String, force: Boolean = false): Result =
        sync(context, store, id, "up") { state, dir, cloud, _ -> upWith(context, store, state, dir, cloud, force) }

    fun downloadOrDefer(context: Context, store: Store, id: String, claim: () -> Boolean): Result =
        downloadOrDefer(context, store, id, Executor { Thread(it, "cloud-deferred").start() }, claim)

    internal fun downloadOrDefer(context: Context, store: Store, id: String, executor: Executor, claim: () -> Boolean = { true }): Result {
        val app = context.applicationContext
        val g = game(app, store, id) ?: return done(store, id, "down", Result("skipped", 0, 0, "not-installed"))
        if (!g.second.cloud) return done(store, id, "down", Result("skipped", 0, 0, "off"))
        val session = java.util.UUID.randomUUID().toString()
        activeLaunchSessions["${store.id}:$id"] = session
        val ready = { g.second.isMac || (if (store == Store.UBISOFT) File(UbisoftConnect.prefix(app), "pfx") else prefix(app, g.first))?.let { CloudSavePaths.profile(it).isDirectory } == true }
        val state = stateId(id, g.second)
        val sameBuild = { stateId(id, game(app, store, id)?.second) == state }
        fun launchDownload(accept: () -> Boolean): Result =
            downloadInternal(app, store, id, false, accept, launch = true).also {
                if (it.reason == MANIFEST_MODE_REASON) notifyManifestMode(app, store, id, session)
            }
        if (ready()) {
            val accept = { sameBuild() && claim() }
            val first = launchDownload(accept)
            // Keep the lock wait below the guest's cloud-down timeout.
            return if (first.reason == "busy" && sameBuild()) launchDownload(accept) else first
        }
        executor.execute {
            var last: Result? = null
            val end = System.currentTimeMillis() + PREFIX_WAIT_MS
            while (System.currentTimeMillis() < end) {
                if (!sameBuild()) { done(store, id, "down", Result("skipped", 0, 0, "build-changed")); return@execute }
                if (ready()) {
                    val res = launchDownload(sameBuild)
                    if (res.reason != "busy") return@execute
                    last = res
                }
                Thread.sleep(2000)
            }
            done(store, id, "down", last ?: Result("skipped", 0, 0, "no-prefix"))
        }
        return done(store, id, "down", Result("deferred", 0, 0, "no-prefix"))
    }

    private const val PREFIX_WAIT_MS = 60_000L

    /**
     * Steam's copy of an EA game has no sidecar: the save rules and cloud key come from the offer in EA's
     * catalogue, the prefix from Steam's compatdata for [steam]'s app id, the install folder from its guest path.
     */
    fun steamDownload(context: Context, id: String, steam: JSONObject, claim: () -> Boolean = { true }): Result =
        steamSync(context, id, steam, "down") { dir, cloud ->
            val scoped = steamScope(id, dir)
            val key = scope(Store.EA, scoped, dir)
            // A Steam copy may already hold saves when it first syncs: an empty baseline keeps a local file that
            // differs from the cloud as a conflict instead of replacing it, while missing files still come down.
            if (baseline(context, Store.EA, key) == null) saveBaseline(context, Store.EA, key, emptyMap())
            downWith(context, Store.EA, scoped, dir, cloud, false, claim)
        }

    fun steamUpload(context: Context, id: String, steam: JSONObject): Result =
        steamSync(context, id, steam, "up") { dir, cloud -> upWith(context, Store.EA, steamScope(id, dir), dir, cloud, false) }

    /** Sync state per save folder, so two prefixes of the same Steam copy never share a baseline. */
    internal fun steamScope(id: String, dir: File): String =
        "$id@steam-" + md5(runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath).toByteArray()).take(12)

    /**
     * The prefix Steam gives a launch: compatdata in the install folder's own library, which for the card and
     * added libraries is their private root. Another library's prefix for the same app id is never used.
     */
    internal fun steamPrefix(filesDir: File, folder: File, appId: Long): File? {
        val common = folder.parentFile ?: return null
        val steamapps = common.parentFile ?: return null
        val library = steamapps.parentFile ?: return null
        if (appId <= 0 || !common.name.equals("common", true) || !steamapps.name.equals("steamapps", true)) return null
        val privateRoot = com.droiddeck.launcher.session.SecondaryLibrary.privateRoot(filesDir, library)
        return listOf(privateRoot, library).map { File(it, "steamapps/compatdata/$appId/pfx") }.firstOrNull { it.isDirectory }
    }

    /** The save folder for an EA offer's rules in [prefix], or why there is none. */
    internal fun steamSaveFolder(cloudSaves: String, masterTitleId: String, prefix: File, install: File): Pair<File?, String> {
        val rules = cloudSaves.takeIf { it.isNotBlank() }?.let(EaSaveRules::parse) ?: return null to "no-cloud-saves"
        if (masterTitleId.isEmpty()) return null to "unresolved"
        val dir = rules.base()?.let(EaSaveRules::template)?.let { CloudSavePaths.gog(it, prefix, install) }
        return dir to (if (dir == null) "unresolved" else "ok")
    }

    private fun steamSync(context: Context, id: String, steam: JSONObject, way: String, body: (File, CloudTransport) -> Result): Result {
        val app = context.applicationContext
        val result = try {
            val rootfs = com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app)
            val host = AddedGames.hostPath(app, steam.optString("folder"))
            val folder = com.droiddeck.launcher.stores.ea.EaLaunch.steamFolder(rootfs, host)
            val appId = steam.optLong("appId")
            val prefix = if (folder != null && host != null) steamPrefix(app.filesDir, host, appId) else null
            val token = EaAuth.accessToken(app)
            val uid = EaAuth.load(app)?.userId.orEmpty()
            when {
                folder == null -> Result("skipped", 0, 0, "not-installed")
                prefix == null || !CloudSavePaths.profile(prefix).isDirectory -> Result("skipped", 0, 0, "no-prefix")
                token == null || uid.isEmpty() -> Result("skipped", 0, 0, if (signedIn(app, Store.EA)) "sign-in-unreachable" else "not-signed-in")
                else -> {
                    val offer = com.droiddeck.launcher.stores.ea.EaApi.offers(token, listOf(id)).firstOrNull { it.offerId == id }
                    if (offer == null) Result("failed", 0, 0, "no-offer")
                    else {
                        val (dir, reason) = steamSaveFolder(offer.cloudSaves, offer.masterTitleId, prefix, folder)
                        val rules = EaSaveRules.parse(offer.cloudSaves)
                        val base = rules?.base()
                        if (dir == null || rules == null || base == null) Result("skipped", 0, 0, reason)
                        else {
                            val cloud = EaCloud(token, uid, EaCloud.keys(offer.masterTitleId, offer.multiplayerId), base, rules, dir)
                            if (caseCollision(localFiles(dir).keys, cloud::wants)) Result("failed", 0, 0, "case-collision")
                            else body(dir, cloud).also { if (it.result == "ok") markSynced(app, Store.EA, id) }
                        }
                    }
                }
            }
        } catch (e: NoCloudSaves) {
            Result("skipped", 0, 0, "no-cloud-saves")
        } catch (e: Exception) {
            Result("failed", 0, 0, e.javaClass.simpleName, detail = cloudFailureDetail(e))
        }
        return done(Store.EA, id, "$way steam", result)
    }

    private fun sync(
        context: Context,
        store: Store,
        id: String,
        way: String,
        claim: () -> Boolean = { true },
        launch: Boolean = false,
        deferEpicMigration: Boolean = false,
        body: (String, File, CloudTransport, () -> Boolean) -> Result,
    ): Result {
        val lock = syncLock(store, id)
        val acquired = try {
            if (launch) lock.tryLock(5, TimeUnit.SECONDS) else lock.tryLock()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return done(store, id, way, Result("skipped", 0, 0, "interrupted"))
        }
        if (!acquired) return done(store, id, way, Result("skipped", 0, 0, "busy"))
        var epicAccount: String? = null
        var epicDir: File? = null
        var state = id
        val result = try {
            val g = game(context, store, id)
            state = stateId(id, g?.second)
            when {
                g == null -> Result("skipped", 0, 0, "not-installed")
                !g.second.cloud -> Result("skipped", 0, 0, "off")
                else -> {
                    // One record decides the system, the folders and the cloud location: a change of build may come at any time.
                    val (dir, reason) = saveFolder(context, store, id, g)
                    fun changed() = store == Store.GOG && game(context, store, id)?.let { stateId(id, it.second) } != state
                    if (dir != null && store == Store.GOG && !g.second.isMac && !changed()) migrateGogNested(context, id, g.first, g.second, dir)
                    val cloud = if (dir != null) transport(context, store, id, g.first, g.second) else null
                    if (dir != null && cloud is EpicCloud) {
                        epicAccount = cloud.accountId
                        epicDir = dir
                    }
                    val migrated = if (dir != null && store == Store.EPIC && !deferEpicMigration) migrateEpicManifest(context, store, id, dir, cloud, claim) else null
                    when {
                        migrated != null -> migrated
                        cloud is UbisoftCloudTransport && dir?.parentFile?.name != cloud.user -> Result("skipped", 0, 0, "account-changed")
                        dir == null -> Result("skipped", 0, 0, reason)
                        cloud == null && store == Store.EA && signedIn(context, store) -> Result("failed", 0, 0, "sign-in-unreachable")
                        cloud == null -> Result("skipped", 0, 0, "not-signed-in")
                        // A change of build moves the folder and the cloud location together.
                        changed() -> Result("failed", 0, 0, "build-changed")
                        cloud is EaCloud && cloud.localDir?.canonicalPath != dir.canonicalPath -> Result("skipped", 0, 0, "rules-changed")
                        cloud is EaCloud && caseCollision(localFiles(dir).keys, cloud::wants) -> Result("failed", 0, 0, "case-collision")
                        else -> body(state, dir, cloud, claim).also { if (it.result == "ok") markSynced(context, store, state) }
                    }
                }
            }
        } catch (e: NoCloudSaves) {
            rememberNoCloud(prefs(context, store), state)
            Result("skipped", 0, 0, "no-cloud-saves")
        } catch (_: com.droiddeck.launcher.stores.epic.ManifestModeException) {
            val account = epicAccount
            val dir = epicDir
            if (account != null && dir != null) setEpicManifestMode(context, id, account, dir, true)
            Result("failed", 0, 0, MANIFEST_MODE_REASON)
        } catch (e: Exception) {
            Result("failed", 0, 0, e.javaClass.simpleName, detail = cloudFailureDetail(e))
        } finally {
            lock.unlock()
        }
        return done(store, id, way, result)
    }

    internal fun caseCollision(names: Collection<String>, wants: (String) -> Boolean): Boolean =
        names.filter(wants).groupBy { it.lowercase() }.any { it.value.size > 1 }

    private fun done(store: Store, id: String, way: String, r: Result): Result {
        Log.i(TAG, "cloud ${store.id} $id $way ${r.line}")
        StoresState.logLine("cloud ${store.id} $id $way ${r.line}")
        return r
    }

    private fun localFiles(dir: File): Map<String, File> {
        if (!dir.isDirectory) return emptyMap()
        val root = runCatching { dir.toPath().toRealPath() }.getOrNull() ?: return emptyMap()
        val found = LinkedHashMap<String, File>()
        fun walk(d: File, prefix: String, ancestry: Set<java.nio.file.Path>) {
            for (child in d.listFiles().orEmpty()) {
                val real = runCatching { child.toPath().toRealPath() }.getOrNull() ?: continue
                if (!real.startsWith(root)) continue
                val name = prefix + child.name
                if (child.isDirectory) {
                    if (real !in ancestry) walk(child, "$name/", ancestry + real)
                } else if (child.isFile) found[name] = child
            }
        }
        walk(dir, "", setOf(root))
        return found
    }

    internal fun md5(f: File): String = md5(f.readBytes())

    internal fun md5(data: ByteArray): String = MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }

    private class Listing(val live: Map<String, CloudFile>, val deleted: Set<String>)

    private fun remote(cloud: CloudTransport, wanted: (String) -> Boolean): Listing {
        val files = cloud.list()
        val pool = Executors.newFixedThreadPool(PARALLEL, com.droiddeck.launcher.stores.download.DownloadQueue.workerFactory("cloud"))
        for (f in files) if (wanted(f.name)) pool.execute { runCatching { cloud.details(f) } }
        pool.shutdown(); pool.awaitTermination(2, TimeUnit.MINUTES)
        val (gone, live) = files.partition(cloud::deleted)
        return Listing(live.associateBy { it.name }, gone.mapTo(HashSet()) { it.name })
    }

    internal fun downWith(
        context: Context,
        store: Store,
        id: String,
        dir: File,
        cloud: CloudTransport,
        force: Boolean,
        claim: () -> Boolean = { true },
        migrate: ((() -> Boolean) -> Result?)? = null,
    ): Result {
        val files = localFiles(dir).filterKeys(cloud::wants)
            .let { all -> if (cloud is EpicCloud) all.filterNot { (name, file) -> isEpicMechanicalFile(name, file) } else all }
        val remote = try {
            remote(cloud) { it in files }.live.let { if (cloud is EpicCloud) it.filterKeys(cloud::wants) else it }
        } catch (e: com.droiddeck.launcher.stores.epic.ManifestModeException) {
            if (cloud is EpicCloud) setEpicManifestMode(context, id, cloud.accountId, dir, true)
            if (migrate != null) {
                val migrated = migrate(claim)
                if (migrated != null) return migrated
            }
            throw e
        }
        if (cloud is EpicCloud) setEpicManifestMode(context, id, cloud.accountId, dir, false)
        val local = files.mapValues { CloudPlan.Local(md5(it.value)) }
        val key = scope(store, id, dir)
        val base = baseline(context, store, key)
        val planned = CloudPlan.down(local, remote.mapValues { CloudPlan.Remote(it.value.md5, it.value.modifiedMs) }, base)
        val alike = alike(cloud, planned.conflicts, local, remote)
        val plan = settled(planned, alike)
        val saved = savedConflicts(context, store, key).filter { it in remote && it !in alike && it !in plan.same }
        val take = if (force) (plan.transfer + plan.conflicts + saved).distinct() else plan.transfer
        val next = HashMap(base.orEmpty())
        var bytes = 0L
        val written = HashSet<String>()
        val changed = ArrayList<String>()
        val blocked = ArrayList<String>()
        val fetched = LinkedHashMap<String, Pair<CloudFile, Pair<ByteArray, Long>>>()
        for (name in take) {
            val f = remote[name] ?: continue
            if (!File(dir, name).canonicalPath.startsWith(dir.canonicalPath + File.separator)) { blocked += name; continue }
            fetched[name] = f to cloud.get(f)
        }
        var claimed: Boolean? = null
        val claimOnce: () -> Boolean = { claimed ?: claim().also { claimed = it } }
        val migrated = migrate?.invoke(claimOnce)
        if (migrated != null) return migrated
        if (fetched.isNotEmpty() && !claimOnce()) return Result("skipped", 0, 0, "launch-moved-on")
        val replaced = fetched.keys.mapNotNull { name -> (files[name] ?: File(dir, name)).takeIf { it.isFile } }
        if (!backupReplaced(context, store, id, dir, replaced)) return Result("failed", 0, 0, "backup-failed")
        for ((name, got) in fetched) {
            val (f, content) = got
            val (data, modified) = content
            val dest = File(dir, name)
            if ((if (dest.isFile) md5(dest) else null) != local[name]?.md5) { changed += name; continue }
            dest.parentFile?.mkdirs()
            dest.writeBytes(data)
            if (modified > 0) dest.setLastModified(modified)
            bytes += data.size
            written += name
            next[name] = CloudPlan.Entry(md5(data), f.md5, if (modified > 0) modified else f.modifiedMs)
        }
        for (name in plan.same) remote[name]?.let { r -> next[name] = CloudPlan.Entry(local.getValue(name).md5, r.md5, r.modifiedMs) }
        val migratedDropped = if (migrate != null) base.orEmpty().keys - baseline(context, store, key).orEmpty().keys else emptySet()
        val keepDropped = migratedDropped - written - plan.same
        val left = (if (force) take.filter { it !in written } else plan.conflicts + saved.filter { it !in written } + changed)
            .filter { it !in blocked && it !in keepDropped }.distinct()
        saveState(context, store, key, if (keepDropped.isEmpty()) next else next - keepDropped, left)
        val reason = when {
            take.isEmpty() -> "up-to-date"
            changed.isNotEmpty() -> "changed-locally"
            blocked.isNotEmpty() -> "blocked-path"
            else -> "downloaded"
        }
        val detail = listOfNotNull(
            changed.takeIf { it.isNotEmpty() }?.joinToString(prefix = "changed locally: "),
            blocked.takeIf { it.isNotEmpty() }?.joinToString(prefix = "outside the save folder: "),
        ).joinToString("; ")
        return Result(if (written.size < take.size) "partial" else "ok", written.size, bytes, reason, left.size, detail)
    }

    internal fun upWith(context: Context, store: Store, id: String, dir: File, cloud: CloudTransport, force: Boolean): Result {
        val key = scope(store, id, dir)
        fun confirmIfManifestMode() {
            if (cloud is EpicCloud && isEpicManifestMode(context, id, cloud.accountId, dir)) {
                remote(cloud) { false }
                setEpicManifestMode(context, id, cloud.accountId, dir, false)
            }
        }
        val base = baseline(context, store, key) ?: run {
            confirmIfManifestMode()
            return Result("skipped", 0, 0, "no-baseline")
        }
        val files = localFiles(dir).filterKeys(cloud::wants)
            .let { all -> if (cloud is UbisoftCloudTransport) all.filterValues(::markUbisoftSave) else all }
            .let { all -> if (cloud is EpicCloud) all.filterNot { (name, file) -> isEpicMechanicalFile(name, file) } else all }
        if (files.isEmpty()) {
            confirmIfManifestMode()
            return Result("skipped", 0, 0, "nothing-local")
        }
        val listing = remote(cloud) { it in files }
        if (cloud is EpicCloud) setEpicManifestMode(context, id, cloud.accountId, dir, false)
        val remote = listing.live
        val local = files.mapValues { CloudPlan.Local(md5(it.value)) }
        val planned = CloudPlan.up(local, remote.mapValues { CloudPlan.Remote(it.value.md5, it.value.modifiedMs) }, base, listing.deleted)
        val alike = alike(cloud, planned.conflicts, local, remote)
        val plan = settled(planned, alike)
        val saved = savedConflicts(context, store, key).filter { it !in alike && it !in plan.same }
        var send = CloudPlan.upSend(plan, force, cloud is GogCloud, files.keys)
        val next = HashMap(base)
        for (name in plan.same) remote[name]?.let { r -> next[name] = CloudPlan.Entry(local.getValue(name).md5, r.md5, r.modifiedMs) }
        var drifted = emptyList<String>()
        var raced = emptyList<String>()
        if (send.isNotEmpty()) {
            val copies = backupCloud(context, store, id, cloud, send.mapNotNull { remote[it] })
            if (cloud is UbisoftCloudTransport && !force) {
                drifted = send.filter { name -> val synced = base[name]?.localMd5; synced != null && copies[name]?.let { it != synced } == true }
                send = send - drifted.toSet()
            }
        }
        if (send.isNotEmpty()) {
            val stamped = HashMap<String, Long>()
            val sentMd5 = HashMap<String, String>()
            if (cloud is GogCloud) {
                // Stream one save at a time: gzip needs a full-size buffer and uploads can be large.
                val filesToSend = send.associateWith { files.getValue(it) }
                val results = cloud.putFiles(filesToSend, send.associateWith { files.getValue(it).lastModified() })
                for ((name, result) in results) {
                    if (result.modifiedMs > 0) stamped[name] = result.modifiedMs
                    result.md5?.let { sentMd5[name] = it }
                }
            } else {
                val data = send.associateWith { files.getValue(it).readBytes() }
                if (cloud is EpicCloud) {
                    val bad = data.entries.firstOrNull { (name, bytes) -> isEpicMechanicalData(name, bytes) }
                    if (bad != null) throw IOException("local file changed into Epic manifest or chunk: ${bad.key}")
                }
                for ((name, bytes) in data) sentMd5[name] = md5(bytes)
                stamped += try {
                    cloud.put(data, send.associateWith { files.getValue(it).lastModified() })
                } catch (e: CloudChanged) {
                    raced = e.unsent
                    e.sent
                } catch (e: Exception) {
                    val kept = send.mapNotNull { name -> cloud.committed(name)?.let { name to it } }
                    if (kept.isNotEmpty()) {
                        for ((name, r) in kept) next[name] = CloudPlan.Entry(sentMd5.getValue(name), r.md5, r.modifiedMs)
                        saveBaseline(context, store, key, next)
                        saveConflicts(context, store, key, saved - kept.map { it.first }.toSet())
                    }
                    throw e
                }
                send = send.filter { it in stamped }
                for ((name, t) in stamped) if (t > 0) files[name]?.setLastModified(t)
            }
            val after = if (send.all { cloud.committed(it) != null }) emptyMap() else remote(cloud) { it in send && cloud.committed(it) == null }.live
            for (name in send) {
                val r = cloud.committed(name) ?: after[name]
                next[name] = CloudPlan.Entry(sentMd5.getValue(name), r?.md5, r?.modifiedMs ?: stamped[name] ?: -1L)
            }
        }
        val left = (if (force) (plan.conflicts + saved).filter { it !in send } + raced
            else plan.conflicts + drifted + raced + saved.filter { it !in send && it in files }).distinct()
        saveState(context, store, key, next, left)
        val reason = when {
            raced.isNotEmpty() -> "changed-in-cloud"
            send.isEmpty() -> "up-to-date"
            else -> "uploaded"
        }
        return Result(if (raced.isEmpty()) "ok" else "partial", send.size, send.sumOf { files.getValue(it).length() }, reason, left.size,
            if (raced.isEmpty()) "" else raced.joinToString(prefix = "changed in the cloud: "))
    }


    private fun marks(context: Context) = context.applicationContext.getSharedPreferences("stores.cloud", Context.MODE_PRIVATE)

    fun markDirty(context: Context, store: Store, id: String) {
        marks(context).edit().putLong("dirty:${store.id}:$id", System.currentTimeMillis()).apply()
    }

    fun dirty(context: Context): List<Pair<Store, String>> = marks(context).all.keys.mapNotNull { k ->
        val parts = k.split(':', limit = 3)
        if (parts.size == 3 && parts[0] == "dirty") Store.byId(parts[1])?.let { it to parts[2] } else null
    }

    private val markLock = Any()

    private val FINAL_SKIPS = setOf("off", "no-cloud-saves", "no-baseline", "not-installed", "nothing-local")

    fun uploadDirty(context: Context, store: Store, id: String, trigger: String): Result? = synchronized(markLock) {
        val key = "dirty:${store.id}:$id"
        if (!marks(context).contains(key)) return null
        // A game with an install record in any state is not gone, so "not-installed" does not end its upload.
        val recorded = game(context, store, id, anyState = true) != null
        val r = sync(context, store, id, "up trigger=$trigger") { state, dir, cloud, _ -> upWith(context, store, state, dir, cloud, force = false) }
        val final = r.result == "ok" || r.result == "skipped" && r.reason in FINAL_SKIPS &&
            !(r.reason == "not-installed" && (recorded || game(context, store, id, anyState = true) != null))
        if (final) marks(context).edit().remove(key).apply()
        if (trigger == "exit" && r.reason == MANIFEST_MODE_REASON) {
            val session = activeLaunchSessions["${store.id}:$id"] ?: java.util.UUID.randomUUID().toString()
            notifyManifestMode(context, store, id, session)
        }
        r
    }

    /** A pending upload belongs to the build whose saves changed: what could not go up waits for that build to return. */
    fun beforeBuildSwitch(context: Context, store: Store, id: String, from: String): Boolean =
        moveMark(context, "dirty:${store.id}:$id", "held:$from:${store.id}:$id")

    fun afterBuildSwitch(context: Context, store: Store, id: String, to: String): Boolean =
        moveMark(context, "held:$to:${store.id}:$id", "dirty:${store.id}:$id")

    /** False when the marks are not on disk. An empty commit writes again what an earlier one could not. */
    private fun moveMark(context: Context, from: String, to: String): Boolean = synchronized(markLock) {
        val marks = marks(context)
        val edit = marks.edit()
        if (marks.contains(from)) {
            edit.putLong(to, marks.getLong(from, 0L))
            edit.remove(from)
        }
        edit.commit()
    }

    fun uploadAllDirty(context: Context, trigger: String, running: Boolean = com.droiddeck.launcher.session.SessionState.running) {
        if (trigger == "recovery" && running) return
        for ((store, id) in dirty(context)) uploadDirty(context, store, id, trigger)
    }

    private fun backupRoot(context: Context, store: Store, id: String) =
        File(context.filesDir, "stores/cloud-backups/${store.id}-${id.replace(Regex("[^A-Za-z0-9._-]"), "_")}")

    private fun markUbisoftSave(file: File): Boolean {
        val head = ByteArray(40)
        var filled = 0
        file.inputStream().use { input ->
            while (filled < head.size) {
                val n = input.read(head, filled, head.size - filled)
                if (n < 0) break
                filled += n
            }
        }
        if (filled < head.size) return false
        if (UbisoftCloud.mark(head) != null) return true
        if (head.copyOfRange(8, 40).any { it != 0.toByte() }) return false
        java.io.RandomAccessFile(file, "rw").use { it.seek(8); it.write(UbisoftCloud.freshMark().toByteArray(Charsets.ISO_8859_1)) }
        return true
    }

    private fun backupCloud(context: Context, store: Store, id: String, cloud: CloudTransport, files: List<CloudFile>): Map<String, String> {
        if (files.isEmpty()) return emptyMap()
        val root = backupRoot(context, store, id)
        val target = File(root, "cloud-${System.currentTimeMillis()}")
        val copies = HashMap<String, String>()
        for (f in files) {
            val dest = File(target, f.name)
            if (!dest.canonicalPath.startsWith(target.canonicalPath + File.separator)) continue
            dest.parentFile?.mkdirs()
            val data = cloud.get(f).first
            dest.writeBytes(data)
            copies[f.name] = md5(data)
        }
        prune(root, "cloud")
        return copies
    }

    private fun backupReplaced(context: Context, store: Store, id: String, dir: File, replaced: List<File>): Boolean {
        if (replaced.isEmpty()) return true
        val base = runCatching { dir.canonicalPath + File.separator }.getOrNull() ?: return false
        val root = backupRoot(context, store, id)
        val stamp = "${System.currentTimeMillis()}-${java.util.UUID.randomUUID().toString().take(8)}"
        val staging = File(root, "staging-$stamp")
        val copied = runCatching {
            for (f in replaced) {
                check(f.canonicalPath.startsWith(base))
                f.copyTo(File(staging, f.relativeTo(dir).path), overwrite = true)
            }
            check(staging.renameTo(File(root, "local-$stamp")))
        }.isSuccess
        if (!copied) {
            staging.deleteRecursively()
            return false
        }
        prune(root, "local")
        return true
    }

    private fun prune(root: File, kind: String) {
        root.listFiles { f -> f.name.startsWith("$kind-") }?.sortedByDescending { it.name }?.drop(BACKUPS)?.forEach { it.deleteRecursively() }
    }
}
