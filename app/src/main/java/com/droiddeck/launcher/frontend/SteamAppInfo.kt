package com.droiddeck.launcher.frontend

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

object SteamAppInfo {
    private const val TAG = "SteamAppInfo"
    private const val CACHE = "steam-appinfo.json"
    private const val RETRY_AFTER_MS = 7L * 24 * 3600 * 1000
    private const val SCAN_BUFFER_BYTES = 64 * 1024
    private const val MAX_ENTRY_BYTES = 64L * 1024 * 1024
    private const val MAX_STRING_TABLE_BYTES = 128L * 1024 * 1024
    const val SHARED_APP = "228980"

    enum class ControllerSupport { FULL, PARTIAL, NONE }

    class Info(val name: String, val sharedDepots: List<String>, val controller: ControllerSupport? = null)

    private data class FileStamp(
        val path: String,
        val exists: Boolean,
        val mtime: FileTime?,
        val fallbackMtime: Long,
        val length: Long,
        val fileKey: Any?,
    )

    private class CacheSnapshot(val stamp: FileStamp, val json: JSONObject)

    private class LoadedCache(val json: JSONObject, val writable: Boolean)

    private class ScanResult(val infos: Map<Int, Info>, val complete: Boolean, val present: Set<Int>? = null)

    private val cacheLock = Any()
    private val picsLock = Any()
    private var cached: CacheSnapshot? = null

    fun appinfoFile(context: Context) = File(com.droiddeck.launcher.session.SessionPrefs.activeSteamRoot(context), "appcache/appinfo.vdf")

    fun info(context: Context, appId: Int, appinfo: File = appinfoFile(context)): Info? =
        infos(context, listOf(appId), appinfo)[appId]

    fun infos(context: Context, appIds: Collection<Int>, appinfo: File = appinfoFile(context)): Map<Int, Info> =
        synchronized(cacheLock) {
            if (appIds.isEmpty()) return emptyMap()
            val loaded = loadCache(context)
            val cache = loaded.json
            val now = System.currentTimeMillis()
            val mtime = appinfo.lastModified()
            val result = LinkedHashMap<Int, Info>()
            val seen = HashSet<Int>(appIds.size)
            val toRead = LinkedHashSet<Int>()
            val previousEntries = HashMap<Int, JSONObject>()
            for (appId in appIds) {
                if (!seen.add(appId)) continue
                val known = cache.optJSONObject(appId.toString())
                if (known != null) {
                    if (!known.optBoolean("miss")) {
                        val controller = ControllerSupport.entries.firstOrNull { it.name == known.optString("controller") }
                        result[appId] = Info(known.optString("name"), known.optJSONArray("depots").strings(), controller)
                        continue
                    }
                    if (now - known.optLong("at") < RETRY_AFTER_MS && known.optLong("mtime") == mtime) continue
                    previousEntries[appId] = known
                }
                toRead.add(appId)
            }
            if (toRead.isEmpty()) return result
            val scan = scanAll(appinfo, toRead)
            var cacheChanged = false
            for (appId in toRead) {
                val info = scan.infos[appId]
                if (info != null) result[appId] = info
                if (!loaded.writable) continue
                if (info == null && !scan.complete) continue
                val entry = JSONObject().put("at", now).put("mtime", mtime)
                previousEntries[appId]?.optLong("picsAt")?.takeIf { it > 0 }?.let { entry.put("picsAt", it) }
                if (info == null) {
                    entry.put("miss", true)
                } else {
                    entry.put("name", info.name).put("depots", JSONArray(info.sharedDepots)).put("controller", info.controller?.name)
                }
                cache.put(appId.toString(), entry)
                cacheChanged = true
            }
            if (cacheChanged) writeCache(context, cache)
            result
        }

    @androidx.annotation.VisibleForTesting
    internal var pics: (List<Int>) -> Map<Int, Info?>? = { SteamPics.lookup(it) }

