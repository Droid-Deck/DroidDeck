package com.droiddeck.launcher.stores.humble

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreArchiveUnpacker
import com.droiddeck.launcher.stores.StoreExe
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.StoreInstalls
import com.droiddeck.launcher.stores.StoresState
import com.droiddeck.launcher.stores.download.DownloadQueue
import com.droiddeck.launcher.stores.download.DownloadStage
import com.droiddeck.launcher.stores.itch.ItchArchives
import com.droiddeck.launcher.stores.itch.ItchStaging
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs one Humble download: fetches a signed link, downloads with resume, checks the MD5 Humble lists, then unpacks
 * the archive or installer. Windows builds run in Proton; Linux builds (x86 ELF) run through FEX.
 */
internal class HumbleInstaller(
    private val app: Context,
    private val item: CatalogItem,
    private val folder: File,
) : DownloadQueue.DownloadJob {
    private val cancelled = AtomicBoolean(false)
    private var work: File = folder
    private var updating = false
    private var previous: StoreGameSidecar? = null
    private val commit = Any()
    private val unpacker = StoreArchiveUnpacker(app, cancelled, "Humble", R.string.stores_gamejolt_archive, R.string.stores_gamejolt_extract_failed, "humble-unrar")

    private var queue: DownloadQueue.JobHandle? = null
    private var session = 0

    /** Whether the install should stop: its own cancel, or the queue's when the queue cancelled before handing over the job. */
    private fun stopped(): Boolean {
        if (queue?.isCancelled == true) cancelled.set(true)
        return cancelled.get()
    }

    override fun run(handle: DownloadQueue.JobHandle): String? {
        queue = handle
        session = HumbleAuth.generation
        if (stopped()) return null
        if (!HumbleAuth.signedIn(app)) throw IllegalStateException(app.getString(R.string.stores_sync_sign_in))
        val itemId = item.extra[HumbleLibrary.ITEM_ID].orEmpty().ifBlank { throw IllegalStateException(app.getString(R.string.stores_humble_not_owned)) }
        val before = StoreGameSidecar.read(folder)
        previous = before
        updating = before != null && (before.isInstalled || before.state == StoreGameSidecar.STATE_UPDATING)
        val resuming = before?.let { it.state == StoreGameSidecar.STATE_INSTALLING && it.id == item.id } == true
        val cover = item.tallImageUrl ?: item.imageUrl
        StoreInstalls.begin(folder, Store.HUMBLE, item.id, item.title, cover, item.imageUrl ?: cover)
        handle.stage(DownloadStage.MANIFEST)
        val chosen = item.extra[HumbleLibrary.BUILD].orEmpty()
        val fresh = HumbleLibrary.refresh(app, itemId)
        if (fresh == null && chosen.isNotBlank()) throw IllegalStateException(app.getString(R.string.stores_sync_failed))
        val variants = fresh ?: HumbleLibrary.variants(item)
        val build = (if (chosen.isBlank()) HumbleBuilds.preferred(variants) else HumbleBuilds.byId(variants, chosen) ?: sameFile(variants, chosen))
            ?.takeIf { it.installable }
            ?: throw IllegalStateException(app.getString(R.string.stores_humble_no_build))
        val linux = build.platform == "linux"
        handle.log("Humble: installing ${item.title}: ${build.platform} ${build.file.filename} (${build.file.size} bytes, md5 ${build.file.md5.ifBlank { "none" }})")
        val scratch = StoreInstallRoot.scratchDir(app, Store.HUMBLE, item.id)
        scratch.mkdirs()
        val filename = build.file.filename.trim().takeUnless { it.isBlank() || it == "." || it == ".." }?.replace('/', '_') ?: "download.bin"
        val archive = File(scratch, filename)
        val exe = try {
            handle.stage(DownloadStage.DOWNLOAD)
            download(itemId, build, archive, handle)
            if (stopped()) return null
            handle.stage(DownloadStage.INSTALL)
            install(archive, filename, linux, handle, resuming)
        } catch (t: Throwable) {
            if (!stopped() && !resumesAfterSignIn(session != HumbleAuth.generation, archive.length(), build.file.size)) dropCaches(scratch)
            throw t
        }
        if (exe == null) {
            if (stopped()) return null
            dropCaches(scratch)
            throw IllegalStateException(app.getString(if (linux) R.string.stores_humble_no_linux_exe else R.string.stores_humble_no_exe))
        }
        archive.delete()
        StoreInstalls.deleteTree(scratch)
        if (linux && StoreExe.inside(folder, File(folder, exe))) File(folder, exe).setExecutable(true, false)
        val extra = LinkedHashMap<String, String>()
        extra[HumbleLibrary.ITEM_ID] = itemId
        extra[HumbleLibrary.BUILD] = build.id
        extra["variant"] = build.variant.key
        extra["file"] = build.file.name
        extra["md5"] = build.file.md5
        if (linux) extra[StoreGameSidecar.PLATFORM] = StoreGameSidecar.LINUX
        val sidecar = StoreGameSidecar(
            store = Store.HUMBLE,
            id = item.id,
            title = item.title,
            exe = exe,
            args = previous?.args.orEmpty(),
            env = previous?.env.orEmpty(),
            installVersion = build.file.md5.ifBlank { "${build.file.filename} ${build.file.size}" },
            installedAt = System.currentTimeMillis(),
            cover = cover,
            hero = item.imageUrl ?: cover,
            extra = extra,
            cloud = false,
        )
        StoreInstalls.complete(app, folder, sidecar) { done, steps -> handle.stageProgress(done.toLong(), steps.toLong()) }
        HumbleUpdates.applied(app, item.key)
        return folder.path
    }

    /** A build id from an older list: the same platform and file name in the current one. */
    /** An explicitly chosen file listed under a new id: the same platform and file name, nothing else. */
    private fun sameFile(variants: List<HumbleVariant>, id: String): HumbleBuild? {
        val old = HumbleBuilds.byId(HumbleLibrary.variants(item), id) ?: return null
        return HumbleBuilds.all(variants).firstOrNull { it.platform == old.platform && it.file.filename == old.file.filename && it.file.name == old.file.name }
    }

    override fun cancel(deleteFiles: Boolean) {
        cancelled.set(true)
        if (deleteFiles) dropCaches(StoreInstallRoot.scratchDir(app, Store.HUMBLE, item.id))
    }

    private fun dropCaches(scratch: File) {
        if (!updating) {
            StoreInstalls.discard(app, folder, listOf(scratch))
            return
        }
        synchronized(commit) {
            StoreInstalls.deleteTree(scratch)
            ItchStaging.delete(File(folder, ItchStaging.DIR))
        }
    }

    private fun download(itemId: String, build: HumbleBuild, target: File, handle: DownloadQueue.JobHandle) {
        val origin = File(target.path + ".from")
        val stamp = "${build.id} ${build.file.md5} ${build.file.size}"
        if (!target.isFile || runCatching { origin.readText() }.getOrNull() != stamp) {
            target.delete()
            origin.writeText(stamp)
        }
        val expected = build.file.size
        val md5 = build.file.md5.lowercase()
        val listed = expected > 0 && target.length() == expected
        val done = listed && (md5.isBlank() || md5(target, handle) == md5)
        if (stopped()) return
        if (!done) fetch(itemId, build, target, expected, md5.isBlank(), handle)
        if (stopped()) return
        if (md5.isBlank() && expected > 0 && target.length() != expected) {
            target.delete()
            origin.delete()
            throw IllegalStateException(app.getString(R.string.stores_humble_download_failed, 0))
        }
        handle.progress(target.length(), target.length())
        if (md5.isNotBlank()) {
            handle.stage(DownloadStage.VERIFY)
            val actual = md5(target, handle)
            if (stopped()) return
            if (actual != md5) {
                target.delete()
                origin.delete()
                handle.log("Humble: ${target.name} has MD5 $actual, Humble lists $md5")
                throw IllegalStateException(app.getString(R.string.stores_humble_checksum))
            }
        }
    }

    /**
     * Fetches the rest of [target]. [trustListing] (no MD5 to check against) lets the listed size say when the file is
     * complete; with an MD5, only the server's answers do, and the MD5 check after decides.
     */
    private fun fetch(itemId: String, build: HumbleBuild, target: File, expected: Long, trustListing: Boolean, handle: DownloadQueue.JobHandle) {
        var lastCode = 0
        for (attempt in 0..3) {
            if (stopped()) return
            val have = target.length()
            if (trustListing && expected > 0 && have == expected) return
            val url = try {
                HumbleApi.signedUrl(app, itemId, build.variant.key, build.file.web, session)
            } catch (e: HumbleApi.SessionExpired) {
                HumbleAuth.markExpired(session)
                throw IllegalStateException(app.getString(R.string.stores_sync_sign_in))
            } ?: throw IllegalStateException(app.getString(R.string.stores_humble_no_link))
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", HumbleAuth.userAgent(app))
                    setRequestProperty("Accept", "*/*")
                    if (have > 0) setRequestProperty("Range", "bytes=$have-")
                }
                val code = conn.responseCode
                lastCode = code
                if (code == 416) {
                    if (!trustListing && have > 0) return
                    target.delete()
                    continue
                }
                if (code == 403 && attempt < 3) {
                    handle.log("Humble: the download link was refused, asking for a new one")
                    continue
                }
                if (code !in 200..299) throw IllegalStateException(app.getString(R.string.stores_humble_download_failed, code))
                val append = code == 206 && have > 0 && rangeStart(conn.getHeaderField("Content-Range")) == have
                if (code == 206 && !append) {
                    handle.log("Humble: the server resumed at the wrong place, starting over")
                    target.delete()
                    continue
                }
                if (have > 0) handle.log(if (append) "Humble: resuming at $have bytes" else "Humble: server ignored the resume, starting over")
                var done = if (append) have else 0L
                val served = if (append) {
                    rangeTotal(conn.getHeaderField("Content-Range")).takeIf { it > 0 }
                        ?: conn.contentLengthLong.takeIf { it > 0 && rangeTotal(conn.getHeaderField("Content-Range")) != -2L }?.let { it + have }
                } else {
                    conn.contentLengthLong.takeIf { it > 0 }
                }
                val total = served ?: if (trustListing) expected else 0L
                handle.progress(done, total)
                val buffer = ByteArray(256 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(target, append).use { out ->
                        while (true) {
                            if (stopped()) return
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            done += read
                            handle.progress(done, total)
                        }
                    }
                }
                if (total > 0 && target.length() < total) {
                    handle.log("Humble: the download stopped at ${target.length()} of $total bytes, resuming")
                    continue
                }
                if (served != null && target.length() > served) {
                    target.delete()
                    continue
                }
                if (append && served == null && !trustListing) continue
                return
            } catch (e: java.io.IOException) {
                if (stopped()) return
                if (attempt == 3) throw e
                handle.log("Humble: download interrupted (${e.javaClass.simpleName}), resuming")
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        if (!trustListing && target.length() > 0) return
        throw IllegalStateException(app.getString(R.string.stores_humble_download_failed, lastCode))
    }

    /** The first byte of a `Content-Range: bytes <start>-<end>/<total>` answer, or -1. */
    internal fun rangeStart(header: String?): Long =
        header?.trim()?.removePrefix("bytes")?.trim()?.substringBefore('-')?.toLongOrNull() ?: -1L

    /** The whole file's length from a `Content-Range` answer: -1 when there is none, -2 when the server sent `*`. */
    internal fun rangeTotal(header: String?): Long {
        val total = header?.substringAfterLast('/', "")?.trim() ?: return -1L
        if (total == "*") return -2L
        return total.toLongOrNull() ?: -1L
    }

    private fun md5(file: File, handle: DownloadQueue.JobHandle): String {
        val digest = MessageDigest.getInstance("MD5")
        val total = file.length()
        var done = 0L
        val buffer = ByteArray(1 shl 20)
        FileInputStream(file).use { input ->
            while (true) {
                if (stopped()) return ""
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                done += n
                handle.stageProgress(done, total, bytes = true)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun clearPartialInstall() {
        folder.listFiles()?.forEach {
            if (it.name == StoreGameSidecar.FILE_NAME) return@forEach
            if (it.isDirectory) StoreInstalls.deleteTree(it) else it.delete()
        }
    }

    private fun unpack(archive: File, filename: String, linux: Boolean, handle: DownloadQueue.JobHandle) {
        val setup = HumbleSetup.kind(archive)
        when {
            setup == "inno" -> if (!HumbleSetup.innoextract(app, archive, work, cancelled, handle::log)) {
                if (stopped()) return
                handle.log("Humble: innoextract could not read ${archive.name}, keeping the installer")
                archive.copyTo(File(work, filename), overwrite = true)
            }
            setup == "nsis" -> if (!HumbleSetup.nsis(app, archive, work, cancelled, handle::log)) {
                if (stopped()) return
                handle.log("Humble: 7-Zip could not read ${archive.name}, keeping the installer")
                archive.copyTo(File(work, filename), overwrite = true)
            }
            setup == "msi" -> if (!HumbleSetup.msi(app, archive, work, item.title, cancelled, handle::log)) {
                if (stopped()) return
                throw IllegalStateException(app.getString(R.string.stores_humble_no_exe))
            }
            setup == "pe" -> archive.copyTo(File(work, filename), overwrite = true)
            linux && (setup == "elf" || setup == "script") -> {
                if (!HumbleSetup.mojo(archive, work, cancelled) { done, total -> handle.stageProgress(done, total, bytes = true) }) {
                    archive.copyTo(File(work, filename), overwrite = true)
                }
            }
            else -> unpacker.unpack(archive, filename, handle)
        }
    }

    private fun install(archive: File, filename: String, linux: Boolean, handle: DownloadQueue.JobHandle, resuming: Boolean): String? {
        work = if (updating) File(folder, ItchStaging.DIR) else folder
        if (updating) ItchStaging.delete(work)
        work.mkdirs()
        unpacker.work = work
        if (resuming) clearPartialInstall()
        val exe = try {
            unpack(archive, filename, linux, handle)
            if (stopped()) return null
            var picked = pick(linux, filename)
            var passes = 0
            while (picked.isBlank() && passes < 2 && !stopped()) {
                val inner = ItchArchives.inner(work) ?: break
                handle.log("Humble: no program yet, unpacking ${inner.name}")
                unpacker.unpack(inner, inner.name, handle)
                if (stopped()) break
                inner.delete()
                picked = pick(linux, inner.name)
                passes++
            }
            picked
        } catch (t: Throwable) {
            if (updating) ItchStaging.delete(work)
            throw t
        }
        if (exe.isBlank()) {
            handle.log("Humble: no ${if (linux) "Linux program" else "exe"} found in ${folder.name}")
            if (updating) ItchStaging.delete(work)
            return null
        }
        if (updating) synchronized(commit) {
            if (stopped()) {
                ItchStaging.delete(work)
                return null
            }
            try {
                StoreInstalls.markUpdating(folder)
            } catch (t: Throwable) {
                ItchStaging.delete(work)
                throw t
            }
            ItchStaging.merge(work, folder)
            ItchStaging.delete(work)
        }
        return exe
    }

    private fun pick(linux: Boolean, filename: String): String {
        val hint = filename.takeIf { !linux && it.endsWith(".exe", ignoreCase = true) }
        return if (linux) StoreExe.pickLinux(work, null, item.title) else StoreExe.pick(work, hint, item.title)
    }

    companion object {
        internal fun resumesAfterSignIn(changed: Boolean, have: Long, size: Long) =
            changed && (size <= 0 || have < size)
    }
}
