package com.droiddeck.launcher

import android.content.Context
import android.net.Uri
import android.util.Log
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.session.UpscaleComponent
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** One device-wide job survives navigation and activity recreation. */
internal object HexenInstaller {
    data class Status(val gpu: Boolean, val message: Int, val busy: Boolean, val percent: Int = 0, val detail: Boolean = false)
    val status = MutableStateFlow<Status?>(null)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context, uri: Uri, gpu: Boolean, detail: Boolean) {
        require(!gpu || !detail)
        if (status.value?.busy == true) return
        val app = context.applicationContext
        fun report(message: Int, percent: Int = 0) {
            status.value = Status(gpu, message, true, percent, detail)
        }
        report(R.string.hexen_reading)
        io.launch {
            val work = File(app.noBackupFilesDir, "hexen-build")
            var failure = R.string.hexen_invalid
            try {
                work.deleteRecursively()
                check(work.mkdir())
                failure = R.string.hexen_storage
                check(work.usableSpace > 1_400_000_000L)
                failure = R.string.hexen_invalid
                val chip = if (gpu) "gpu" else checkNotNull(UpscaleComponent.npuArch())
                require(gpu || HexenPack.supports(chip))
                val dll = File(work, "nvngx_dlssnr.dll")
                checkNotNull(app.contentResolver.openInputStream(uri)).buffered().use { src ->
                    require(src.read() == 77 && src.read() == 90)
                    dll.outputStream().use { out ->
                        out.write(77)
                        out.write(90)
                        val buf = ByteArray(131072)
                        var size = 2L
                        while (true) {
                            val n = src.read(buf)
                            if (n < 0) break
                            size += n
                            require(size <= 512_000_000)
                            out.write(buf, 0, n)
                        }
                    }
                }
                failure = R.string.hexen_network
                report(R.string.hexen_downloading)
                val manifest = JSONArray(app.assets.open("hexen.json").bufferedReader().use { it.readText() })
                val parts = (0 until manifest.length()).map { manifest.getJSONObject(it) }.filter {
                    val targets = it.optJSONArray("targets")
                    targets == null || (0 until targets.length()).any { i -> targets.getString(i) == chip }
                }
                val total = parts.sumOf { it.getLong("size") }
                var done = 0L
                for (part in parts) {
                    fetch(work, part) { report(R.string.hexen_downloading, ((done + it) * 100 / total).toInt()) }
                    done += part.getLong("size")
                }
                failure = R.string.hexen_invalid
                report(R.string.hexen_converting)
                if (detail) runTool(work, "python", "-Bu", "export_android.py", chip, "--detail")
                else runTool(work, "python", "-Bu", "export_android.py", chip)
                dll.delete()
                failure = if (gpu) R.string.hexen_gpu_error else R.string.hexen_error
                report(R.string.hexen_compiling)
                if (gpu) runTool(work, "gpu", "model", "--compile-multi")
                else HexenCompiler.build(app)
                report(R.string.hexen_busy)
                HexenPack.activate(HexenPack.dir(app, gpu, detail), work, gpu)
                failure = R.string.hexen_installed
            } catch (e: Exception) {
                Log.e("HexEn", "Local setup failed at $failure", e)
            } finally {
                work.deleteRecursively()
                status.value = Status(gpu, failure, false, detail = detail)
            }
        }
    }

    internal fun fetch(work: File, part: JSONObject, progress: (Long) -> Unit) {
        val size = part.getLong("size")
        val offset = part.optLong("offset", -1)
        val tmp = File(work, "download.tmp")
        val connection = URL(part.getString("url")).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20000
            connection.readTimeout = 45000
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (offset >= 0) connection.setRequestProperty("Range", "bytes=$offset-${offset+size-1}")
            check(connection.responseCode == if (offset >= 0) 206 else 200) { "HTTP ${connection.responseCode}" }
            val digest = MessageDigest.getInstance("SHA-256")
            connection.inputStream.use { source ->
                tmp.outputStream().use { sink ->
                    val buf = ByteArray(131072)
                    var count = 0L
                    while (true) {
                        val n = source.read(buf)
                        if (n < 0) break
                        count += n
                        require(count <= size)
                        digest.update(buf, 0, n)
                        sink.write(buf, 0, n)
                        progress(count)
                    }
                    check(count == size && digest.digest().joinToString("") { "%02x".format(it) } == part.getString("hash"))
                }
            }
        } finally {
            connection.disconnect()
        }
        // Never extract or execute unverified content.
        if (offset < 0) {
            ZipFile(tmp).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory) continue
                    val target = File(work, entry.name)
                    require(target.canonicalPath.startsWith(work.canonicalPath + "/"))
                    target.parentFile!!.mkdirs()
                    zip.getInputStream(entry).use { src -> target.outputStream().use { src.copyTo(it) } }
                }
            }
        } else {
            val inflater = Inflater(true)
            try {
                InflaterInputStream(tmp.inputStream(), inflater, 65536).use { src ->
                    File(work, part.getString("name")).outputStream().use { src.copyTo(it, 131072) }
                }
                check(inflater.finished())
            } finally {
                inflater.end()
            }
        }
        tmp.delete()
    }

    private fun runTool(work: File, tool: String, vararg args: String) {
        val program = File(work, tool)
        val log = File(work, "output.log")
        val builder = ProcessBuilder(HostProcess.dataExecutable(program.path) + args)
            .directory(work).redirectErrorStream(true).redirectOutput(log)
        builder.environment().apply {
            put("LD_LIBRARY_PATH", "$work:$work/jniLibs/arm64-v8a:$work/chaquopy/lib")
            put("ADSP_LIBRARY_PATH", "$work;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp")
            put("DSP_LIBRARY_PATH", getValue("ADSP_LIBRARY_PATH"))
            put("PYTHONHOME", work.path)
            put("PYTHONPATH", "$work:$work/lib-dynload/arm64-v8a")
            put("PYTHONNOUSERSITE", "1")
            put("TMPDIR", work.path)
            put("OPENBLAS_NUM_THREADS", "5")
        }
        val child = builder.start()
        try {
            check(child.waitFor(15, TimeUnit.MINUTES) && child.exitValue() == 0) {
                "$tool failed: " + log.useLines { lines -> lines.take(200).toList().takeLast(4).joinToString().takeLast(600) }
            }
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }
}
