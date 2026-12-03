package com.droiddeck.launcher.stores

import android.util.Log
import com.droiddeck.launcher.stores.epic.EpicSaveSync
import com.droiddeck.launcher.stores.epic.PublishCommitUnknown
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.json.JSONArray
import org.json.JSONObject

class CloudFile(val name: String, var modifiedMs: Long, var md5: String? = null, val readLink: String? = null)

class CloudPut(val modifiedMs: Long, val md5: String?)

interface CloudTransport {
    /** False when [CloudFile.md5] is a version the service assigns rather than a digest of the content. */
    val contentDigests: Boolean get() = true
    fun committed(name: String): CloudFile? = null
    fun wants(name: String): Boolean = true
    fun deleted(file: CloudFile): Boolean = false
    fun list(): List<CloudFile>
    fun details(file: CloudFile) {}
    fun get(file: CloudFile): Pair<ByteArray, Long>
    fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long> = emptyMap()): Map<String, Long>

    /** Uploads from files so a transport can stream instead of holding every save in memory. */
    fun putFiles(files: Map<String, File>, modifiedMs: Map<String, Long> = emptyMap()): Map<String, CloudPut> {
        val data = files.mapValues { it.value.readBytes() }
        val digests = data.mapValues { md5Hex(it.value) }
        return put(data, modifiedMs).mapValues { (name, modified) -> CloudPut(modified, digests.getValue(name)) }
    }
}

private const val TIMEOUT = 30_000

private fun open(url: String, method: String, token: String?, ua: String): HttpURLConnection =
    (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = TIMEOUT
        readTimeout = TIMEOUT
        setRequestProperty("User-Agent", ua)
        if (token != null) setRequestProperty("Authorization", "Bearer $token")
    }

private fun HttpURLConnection.body(): ByteArray = inputStream.use { input ->
    ByteArrayOutputStream().also { input.copyTo(it) }.toByteArray()
}

private fun httpDate(s: String?): Long = try {
    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.parse(s!!.trim())?.time ?: -1L
} catch (e: Exception) { -1L }

private val SECRET_PARAM = Regex("(?i)(token|secret|code|password|authorization)([\"']?\\s*[:=]\\s*[\"']?)[^\\s&\"',;}]+")
private val BEARER = Regex("(?i)bearer\\s+\\S+")
private val URL_TEXT = Regex("(?i)https?://(?:[^/\\s?#@]*@)?([^/\\s?#@]+)[^\\s]*")
private val LONG_TOKEN = Regex("[A-Za-z0-9._~+/=-]{32,}")
private val SPACES = Regex("\\s+")
private const val DETAIL_MAX = 400

internal fun scrubCloudText(text: String, longTokens: Boolean = true): String = text
    .replace(BEARER, "Bearer <redacted>")
    .replace(URL_TEXT) { it.groupValues[1] }
    .replace(SECRET_PARAM) { it.groupValues[1] + it.groupValues[2] + "<redacted>" }
    .let { if (longTokens) it.replace(LONG_TOKEN, "<redacted>") else it }
    .replace(SPACES, " ")
    .trim()

internal fun cloudFailureDetail(e: Throwable): String {
    val parts = ArrayList<String>()
    var t: Throwable? = e
    while (t != null && parts.size < 3) {
        val message = t.message?.let { scrubCloudText(it, longTokens = false) }.orEmpty()
        parts += if (message.isEmpty()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $message"
        t = t.cause?.takeIf { it !== t }
    }
    return parts.joinToString(" <- ").take(DETAIL_MAX)
}

private const val SNIPPET_READ_MAX = 4096
private const val SNIPPET_MAX = 120

private data class CloudErrorPrefix(val text: String, val truncated: Boolean) {
    fun snippet(): String {
        val safe = if (truncated) text.substring(0, text.indexOfLast { it.isWhitespace() }.coerceAtLeast(0)) else text
        return scrubCloudText(safe).take(SNIPPET_MAX)
    }
}

private fun cloudErrorPrefix(input: InputStream?): CloudErrorPrefix {
    if (input == null) return CloudErrorPrefix("", false)
    return input.use { stream ->
        val buffer = ByteArray(SNIPPET_READ_MAX + 1)
        var read = 0
        while (read < buffer.size) {
            val n = stream.read(buffer, read, buffer.size - read)
            if (n < 0) break
            read += n
        }
        CloudErrorPrefix(buffer.decodeToString(0, minOf(read, SNIPPET_READ_MAX)), read > SNIPPET_READ_MAX)
    }
}

internal fun cloudErrorSnippet(input: InputStream?): String =
    cloudErrorPrefix(input).snippet()

private fun HttpURLConnection.errorSnippet(): String =
    runCatching { cloudErrorSnippet(errorStream) }.getOrDefault("")

private fun httpFailure(step: String, name: String?, code: Int, error: String): java.io.IOException =
    java.io.IOException(buildString {
        append("GOG cloud ").append(step).append(" HTTP ").append(code)
        if (name != null) append(" file=").append(name)
        if (error.isNotEmpty()) append(" body=").append(error)
    })

internal fun isGzip(data: ByteArray) =
    data.size >= 10 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte() && data[2] == 0x08.toByte()

internal fun gunzip(data: ByteArray): ByteArray? = try {
    java.util.zip.GZIPInputStream(data.inputStream()).use { it.readBytes() }
} catch (e: Exception) { null }

/** Same gzip GOG uses on PUT: deflate level 6, mtime 0, OS Unix. */
private val GOG_GZIP_HEADER = byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 3)

