package com.droiddeck.launcher.gpu

import android.content.Context
import android.net.Uri
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.session.SessionPrefs
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

object DriverBundle {
    private const val TAG = "DriverBundle"
    private const val PREFS = "driver_bundles"
    private const val MANIFEST = "manifest.json"
    private const val MAX_BYTES = 512L shl 20

    class Manifest(val name: String, val version: String, val tag: String, val androidPath: String, val linuxPath: String)

    class Bundle(val id: String, val name: String, val version: String, val androidId: String, val linuxId: String) {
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

    fun install(context: Context, uri: Uri): Bundle {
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

            val base = LinuxVulkanDriverManager.sanitizeId(manifest.tag.ifEmpty { "${manifest.name}-${manifest.version}" })
            get(context, base)?.takeIf { DriverPairs.isNonAdreno(it.id) }?.let { old ->
                Log.i(TAG, "replacing bundle ${old.id} (display ${old.androidId}, runtime ${old.linuxId})")
                remove(context, old)
            }
            val saved = registry(context)
            var id = base
            var n = 2
            while (saved.contains(id)) id = "$base-${n++}"
            val bundle = Bundle(id, manifest.name, manifest.version, androidId, linuxId)
            saved.edit().putString(id, JSONObject().put("name", bundle.name).put("version", bundle.version)
                .put("android", androidId).put("linux", linuxId).toString()).apply()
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
                Bundle(id, j.getString("name"), j.optString("version"), j.getString("android"), j.getString("linux"))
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

    fun select(context: Context, bundle: Bundle, explicitAndroidPick: Boolean = false) {
        // Explicit Android-row picks retain their own driver; whole-bundle picks use AUTO on Mali.
        val androidId = if (com.droiddeck.launcher.core.DeviceSupport.mali() && !explicitAndroidPick) {
            TurnipDriver.AUTO
        } else bundle.androidId
        SessionPrefs.setAndroidDriver(context, androidId)
        SessionPrefs.setLinuxDriver(context, bundle.linuxId)
    }

    /** Persist a single driver-menu row the same way the in-app menus do; returns the bundle applied, if any. */
    fun selectRow(context: Context, id: String, linux: Boolean): Bundle? {
        if (!linux && id == TurnipDriver.AUTO) {
            selectDisplay(context, id)
            if (SessionPrefs.gpuDriverMode(context) != SessionPrefs.GPU_DRIVERS_AUTO) {
                SessionPrefs.setGpuDriverMode(context, SessionPrefs.GPU_DRIVERS_AUTO)
                AutoDriverTrial.reset(context)
            }
            return null
        }
        val bundle = containing(context, id, linux)
        if (bundle != null) select(context, bundle, explicitAndroidPick = !linux)
        else if (linux) SessionPrefs.setLinuxDriver(context, id)
        else selectDisplay(context, id)
        SessionPrefs.setGpuDriverMode(context, SessionPrefs.GPU_DRIVERS_MIX)
        return bundle
    }

    fun selectDisplay(context: Context, id: String) {
        val left = active(context)
        val previousDisplay = SessionPrefs.androidDriver(context)
        SessionPrefs.setAndroidDriver(context, id)
        if (left != null && previousDisplay != id) SessionPrefs.setLinuxDriver(context, "")
    }

    fun remove(context: Context, bundle: Bundle) {
        TurnipDriver(context).remove(bundle.androidId)
        LinuxVulkanDriverManager(context).removeDriver(bundle.linuxId)
        if (SessionPrefs.linuxDriver(context) == bundle.linuxId) SessionPrefs.setLinuxDriver(context, "")
        registry(context).edit().remove(bundle.id).apply()
        Log.i(TAG, "removed bundle ${bundle.id}")
    }

    private fun registry(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
