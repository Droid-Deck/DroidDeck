package com.droiddeck.launcher.gpu

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.GameStorage
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest

object Lossless {
    data class State(val owned: Boolean, val ready: Boolean) {
        companion object {
            val NONE = State(owned = false, ready = false)
        }
    }

    private const val TAG = "Lossless"
    private const val PREFS = "lossless"
    private const val KEY_OWNED = "owned"
    private const val KEY_ID = "id"
    private const val KEY_SOURCE = "source"
    private const val SOURCE_STEAM = "STEAM"
    private const val KEY_STEAM_STAMP = "steamStamp"
    private const val STEAM_MANIFEST = "steamapps/appmanifest_993090.acf"
    private const val STEAM_DLL = "steamapps/common/Lossless Scaling/Lossless.dll"
    private const val UNCHANGED = -1

    fun state(context: Context) = State(owned(context), cacheFile(context)?.isFile == true)

    fun owned(context: Context): Boolean {
        if (prefs(context).getBoolean(KEY_OWNED, false)) return true
        if (!ownedFlag(context).exists()) return false
        markOwned(context)
        return true
    }

    fun cacheFile(context: Context): File? = steamCacheId(context)?.let { cacheFor(context, it) }

    private fun steamCacheId(context: Context): String? = prefs(context).let {
        if (it.getString(KEY_SOURCE, null) == SOURCE_STEAM) it.getString(KEY_ID, null) else null
    }

    @Synchronized
    fun sync(context: Context): Int {
        val settings = prefs(context)
        if (steamCacheId(context) == null && settings.contains(KEY_ID)) {
            settings.edit().remove(KEY_ID).remove(KEY_SOURCE).remove(KEY_STEAM_STAMP).apply()
        }
        val steam = steamDll(context)
        if (steam != null) {
            markOwned(context)
            val stamp = "${steam.length()}:${steam.lastModified()}"
            if (stamp != settings.getString(KEY_STEAM_STAMP, null)) {
                val status = adoptSteamDll(context, steam)
                if (status != LsfgNative.STATUS_OK && status != UNCHANGED) {
                    Log.w(TAG, "Steam copy $steam not taken: ${statusName(status)}")
                }
                settings.edit().putString(KEY_STEAM_STAMP, stamp).apply()
            }
        }
        return ensureBuilt(context)
    }

    private fun ensureBuilt(context: Context): Int {
        val cache = cacheFile(context) ?: return LsfgNative.STATUS_NOT_INSTALLED
        if (usable(cache)) return LsfgNative.STATUS_OK
        val dll = storedDll(context)
        if (!dll.isFile) return LsfgNative.STATUS_NOT_INSTALLED
        return build(dll, cache)
    }

    private fun adoptSteamDll(context: Context, source: File): Int {
        val staged = File(dir(context).apply { mkdirs() }, "Lossless.dll.staged")
        try {
            val id = copyHashing(source, staged)
            if (id == steamCacheId(context) && usable(cacheFor(context, id))) return UNCHANGED
            val cache = cacheFor(context, id)
            var status = LsfgNative.nativeValidateDll(staged.path)
            if (status == LsfgNative.STATUS_OK) status = build(staged, cache)
            if (status != LsfgNative.STATUS_OK) {
                cache.delete()
                return status
            }
            if (!staged.renameTo(storedDll(context))) {
                cache.delete()
                return LsfgNative.STATUS_CACHE_UNUSABLE
            }
            prefs(context).edit().putString(KEY_ID, id).putString(KEY_SOURCE, SOURCE_STEAM).apply()
            removeStale(context, id)
            Log.i(TAG, "Steam Lossless.dll from $source ready as $id")
            return LsfgNative.STATUS_OK
        } catch (e: java.io.IOException) {
            Log.w(TAG, "could not copy $source", e)
            return LsfgNative.STATUS_UNREADABLE_FILE
        } catch (t: Throwable) {
            Log.e(TAG, "could not take $source", t)
            return LsfgNative.STATUS_CACHE_UNUSABLE
        } finally {
            staged.delete()
        }
    }

    private fun build(dll: File, cache: File): Int = try {
        val status = LsfgNative.nativeBuildCache(dll.path, cache.path, true)
        Log.i(TAG, "shader cache ${cache.name}: ${statusName(status)}" +
            if (status == LsfgNative.STATUS_OK) " (${LsfgNative.nativeVariantName(LsfgNative.nativeCacheVariant(cache.path))})" else "")
        status
    } catch (t: Throwable) {
        Log.e(TAG, "shader cache ${cache.name}", t)
        LsfgNative.STATUS_CACHE_UNUSABLE
    }

    private fun usable(cache: File): Boolean = cache.isFile &&
        runCatching { LsfgNative.nativeCacheVariant(cache.path) != LsfgNative.VARIANT_NONE }.getOrDefault(false)

    private fun copyHashing(source: File, target: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            DigestOutputStream(target.outputStream(), digest).use { output -> input.copyTo(output) }
        }
        return digest.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    private fun removeStale(context: Context, keep: String) {
        File(context.filesDir, "lsfg-native").deleteRecursively()
        dir(context).listFiles { f -> f.name.startsWith("shaders-") && f.name != cacheFor(context, keep).name }
            ?.forEach { it.delete() }
    }

    private fun steamDll(context: Context): File? {
        val libraries = listOfNotNull(
            File(LinuxRuntime.rootDir(context), "root/.local/share/Steam"),
            File(LinuxRuntime.rootDir(context), "root/.droiddeck-x64/.local/share/Steam"),
            GameStorage.effective(context)?.path?.let(::File),
            GameStorage.x64CardLibrary(context),
        ) + com.droiddeck.launcher.frontend.AddedGames.roots(context).map { it.host }
        return installedSteamDll(libraries)
    }

    internal fun installedSteamDll(libraries: List<File>): File? =
        libraries.asSequence().filter { File(it, STEAM_MANIFEST).isFile }
            .map { File(it, STEAM_DLL) }.filter { it.isFile }.maxByOrNull { it.lastModified() }

    private fun markOwned(context: Context) {
        if (!prefs(context).getBoolean(KEY_OWNED, false)) prefs(context).edit().putBoolean(KEY_OWNED, true).apply()
    }

    private fun statusName(status: Int): String =
        runCatching { LsfgNative.nativeStatusName(status) }.getOrDefault("status $status")

    private fun ownedFlag(context: Context) = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck/lossless-owned")
    private fun dir(context: Context) = File(context.filesDir, "lsfg")
    private fun storedDll(context: Context) = File(dir(context), "Lossless.dll")
    private fun cacheFor(context: Context, id: String) = File(dir(context), "shaders-$id.cache")
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