    fun needLookup(context: Context, appIds: List<Int>): List<Int> = synchronized(cacheLock) {
        val distinct = appIds.distinct().filter { it > 0 }
        if (distinct.isEmpty()) return emptyList()
        val resolved = infos(context, distinct)
        val wanted = distinct.filter { it !in resolved }
        if (wanted.isEmpty()) return emptyList()
        val cache = loadCache(context).json
        val now = System.currentTimeMillis()
        wanted.filter { now - (cache.optJSONObject(it.toString())?.optLong("picsAt") ?: 0L) >= RETRY_AFTER_MS }
    }

    fun lookup(context: Context, appIds: List<Int>): Boolean = synchronized(picsLock) {
        val need = needLookup(context, appIds)
        if (need.isEmpty()) return false
        val answers = pics(need) ?: return false
        synchronized(cacheLock) {
            val loaded = loadCache(context)
            if (!loaded.writable) return false
            val cache = loaded.json
            val now = System.currentTimeMillis()
            val mtime = appinfoFile(context).lastModified()
            var changed = false
            for (id in need) {
                val existing = cache.optJSONObject(id.toString())
                if (existing != null && !existing.optBoolean("miss")) continue
                val info = answers[id]
                val entry = JSONObject().put("at", now).put("mtime", mtime).put("picsAt", now)
                if (info == null) entry.put("miss", true) else entry.put("name", info.name).put("depots", JSONArray(info.sharedDepots)).put("source", "pics")
                cache.put(id.toString(), entry)
                changed = true
            }
            if (!changed) false else writeCache(context, cache)
        }
    }

    fun state(context: Context, appId: Int): String = synchronized(cacheLock) {
        loadCache(context).json.optJSONObject(appId.toString())?.let { if (it.optBoolean("miss")) "miss" else "hit" } ?: "none"
    }

