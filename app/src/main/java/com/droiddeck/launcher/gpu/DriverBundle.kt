package com.droiddeck.launcher.gpu

import android.content.Context
import android.net.Uri
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.session.SessionPhase
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionSnapshots
import com.droiddeck.launcher.session.SessionState
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

object DriverBundle {
    private const val TAG = "DriverBundle"
    private const val PREFS = "driver_bundles"
    private const val MANIFEST = "manifest.json"
    private const val MAX_BYTES = 512L shl 20
    private val replacementLock = Any()

    class Manifest(val name: String, val version: String, val tag: String, val androidPath: String, val linuxPath: String)

    class Bundle(
        val id: String,
        val name: String,
        val version: String,
        val androidId: String,
        val linuxId: String,
        val sourceId: String = "",
        val assetKey: String = "",
        val pairKind: String = "",
        val sha256: String = "",
        val tag: String = "",
        val supersededBy: String = "",
    ) {
        val label: String get() = if (version.isEmpty()) name else "$name $version"
    }

    fun parseManifest(json: JSONObject): Manifest? {
        val drivers = json.optJSONObject("drivers") ?: return null
        val android = cleanPath(drivers.optJSONObject("android")?.optString("path").orEmpty()) ?: return null
        val linux = cleanPath(drivers.optJSONObject("linux")?.optString("path").orEmpty()) ?: return null
        if (android == linux) return null
        return Manifest(
            json.optString("package").ifEmpty { "Driver bundle" }, json.optString("version"),
            json.optString("tag"), android, linux,
        )
    }

    internal class InstalledPair(val androidId: String, val linuxId: String, val bundleId: String? = null) {
        constructor(bundle: Bundle) : this(bundle.androidId, bundle.linuxId, bundle.id)
    }

    private fun cleanPath(path: String): String? {
        val p = path.trim().trim('/')
        return p.takeIf { it.isNotEmpty() && it.split('/').none { part -> part.isEmpty() || part == "." || part == ".." } }
    }