internal fun gzipGogPut(data: ByteArray): ByteArray {
    val deflater = Deflater(6, true)
    val raw = ByteArrayOutputStream()
    try {
        deflater.setInput(data)
        deflater.finish()
        val buf = ByteArray(512)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) raw.write(buf, 0, n)
        }
    } finally {
        deflater.end()
    }
    val crc = CRC32().also { it.update(data) }
    return ByteArrayOutputStream(18 + raw.size()).apply {
        write(GOG_GZIP_HEADER)
        write(raw.toByteArray())
        writeIntLe(crc.value.toInt())
        writeIntLe(data.size)
    }.toByteArray()
}

private fun OutputStream.writeIntLe(v: Int) {
    write(v and 0xff)
    write(v ushr 8 and 0xff)
    write(v ushr 16 and 0xff)
    write(v ushr 24 and 0xff)
}

internal fun gogDecodeCloudBody(data: ByteArray, contentEncoding: String?): ByteArray {
    val encodings = contentEncoding.orEmpty().split(',').map { it.trim().lowercase() }
    if ("gzip" in encodings || "x-gzip" in encodings) {
        if (!isGzip(data)) return data
        return gunzip(data) ?: throw java.io.IOException("Invalid GOG cloud gzip body")
    }
    if (!isGzip(data)) return data
    val inflated = gunzip(data) ?: return data
    return if (gzipGogPut(inflated).contentEquals(data)) inflated else data
}

internal fun isoDate(s: String?): Long {
    if (s == null) return -1L
    return runCatching { java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli() }
        .recoverCatching { java.time.LocalDateTime.parse(s).toInstant(java.time.ZoneOffset.UTC).toEpochMilli() }
        .getOrDefault(-1L)
}

class NoCloudSaves : Exception("no cloud saves")

class CloudChanged(val sent: Map<String, Long>, val unsent: List<String>) : Exception("cloud saves changed since they were read")

internal fun splitGogName(name: String): Pair<String?, String> {
    val slash = name.indexOf('/')
    return if (slash <= 0 || slash == name.length - 1) null to name
    else name.substring(0, slash) to name.substring(slash + 1)
}

internal fun gogRelativeNames(files: List<CloudFile>, location: String?): Pair<String?, List<CloudFile>> {
    val locations = files.mapNotNull { splitGogName(it.name).first }.distinct()
    val allPrefixed = files.isNotEmpty() && files.all { splitGogName(it.name).first != null }
    val chosen = when {
        location != null && (location in locations || allPrefixed) -> location
        location == null && allPrefixed -> locations.singleOrNull()
        else -> null
    } ?: return null to files
    return chosen to files.mapNotNull { file ->
        val (dir, rel) = splitGogName(file.name)
        if (dir == chosen) CloudFile(rel, file.modifiedMs, file.md5, file.readLink) else null
    }
}

private fun md5Hex(data: ByteArray): String =
    java.security.MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

private class GzipFile(val length: Long, val rawMd5: String, val etag: String)

/** Streams the same gzip framing as [gzipGogPut] into [dst] without reading the save into memory. */
private fun gzipFile(src: File, dst: File): GzipFile {
    val raw = java.security.MessageDigest.getInstance("MD5")
    val compressed = java.security.MessageDigest.getInstance("MD5")
    val crc = CRC32()
    var size = 0L
    val file = FileOutputStream(dst)
    val out = DigestOutputStream(file, compressed)
    try {
        out.write(GOG_GZIP_HEADER)
        val deflater = Deflater(6, true)
        try {
            val deflate = DeflaterOutputStream(out, deflater, 64 * 1024)
            src.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    raw.update(buf, 0, n)
                    crc.update(buf, 0, n)
                    size += n
                    deflate.write(buf, 0, n)
                }
            }
            deflate.finish()
        } finally {
            deflater.end()
        }
        out.writeIntLe(crc.value.toInt())
        out.writeIntLe(size.toInt())
        out.flush()
        return GzipFile(dst.length(), raw.digest().toHex(), compressed.digest().toHex())
    } finally {
        out.close()
    }
}