    private fun fileStamp(file: File): FileStamp? {
        if (File(file.path + ".bak").exists()) return null
        val path = file.absolutePath
        if (!file.exists()) return FileStamp(path, exists = false, mtime = null, fallbackMtime = 0L, length = 0L, fileKey = null)
        val attrs = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java) }.getOrNull()
        return FileStamp(
            path = path,
            exists = true,
            mtime = attrs?.lastModifiedTime(),
            fallbackMtime = if (attrs == null) file.lastModified() else 0L,
            length = attrs?.size() ?: file.length(),
            fileKey = attrs?.fileKey(),
        )
    }

    private fun loadCache(context: Context): LoadedCache {
        val file = File(context.filesDir, CACHE)
        val stamp = fileStamp(file)
        val current = cached
        if (stamp != null && current != null && current.stamp == stamp) return LoadedCache(current.json, writable = true)
        if (stamp != null && !stamp.exists) {
            val empty = JSONObject()
            cached = CacheSnapshot(stamp, empty)
            return LoadedCache(empty, writable = true)
        }
        val raw = try {
            AtomicFile(file).readFully().toString(Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "cache read: ${e.javaClass.simpleName}")
            cached = null
            return LoadedCache(JSONObject(), writable = false)
        }
        val parsed = try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.w(TAG, "cache parse: ${e.javaClass.simpleName}")
            cached = null
            return LoadedCache(JSONObject(), writable = true)
        }
        val after = stamp ?: fileStamp(file)
        cached = if (after != null) CacheSnapshot(after, parsed) else null
        return LoadedCache(parsed, writable = true)
    }

    private fun writeCache(context: Context, cache: JSONObject): Boolean {
        val file = File(context.filesDir, CACHE)
        cached = null
        val atomic = AtomicFile(file)
        var out: FileOutputStream? = null
        return try {
            out = atomic.startWrite()
            out.write(cache.toString().toByteArray())
            atomic.finishWrite(out)
            true
        } catch (e: Exception) {
            Log.w(TAG, "cache write: ${e.javaClass.simpleName}")
            out?.let { atomic.failWrite(it) }
            cached = null
            false
        }
    }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }

    private class ControllerIndex(val stamp: FileStamp) {
        val offsets = HashMap<Int, Pair<Long, Int>>()
        val values = HashMap<Int, ControllerSupport?>()
        var table: java.lang.ref.SoftReference<StringTable>? = null
        var indexed = false
    }

    private var controllerIndex: ControllerIndex? = null

    @Synchronized
    internal fun controllerSupport(file: File, appId: Int): ControllerSupport? {
        if (appId <= 0) return null
        val stamp = fileStamp(file)?.takeIf { it.exists } ?: return null
        val index = controllerIndex?.takeIf { it.stamp == stamp } ?: ControllerIndex(stamp)
        if (appId in index.values) return index.values[appId]
        if (index.indexed && appId !in index.offsets) return null
        val scan = scanAll(file, setOf(appId), index = index)
        if (!scan.complete || fileStamp(file) != stamp) return null
        index.indexed = true
        controllerIndex = index
        return index.values.getOrPut(appId) { scan.infos[appId]?.controller }
    }

    @Suppress("UNCHECKED_CAST")
    private fun readTextControllers(channel: FileChannel, length: Long, index: ControllerIndex) {
        if (length > 2 * 1024 * 1024) return
        channel.position(0)
        val bytes = ByteBuffer.allocate(length.toInt())
        while (bytes.hasRemaining()) if (channel.read(bytes) < 0) throw EOFException()
        bytes.flip()
        val text = Charsets.UTF_8.newDecoder().decode(bytes).toString().removePrefix("\uFEFF")
        require('\u0000' !in text)
        val tree = SteamPics.KeyValues(text, strict = true).read()
        val root = tree["appinfo"] as? Map<String, Any> ?: tree
        if ("appid" in root) {
            val id = (root["appid"] as? String)?.toIntOrNull() ?: return
            index.values[id] = infoOf(root).controller
        } else {
            for ((key, value) in root) {
                val id = key.toIntOrNull() ?: continue
                val app = value as? Map<String, Any> ?: continue
                if ("appid" in app && app["appid"] != id.toString()) continue
                index.values[id] = infoOf(app).controller
            }
        }
    }

    internal fun read(file: File, appId: Int): Info? = readAll(file, setOf(appId))[appId]

    internal fun readAll(file: File, appIds: Set<Int>): Map<Int, Info> = scanAll(file, appIds).infos

    fun cached(file: File, appId: Int): Boolean? {
        val scan = scanAll(file, setOf(appId), bodies = false)
        val present = scan.present ?: return null
        return when {
            appId in present -> true
            scan.complete -> false
            else -> null
        }
    }

    private fun scanAll(file: File, appIds: Set<Int>, bodies: Boolean = true, index: ControllerIndex? = null): ScanResult {
        val wanted = appIds.filterTo(HashSet(appIds.size)) { it > 0 }
        if (wanted.isEmpty() || !file.isFile) return ScanResult(emptyMap(), complete = true)
        return try {
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                val fileLen = channel.size()
                if (fileLen < 8L) return ScanResult(emptyMap(), complete = true)
                val reader = ChannelReader(channel)
                val magic = reader.readInt()
                val version = magic and 0xFF
                if (magic ushr 8 != 0x075644 || version !in 0x27..0x29) {
                    if (index != null) readTextControllers(channel, fileLen, index)
                    return ScanResult(emptyMap(), complete = true)
                }
                reader.skip(4L)
                val tableAt = if (version >= 0x29) {
                    if (fileLen < 16L) return ScanResult(emptyMap(), complete = true)
                    reader.readLong()
                } else -1L
                if (version >= 0x29 && (tableAt < 16L || tableAt + 4L > fileLen)) return ScanResult(emptyMap(), complete = false)
                val recordsEnd = if (version >= 0x29) tableAt else fileLen
                val fixed = if (version >= 0x28) 4 + 4 + 8 + 20 + 4 + 20 else 4 + 4 + 8 + 20 + 4
                val seen = HashSet<Int>(wanted.size)
                val rawBodies = LinkedHashMap<Int, ByteArray>()
                var complete = true
                try {
                    if (index?.indexed == true) {
                        val id = wanted.single()
                        val (offset, length) = index.offsets.getValue(id)
                        reader.skip(offset - reader.pos)
                        rawBodies[id] = reader.readBytes(length)
                    }
                    while (index?.indexed != true && (index != null || seen.size < wanted.size) && reader.pos + 4L <= recordsEnd) {
                        val id = reader.readInt()
                        if (id == 0) break
                        if (reader.pos + 4L > recordsEnd) {
                            complete = false
                            break
                        }
                        val size = reader.readInt().toLong() and 0xFFFFFFFFL
                        if (size > recordsEnd - reader.pos) {
                            complete = false
                            break
                        }
                        if (index != null && size in fixed.toLong()..MAX_ENTRY_BYTES) {
                            require(index.offsets.size < 250_000)
                            index.offsets[id] = reader.pos + fixed to (size - fixed).toInt()
                        }
                        if (id in wanted && seen.add(id)) {
                            if (bodies && size in fixed.toLong()..MAX_ENTRY_BYTES) {
                                reader.skip(fixed.toLong())
                                rawBodies[id] = reader.readBytes((size - fixed).toInt())
                            } else {
                                reader.skip(size)
                            }
                        } else {
                            reader.skip(size)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
                    complete = false
                }
                if (rawBodies.isEmpty()) return ScanResult(emptyMap(), complete = complete, present = seen)
                val keyAt: ((Int) -> String)? = if (version >= 0x29) {
                    val table = index?.table?.get() ?: runCatching { readStringTable(channel, fileLen, tableAt) }
                        .onFailure { Log.w(TAG, "appinfo: ${it.javaClass.simpleName}") }
                        .getOrNull()
                        ?: return ScanResult(emptyMap(), complete = false)
                    index?.table = java.lang.ref.SoftReference(table)
                    table::get
                } else null
                val out = LinkedHashMap<Int, Info>(rawBodies.size)
                for ((id, kvBytes) in rawBodies) {
                    runCatching {
                        val kv = ByteBuffer.wrap(kvBytes).order(ByteOrder.LITTLE_ENDIAN)
                        val tree = readMapWithKeys(kv, keyAt, strict = index != null)
                        @Suppress("UNCHECKED_CAST")
                        val app = (tree.field("appinfo") as? Map<String, Any>) ?: tree
                        val embedded = app.field("appid")
                        if (embedded == null || embedded == id.toString()) out[id] = infoOf(app)
                    }.onFailure { Log.w(TAG, "appinfo: ${it.javaClass.simpleName}") }
                }
                ScanResult(out, complete = complete, present = seen)
            }
        } catch (e: Exception) {
            Log.w(TAG, "appinfo: ${e.javaClass.simpleName}")
            ScanResult(emptyMap(), complete = false)
        }
    }

    private class ChannelReader(private val channel: FileChannel, bufferSize: Int = SCAN_BUFFER_BYTES) {
        private val buf: ByteBuffer = ByteBuffer.allocate(bufferSize).order(ByteOrder.LITTLE_ENDIAN).apply { limit(0) }
        var pos: Long = 0L
            private set

        private fun ensure(need: Int) {
            if (buf.remaining() >= need) return
            buf.compact()
            while (buf.position() < need) {
                val n = channel.read(buf)
                if (n < 0) throw EOFException()
            }
            buf.flip()
        }

        fun readInt(): Int {
            ensure(4)
            val v = buf.int
            pos += 4L
            return v
        }

        fun readLong(): Long {
            ensure(8)
            val v = buf.long
            pos += 8L
            return v
        }

        fun skip(n: Long) {
            if (n <= 0L) return
            val rem = buf.remaining().toLong()
            if (n <= rem) {
                buf.position(buf.position() + n.toInt())
            } else {
                val target = pos + n
                buf.position(0)
                buf.limit(0)
                channel.position(target)
            }
            pos += n
        }

        fun readBytes(len: Int): ByteArray {
            val out = ByteArray(len)
            var off = 0
            val take = minOf(len, buf.remaining())
            if (take > 0) {
                buf.get(out, 0, take)
                off += take
                pos += take.toLong()
            }
            if (off < len) {
                val dst = ByteBuffer.wrap(out, off, len - off)
                while (dst.hasRemaining()) {
                    val n = channel.read(dst)
                    if (n < 0) throw EOFException()
                    pos += n.toLong()
                }
            }
            return out
        }
    }

    private class StringTable(private val bytes: ByteArray, private val offsets: IntArray, private val count: Int) {
        private val decoded = HashMap<Int, String>()

        operator fun get(index: Int): String {
            if (index !in 0 until count) return ""
            return decoded.getOrPut(index) {
                val start = offsets[index]
                String(bytes, start, offsets[index + 1] - start - 1, Charsets.UTF_8)
            }
        }
    }

    private fun Map<String, Any>.field(key: String) =
        get(key) ?: entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    @Suppress("UNCHECKED_CAST")
    internal fun infoOf(app: Map<String, Any>): Info {
        val common = app.field("common") as? Map<String, Any>
        val name = common?.get("name") as? String ?: ""
        val controller = when ((common?.field("controller_support") as? String)?.lowercase()) {
            "full" -> ControllerSupport.FULL
            "partial" -> ControllerSupport.PARTIAL
            "none" -> ControllerSupport.NONE
            else -> null
        }
        val depots = (app["depots"] as? Map<String, Any>).orEmpty()
        val shared = depots.mapNotNull { (key, value) ->
            val depot = value as? Map<String, Any> ?: return@mapNotNull null
            key.takeIf { (depot["depotfromapp"] as? String) == SHARED_APP || (key in SteamRedists.DEPOTS && depot["sharedinstall"] != null) }
        }
        return Info(name, shared, controller)
    }

    private fun readStringTable(channel: FileChannel, fileLen: Long, at: Long): StringTable? {
        channel.position(at)
        val countBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        while (countBuf.hasRemaining()) {
            if (channel.read(countBuf) < 0) throw EOFException()
        }
        countBuf.flip()
        val count = countBuf.int
        val restLen = fileLen - at - 4L
        if (count < 0 || restLen < 0L || restLen > MAX_STRING_TABLE_BYTES || (count > 0 && restLen == 0L)) {
            return null
        }
        if (count == 0) return StringTable(ByteArray(0), IntArray(1), 0)
        val rest = ByteArray(restLen.toInt())
        val restBuf = ByteBuffer.wrap(rest)
        while (restBuf.hasRemaining()) {
            if (channel.read(restBuf) < 0) throw EOFException()
        }
        val maxCount = minOf(count, rest.size)
        val offsets = IntArray(maxCount + 1)
        var found = 0
        offsets[0] = 0
        for (i in rest.indices) {
            if (found == maxCount) break
            if (rest[i] == 0.toByte()) {
                found++
                offsets[found] = i + 1
            }
        }
        return StringTable(rest, offsets, found)
    }

    private fun cstring(b: ByteBuffer): String {
        val start = b.position()
        while (b.get() != 0.toByte()) { }
        val bytes = ByteArray(b.position() - start - 1)
        b.position(start); b.get(bytes); b.get()
        return String(bytes, Charsets.UTF_8)
    }

    /** With [strict], a map that runs out of bytes or holds an unknown type throws instead of returning what was read. */
    internal fun readMap(b: ByteBuffer, strings: List<String>?, strict: Boolean = false): Map<String, Any> =
        readMapWithKeys(b, if (strings != null) { i -> strings.getOrElse(i) { "" } } else null, strict)

    private fun readMapWithKeys(b: ByteBuffer, keyAt: ((Int) -> String)?, strict: Boolean = false): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        var hasAppId = false
        while (b.hasRemaining()) {
            val type = b.get().toInt() and 0xFF
            if (type == 0x08) return out
            val key = if (keyAt != null) keyAt(b.int) else cstring(b)
            if (key.equals("appid", ignoreCase = true)) {
                require(!hasAppId) { "duplicate VDF appid" }
                hasAppId = true
            }
            when (type) {
                0x00 -> out[key] = readMapWithKeys(b, keyAt, strict)
                0x01 -> out[key] = cstring(b)
                0x02 -> out[key] = b.int.toString()
                0x03 -> out[key] = b.float.toString()
                0x07, 0x0A -> out[key] = b.long.toString()
                else -> if (strict) throw IllegalArgumentException("unknown VDF type $type") else return out
            }
        }
        if (strict) throw IllegalArgumentException("unterminated VDF map")
        return out
    }
}