    fun isBundle(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zip ->
                generateSequence { zip.nextEntry }.firstOrNull { !it.isDirectory && it.name == MANIFEST }
                    ?.let { parseManifest(JSONObject(zip.readBytes().toString(Charsets.UTF_8))) } != null
            }
        } ?: false
    } catch (e: Exception) {
        Log.w(TAG, "reading $uri as a bundle", e)
        false
    }

    fun install(context: Context, uri: Uri): Bundle = install(context, uri, null)

    fun install(context: Context, uri: Uri, asset: TurnipReleases.Asset?): Bundle {
        val work = File(context.cacheDir, "bundle-${System.nanoTime()}")
        val td = TurnipDriver(context)
        val lm = LinuxVulkanDriverManager(context)
        var androidId: String? = null
        try {
            unzip(context, uri, work)
            val manifest = File(work, MANIFEST).takeIf { it.isFile }
                ?.let { runCatching { parseManifest(JSONObject(FileUtils.readString(it))) }.getOrNull() }
                ?: throw IllegalArgumentException(context.getString(R.string.bundle_no_manifest))
            val androidDir = File(work, manifest.androidPath)
            val linuxDir = File(work, manifest.linuxPath)

            val androidStage = td.newStagingDir()
            androidId = try {
                androidDir.listFiles()?.filter { it.isFile }?.forEach { it.copyTo(File(androidStage, it.name)) }
                td.adopt(androidStage, manifest.name)
            } catch (e: Exception) {
                FileUtils.delete(androidStage)
                throw e
            }

            val linuxStage = lm.newStagingDir()
            val linuxId = try {
                val library = linuxDir.listFiles()?.firstOrNull { it.isFile && LinuxVulkanDriverManager.isDriverLibrary(it.name) }
                library?.copyTo(File(linuxStage, LinuxVulkanDriverManager.storedName(library.name)))
                val meta = File(linuxDir, LinuxVulkanDriverManager.META_NAME).takeIf { it.isFile }
                    ?.let { runCatching { JSONObject(FileUtils.readString(it)) }.getOrNull() }
                lm.adopt(linuxStage, library?.name, meta, manifest.name)
            } catch (e: Exception) {
                FileUtils.delete(linuxStage)
                throw e
            }

            val identity = manifest.tag.ifEmpty { "${manifest.name}-${manifest.version}" }
            val base = LinuxVulkanDriverManager.sanitizeId(
                asset?.sourceId?.takeIf { it.isNotEmpty() }?.let {
                    "$identity-${RepositorySources.digest("$it:${asset.assetId}:${asset.sha256}")}"
                } ?: identity,
            )
            val saved = registry(context)
            var id = base
            var n = 2
            while (saved.contains(id)) id = "$base-${n++}"
            val bundle = Bundle(
                id, manifest.name, manifest.version, androidId, linuxId,
                asset?.sourceId.orEmpty(), asset?.id.orEmpty(), asset?.pairKind.orEmpty(), asset?.sha256.orEmpty(), manifest.tag,
            )
            saved.edit().putString(id, JSONObject().put("name", bundle.name).put("version", bundle.version)
                .put("android", androidId).put("linux", linuxId).put("sourceId", bundle.sourceId)
                .put("assetKey", bundle.assetKey).put("pairKind", bundle.pairKind)
                .put("sha256", bundle.sha256).put("tag", bundle.tag).toString()).apply()
            Log.i(TAG, "installed bundle $id: display $androidId, runtime $linuxId")
            return bundle
        } catch (e: Exception) {
            androidId?.let { td.remove(it) }
            throw e
        } finally {
            FileUtils.delete(work)
        }
    }

    private fun unzip(context: Context, uri: Uri, dest: File) {
        val root = dest.canonicalFile
        var total = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input).use { zip ->
                for (entry in generateSequence { zip.nextEntry }) {
                    if (entry.isDirectory) continue
                    val out = File(root, entry.name).canonicalFile
                    if (!out.path.startsWith(root.path + File.separator)) throw IllegalArgumentException(context.getString(R.string.bundle_entry_outside, entry.name))
                    out.parentFile?.mkdirs()
                    out.outputStream().use { sink ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val r = zip.read(buf)
                            if (r <= 0) break
                            total += r
                            if (total > MAX_BYTES) throw IllegalArgumentException(context.getString(R.string.bundle_too_large, MAX_BYTES shr 20))
                            sink.write(buf, 0, r)
                        }
                    }
                }
            }
        } ?: throw IOException("cannot open $uri")
    }

    fun all(context: Context): List<Bundle> {
        val td = TurnipDriver(context)
        val lm = LinuxVulkanDriverManager(context)
        return registry(context).all.mapNotNull { (id, raw) ->
            runCatching {
                val j = JSONObject(raw as String)
                Bundle(
                    id, j.getString("name"), j.optString("version"), j.getString("android"), j.getString("linux"),
                    j.optString("sourceId"), j.optString("assetKey"), j.optString("pairKind"),
                    j.optString("sha256"), j.optString("tag"), j.optString("supersededBy"),
                )
            }.getOrNull()
        }.filter { td.isInstalled(it.androidId) && lm.isInstalled(it.linuxId) }.sortedBy { it.id }
    }

    fun get(context: Context, id: String): Bundle? = all(context).firstOrNull { it.id == id }

    fun containing(context: Context, driverId: String, linux: Boolean): Bundle? =
        all(context).firstOrNull { (if (linux) it.linuxId else it.androidId) == driverId }

    private fun effectiveDisplay(context: Context, bundle: Bundle): String =
        if (com.droiddeck.launcher.core.DeviceSupport.mali()) TurnipDriver.AUTO else bundle.androidId

    fun active(context: Context): Bundle? {
        val android = SessionPrefs.androidDriver(context)
        val linux = SessionPrefs.linuxDriver(context)
        return all(context).firstOrNull {
            (effectiveDisplay(context, it) == android || it.androidId == android) && it.linuxId == linux
        }
    }

    fun select(context: Context, bundle: Bundle, explicitAndroidPick: Boolean = false): Boolean {
        // Explicit Android-row picks retain their own driver; whole-bundle picks use AUTO on Mali.
        val useSystemDisplay = com.droiddeck.launcher.core.DeviceSupport.mali() && !explicitAndroidPick
        return selectInstalledPair(context, InstalledPair(bundle), useSystemDisplay)
    }

    internal fun selectInstalledPair(context: Context, pair: InstalledPair, useSystemDisplay: Boolean): Boolean =
        activatePair(context, pair, useSystemDisplay, null) != null

    internal class Activation(val displayChanged: Boolean, val keep: Set<String>)

    internal fun activatePair(
        context: Context, pair: InstalledPair, useSystemDisplay: Boolean, auto: DriverPairs.DriverPair?,
    ): Activation? = synchronized(replacementLock) {
        // A queued menu callback can outlive either the bundle or one of its installed halves.
        if (pair.bundleId != null) {
            val installed = get(context, pair.bundleId) ?: return@synchronized null
            if (installed.androidId != pair.androidId || installed.linuxId != pair.linuxId) return@synchronized null
        } else if (!TurnipDriver(context).isInstalled(pair.androidId) ||
            !LinuxVulkanDriverManager(context).isInstalled(pair.linuxId)) {
            return@synchronized null
        }
        val display = if (useSystemDisplay) TurnipDriver.AUTO else pair.androidId
        val previousDisplay = SessionPrefs.androidDriver(context)
        val previousLinux = SessionPrefs.linuxDriver(context)
        val changed = previousDisplay != display
        val trial = if (auto != null) AutoDriverTrial.current(context) else null
        val rollbackDisplay = trial?.previousDisplay ?: previousDisplay
        val rollbackLinux = trial?.previousLinux ?: previousLinux
        if (auto != null) {
            // Protect the displaced pair before publishing the new preferences. A later
            // trial continues to use the last proven pair as its rollback target.
            if (changed || previousLinux != pair.linuxId) AutoDriverTrial.begin(
                context, AutoDriverTrial.release(auto), "${auto.name} ${auto.version}",
                display, pair.linuxId, rollbackDisplay, rollbackLinux,
            )
            val owned = setOf(display, pair.linuxId).filter { it.isNotEmpty() && it != TurnipDriver.AUTO }
            SessionPrefs.setGpuAutoInstalled(context, SessionPrefs.gpuAutoInstalled(context) + owned)
        }
        SessionPrefs.setDriverPair(context, display, pair.linuxId)
        Activation(changed, setOf(rollbackDisplay, rollbackLinux, display, pair.linuxId))
    }

    private fun replacesRemote(replacement: Bundle, previous: Bundle, legacy: Boolean): Boolean =
        replacement.id != previous.id && replacement.sourceId.isNotEmpty() && DriverPairs.isNonAdreno(replacement.pairKind) &&
            ((previous.sourceId == replacement.sourceId && previous.pairKind == replacement.pairKind) ||
                (legacy && previous.sourceId.isEmpty()))

    fun finishRemoteReplacement(context: Context, bundle: Bundle, previousId: String? = null, deferSelection: Boolean = false) {
        if (bundle.sourceId.isEmpty() || !DriverPairs.isNonAdreno(bundle.pairKind)) return
        synchronized(replacementLock) {
            val installed = all(context)
            val replaced = installed.filter { replacesRemote(bundle, it, legacy = it.id == previousId) }
            val pending = queueReplacement(context, bundle, installed, replaced)
            if (!deferSelection && !sessionHeld(context)) {
                val display = SessionPrefs.androidDriver(context)
                val runtime = SessionPrefs.linuxDriver(context)
                if (pending.any { it.androidId == display }) SessionPrefs.setAndroidDriver(context, bundle.androidId)
                if (pending.any { it.linuxId == runtime }) SessionPrefs.setLinuxDriver(context, bundle.linuxId)
            }
        }
    }

    private fun local(context: Context, bundle: Bundle): Boolean =
        bundle.sourceId.isEmpty() && bundle.assetKey.isEmpty() && !TurnipReleases.isDownloaded(context, bundle.id)

    private fun replacesLocal(context: Context, replacement: Bundle, previous: Bundle): Boolean =
        replacement.id != previous.id && local(context, replacement) && local(context, previous) &&
            DriverPairs.isNonAdreno(replacement.tag) &&
            (if (previous.tag.isNotEmpty()) previous.tag == replacement.tag
            else previous.id == LinuxVulkanDriverManager.sanitizeId(replacement.tag))

    private fun matchesReplacement(context: Context, next: Bundle, previous: Bundle): Boolean =
        if (next.sourceId.isEmpty()) replacesLocal(context, next, previous) else replacesRemote(next, previous, legacy = true)

    internal fun hasInstalledReplacement(context: Context, previous: Bundle): Boolean =
        previous.supersededBy.isNotEmpty() &&
            get(context, previous.supersededBy)?.let { matchesReplacement(context, it, previous) } == true

    private fun queueReplacement(
        context: Context, replacement: Bundle, installed: List<Bundle>, replaced: List<Bundle>,
    ): List<Bundle> {
        if (replaced.isEmpty()) return emptyList()
        val replacedIds = replaced.mapTo(HashSet()) { it.id }
        val pending = installed.filter {
            it.id in replacedIds || (it.supersededBy in replacedIds && matchesReplacement(context, replacement, it))
        }
        val saved = registry(context)
        val edit = saved.edit()
        for (bundle in pending + replacement) {
            val raw = saved.getString(bundle.id, null) ?: continue
            val entry = JSONObject(raw)
            if (bundle.id == replacement.id) entry.remove("supersededBy") else entry.put("supersededBy", replacement.id)
            edit.putString(bundle.id, entry.toString())
        }
        edit.apply()
        return pending
    }

    fun finishLocalReplacement(context: Context, replacement: Bundle) {
        if (!DriverPairs.isNonAdreno(replacement.tag) || !local(context, replacement)) return
        synchronized(replacementLock) {
            val installed = all(context)
            queueReplacement(context, replacement, installed, installed.filter { replacesLocal(context, replacement, it) })
        }
    }

    private fun sessionHeld(context: Context): Boolean = SessionState.running ||
        (SessionState.phase != SessionPhase.IDLE && SessionState.phase != SessionPhase.FAILED) || SessionSnapshots.any(context)

    fun retireReplacements(context: Context, activeDisplay: String?) {
        synchronized(SessionState.startLock) {
            if (sessionHeld(context)) return
            synchronized(replacementLock) {
                val installed = all(context).associateBy { it.id }
                val protected = mutableSetOf(SessionPrefs.androidDriver(context), SessionPrefs.linuxDriver(context))
                activeDisplay?.let(protected::add)
                AutoDriverTrial.current(context)?.let { protected.addAll(listOf(it.display, it.linux, it.previousDisplay, it.previousLinux)) }
                val retired = HashSet<String>()
                for (previous in installed.values) {
                    val next = installed[previous.supersededBy] ?: continue
                    if (previous.androidId in protected || previous.linuxId in protected || !matchesReplacement(context, next, previous)) continue
                    remove(context, previous)
                    TurnipReleases.forget(context, previous.id)
                    retired.add(previous.androidId)
                    retired.add(previous.linuxId)
                }
                if (retired.isNotEmpty()) SessionPrefs.setGpuAutoInstalled(context, SessionPrefs.gpuAutoInstalled(context) - retired)
            }
        }
    }

    fun selectDisplay(context: Context, id: String) {
        val left = active(context)
        val previousDisplay = SessionPrefs.androidDriver(context)
        SessionPrefs.setAndroidDriver(context, id)
        if (left != null && previousDisplay != id) SessionPrefs.setLinuxDriver(context, "")
    }

    fun remove(context: Context, bundle: Bundle) {
        synchronized(replacementLock) {
            TurnipDriver(context).remove(bundle.androidId)
            LinuxVulkanDriverManager(context).removeDriver(bundle.linuxId)
            if (SessionPrefs.linuxDriver(context) == bundle.linuxId) SessionPrefs.setLinuxDriver(context, "")
            registry(context).edit().remove(bundle.id).apply()
            Log.i(TAG, "removed bundle ${bundle.id}")
        }
    }

    private fun registry(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