internal const val GOG_DELETED_MD5 = "aadd86936a80ee8a369579c3926f1b3c"

internal const val GOG_CLOUD_UA = "GOGGalaxyCommunicationService/2.0.13.27 (Windows_32bit) dont_sync_marker/true installation_source/gog"

/** GOG Galaxy parses `X-Object-Meta-LocalLastModified`; objects without it fail as "invalid data". */
private val GOG_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx", Locale.US)

private fun gogStamp(ms: Long): String =
    Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).format(GOG_STAMP)

class GogCloud(
    private val userId: String,
    private val clientId: String,
    private val token: String,
    private val location: String? = null,
    baseUrl: String? = null,
    private val tempDir: File? = null,
) : CloudTransport {
    private val base = baseUrl ?: "https://cloudstorage.gog.com/v1/$userId/$clientId"
    private val ua = GOG_CLOUD_UA
    private var prefix: String? = location?.let { "$it/" }

    private fun key(name: String) = URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    private fun cloudKey(name: String) = key((prefix ?: "") + name)

    override fun deleted(file: CloudFile): Boolean = file.md5.equals(GOG_DELETED_MD5, ignoreCase = true)

    override fun list(): List<CloudFile> {
        val c = open(base, "GET", token, ua)
        c.setRequestProperty("Accept", "application/json")
        val code = c.responseCode
        if (code == 404) { c.disconnect(); return emptyList() }
        if (code !in 200..299) {
            val err = runCatching { cloudErrorPrefix(c.errorStream) }.getOrDefault(CloudErrorPrefix("", false))
            c.disconnect()
            if ("not_enabled_for_client" in err.text || "disabled" in err.text) throw NoCloudSaves()
            throw httpFailure("list", null, code, err.snippet())
        }
        val text = c.body().decodeToString().trim()
        c.disconnect()
        if (text.isEmpty() || text == "[]") return emptyList()
        val raw = if (text.startsWith("[")) {
            val a = JSONArray(text)
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { o ->
                val n = o.optString("name").ifEmpty { return@mapNotNull null }
                val lm = o.optLong("last_modified", 0L)
                val iso = isoDate(o.optString("last_modified").takeIf { it.isNotEmpty() })
                CloudFile(n, when {
                    lm > 1_000_000_000_000L -> lm
                    lm > 0 -> lm * 1000
                    iso > 0 -> iso
                    else -> -1L
                }, o.optString("hash").trim().ifEmpty { null })
            }
        } else {
            text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { CloudFile(it, -1L) }
        }
        return relative(raw)
    }

    private fun relative(raw: List<CloudFile>): List<CloudFile> {
        val (chosen, files) = gogRelativeNames(raw, location)
        prefix = chosen?.let { "$it/" }
        return files
    }

    override fun details(file: CloudFile) {
        if (file.modifiedMs > 0 && file.md5 != null) return
        val c = open("$base/${cloudKey(file.name)}", "HEAD", token, ua)
        if (c.responseCode in 200..299) {
            httpDate(c.getHeaderField("Last-Modified")).takeIf { it > 0 }?.let { file.modifiedMs = it }
            c.getHeaderField("ETag")?.replace("\"", "")?.trim()?.ifEmpty { null }?.let { file.md5 = it }
        }
        c.disconnect()
    }

    override fun get(file: CloudFile): Pair<ByteArray, Long> {
        val c = open("$base/${cloudKey(file.name)}", "GET", token, ua)
        c.setRequestProperty("Accept-Encoding", "identity")
        if (c.responseCode !in 200..299) {
            val code = c.responseCode
            val err = c.errorSnippet()
            c.disconnect()
            throw httpFailure("get", file.name, code, err)
        }
        val modified = httpDate(c.getHeaderField("Last-Modified"))
        val encoding = c.getHeaderField("Content-Encoding")
        val data = try { c.body() } finally { c.disconnect() }
        return try {
            gogDecodeCloudBody(data, encoding) to modified
        } catch (e: java.io.IOException) {
            throw java.io.IOException("GOG cloud get file=${file.name} bytes=${data.size} encoding=$encoding", e)
        }
    }

    override fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long>): Map<String, Long> = files.mapValues { (name, data) ->
        val body = gzipGogPut(data)
        putBody(name, body.inputStream(), body.size.toLong(), md5Hex(body), modifiedMs[name] ?: System.currentTimeMillis())
    }

    override fun putFiles(files: Map<String, File>, modifiedMs: Map<String, Long>): Map<String, CloudPut> = files.mapValues { (name, file) ->
        val compressed = try {
            File.createTempFile("gog-cloud-", ".gz", tempDir?.apply { mkdirs() })
        } catch (e: java.io.IOException) {
            throw java.io.IOException("GOG cloud put file=$name temp file", e)
        }
        try {
            val gz = gzipFile(file, compressed)
            val modified = putBody(name, compressed.inputStream(), gz.length, gz.etag, modifiedMs[name] ?: file.lastModified())
            CloudPut(modified, gz.rawMd5)
        } finally {
            compressed.delete()
        }
    }

    private fun putBody(name: String, source: InputStream, length: Long, etag: String, modified: Long): Long {
        val c = open("$base/${cloudKey(name)}", "PUT", token, ua)
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setRequestProperty("Content-Encoding", "gzip")
            c.setRequestProperty("Etag", etag)
            c.setRequestProperty("X-Object-Meta-LocalLastModified", gogStamp(modified))
            c.setRequestProperty("X-Object-Meta-User-Agent", ua)
            c.setFixedLengthStreamingMode(length)
            try {
                c.outputStream.use { out -> source.use { it.copyTo(out, 64 * 1024) } }
            } catch (e: java.io.IOException) {
                val code = runCatching { c.responseCode }.getOrNull()
                throw java.io.IOException("GOG cloud put file=$name bytes=$length" + (code?.let { " HTTP $it" } ?: ""), e)
            }
            val code = c.responseCode
            if (code !in 200..299) throw httpFailure("put", name, code, c.errorSnippet())
            return CloudFile(name, -1L).also { details(it) }.modifiedMs
        } finally {
            c.disconnect()
        }
    }
}

/**
 * Epic cloud saves. The store engine mirrors the newest EGL cloud manifest into [cacheDir] and
 * downloads serve from that mirror; when the engine cannot reach the cloud but a mirror exists,
 * downloads keep working from it. Uploads publish a new manifest from the mirrored base one
 * ([publish]): chunks whose SHA-1 the old manifest already has are reused, and the manifest is
 * uploaded last, so a failed publish leaves the newest manifest - the cloud's logical state -
 * untouched; chunks written before the failure stay unreferenced. All saves pack into one stream
 * before chunking, so a length change re-chunks everything behind it and the re-upload usually
 * reaches past the changed saves.
 * [put] still refuses, because loose-file uploads would corrupt the manifest layout, and EGL's
 * mechanical bookkeeping (manifests/, ChunksV2..V5, *.chunk) never enters the save-file layer
 * ([wants]).
 */
class EpicCloud(
    private val accountId: String,
    private val appName: String,
    private val token: String,
    private val cacheDir: File,
    private val rules: com.droiddeck.launcher.stores.epic.EpicSaveRules =
        com.droiddeck.launcher.stores.epic.EpicSaveRules(emptyList(), emptyList()),
) : CloudTransport {
    private val tag = "EpicCloud"

    private class Mirror(val manifest: String, val dir: File, val files: List<CloudFile>)

    private var mirror = readMarker()
    private var lastPublished: Map<String, CloudFile>? = null

    val manifestMode: Boolean get() = mirror != null

    internal var listCalls = 0
        private set

    override fun wants(name: String): Boolean = !mechanical(name) && rules.allows(name)

    override fun list(): List<CloudFile> {
        listCalls++
        lastPublished = null
        val snapshot = try {
            EpicSaveSync.snapshot(token, accountId, appName, cacheDir.absolutePath)
        } catch (e: IOException) {
            val cached = readMarker() ?: throw e
            mirror = cached
            Log.w(tag, "Epic cloud $appName: serving the cached manifest: ${e.message}")
            return cached.files
        }
        if (snapshot.optString("mode") == MODE_MANIFEST) {
            val next = readMirror(snapshot)
            selectMirror(next)
            return next.files
        }
        if (snapshot.optString("mode") != "raw") throw IOException("Epic cloud $appName: unknown snapshot mode")
        if (File(cacheDir, MARKER).exists()) selectMirror(null)
        mirror = null
        return EpicSaveSync.list(token, accountId, appName)
    }

    override fun get(file: CloudFile): Pair<ByteArray, Long> {
        val current = mirror ?: return EpicSaveSync.read(file)
        val cached = File(current.dir, file.name).canonicalFile
        if (!cached.path.startsWith(current.dir.canonicalPath + File.separator) || !cached.isFile) {
            throw IOException("Epic cloud snapshot is missing ${file.name}")
        }
        val bytes = cached.readBytes()
        if (file.md5 != CloudSaves.md5(bytes)) throw IOException("Epic cloud snapshot changed for ${file.name}")
        return bytes to file.modifiedMs
    }

    override fun put(files: Map<String, ByteArray>, modifiedMs: Map<String, Long>): Map<String, Long> {
        if (manifestMode) throw IOException("upload unavailable in manifest mode")
        return EpicSaveSync.write(token, accountId, appName, files)
    }

    fun publish(saveDir: File, overlay: List<String>): List<CloudFile> {
        val base = mirror ?: throw IOException("Epic cloud $appName: no manifest snapshot to publish from")
        lastPublished = null
        // A crash or lost acknowledgement during publish must not expose the old snapshot offline.
        writeMarker(null)
        mirror = null
        val answer = try {
            EpicSaveSync.publish(
                token, accountId, appName, cacheDir.absolutePath, base.dir.absolutePath,
                saveDir.absolutePath, overlay, base.manifest,
            )
        } catch (e: PublishCommitUnknown) {
            throw e
        } catch (e: IOException) {
            runCatching { writeMarker(base); mirror = base }.onFailure { e.addSuppressed(it) }
            throw e
        }
        val files = manifestFiles(answer)
        lastPublished = files.associateBy { it.name }
        try {
            selectMirror(readMirror(answer, files))
        } catch (e: IOException) {
            Log.w(tag, "Epic cloud $appName: committed manifest could not be cached: ${e.message}")
        }
        return files
    }

    override fun committed(name: String): CloudFile? = lastPublished?.get(name)

    private fun readMirror(answer: JSONObject, files: List<CloudFile> = manifestFiles(answer)): Mirror {
        val manifest = answer.optString("manifest")
        val generation = answer.optString("generation")
        val dir = File(cacheDir, generation)
        if (answer.optString("mode") != MODE_MANIFEST || manifest.isEmpty() || !GENERATION.matches(generation) || !dir.isDirectory) {
            throw IOException("Epic cloud $appName: no completed manifest mirror")
        }
        return Mirror(manifest, dir, files)
    }

    private fun readMarker(): Mirror? = runCatching {
        val marker = JSONObject(File(cacheDir, MARKER).readText())
        if (marker.optString("account") == accountId && marker.optString("mode") == MODE_MANIFEST) readMirror(marker) else null
    }.getOrNull()

    private fun selectMirror(next: Mirror?) {
        writeMarker(next)
        mirror = next
        // Only the directory named by the marker can be used, even if cleanup fails.
        cacheDir.listFiles()?.filter { GENERATION.matches(it.name) && it != next?.dir }
            ?.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun writeMarker(next: Mirror?) {
        val marker = JSONObject().put("account", accountId)
        if (next != null) {
            marker.put("mode", MODE_MANIFEST).put("manifest", next.manifest).put("generation", next.dir.name)
                .put("files", JSONArray().apply {
                    for (f in next.files) put(JSONObject().put("name", f.name).put("md5", f.md5).put("modified", f.modifiedMs))
                })
        }
        cacheDir.mkdirs()
        val tmp = File.createTempFile("manifest-", ".tmp", cacheDir)
        try {
            tmp.writeText(marker.toString())
            Files.move(tmp.toPath(), File(cacheDir, MARKER).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun manifestFiles(answer: JSONObject): List<CloudFile> {
        val listed = answer.optJSONArray("files") ?: throw IOException("Epic cloud $appName: missing manifest file list")
        return (0 until listed.length()).map { i ->
            val file = listed.optJSONObject(i) ?: throw IOException("Epic cloud $appName: invalid manifest file entry")
            val name = file.optString("name")
            val digest = file.optString("md5")
            if (name.isEmpty() || digest.isEmpty()) throw IOException("Epic cloud $appName: incomplete manifest file entry")
            CloudFile(name, file.optLong("modified", -1L), digest)
        }
    }

    companion object {
        private const val MARKER = "manifest.json"
        private const val MODE_MANIFEST = "manifest"
        private val GENERATION = Regex("files\\.new-[0-9]+-[0-9]+")

        private val MECHANICAL_DIR = Regex("^(manifests|chunks(v[2-5])?)/")

        /** EGL's own bookkeeping inside the save root: manifest metadata and chunk bodies. */
        fun mechanical(name: String): Boolean {
            val n = name.replace('\\', '/').lowercase()
            return MECHANICAL_DIR.containsMatchIn(n) || n.endsWith(".chunk")
        }
    }
}
