package com.droiddeck.launcher

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Parcel
import android.os.SharedMemory
import android.system.Os
import android.util.Log
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray

internal object NssPack {
    const val MODEL = "nss_v1_0_1_high_fp32.pt"
    const val SOURCE = "https://huggingface.co/Arm/neural-super-sampling"
    private const val SHA = "988530ba6f250f9af3a58c7781f3649733b812b5d59ff4cb259b5cfbb7f03905"
    private const val REV = "39ed48a9beef9dc7250c0fbea5a4c8d6d49666b8"
    private val libraries = listOf("QnnSystem", "QnnHtpV79Stub", "QnnHtp", "QnnHtpPrepare", "QnnHtpV79Skel", "QnnGpu")
    private val hashes = HexenPack.hashes + ("libQnnHtpPrepare.so" to
        "254da3a08e58312a25e8ea571d82515d57a7c172a1d2856b3951201f22f41595")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    data class Status(val busy: Boolean, val message: Int, val percent: Int = 0)
    val state = MutableStateFlow<Status?>(null)
    fun dir(app: Context) = File(app.noBackupFilesDir, "arm-nss-v1")
    fun ready(app: Context) = File(dir(app), MODEL).isFile &&
        libraries.all { File(dir(app), "lib$it.so").isFile }

    private fun verify(file: File, expected: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(131072)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == expected) { file.name }
    }

    private fun readModel(input: InputStream, dest: File) {
        val data = ByteArray(603521)
        java.io.DataInputStream(input).readFully(data)
        require(input.read() == -1)
        dest.writeBytes(data)
        verify(dest, SHA)
    }

    fun install(context: Context, uri: Uri?) {
        if (state.value?.busy == true || ready(context)) return
        val app = context.applicationContext
        state.value = Status(true, R.string.nss_get)
        scope.launch {
            val work = File(app.noBackupFilesDir, "nss-stage")
            var error = R.string.nss_download_error
            try {
                work.deleteRecursively()
                check(work.mkdir() && work.usableSpace > 190_000_000)
                val dest = File(work, MODEL)
                if (uri != null) {
                    checkNotNull(app.contentResolver.openInputStream(uri)).use { readModel(it, dest) }
                } else {
                    val conn = URL("$SOURCE/resolve/$REV/$MODEL").openConnection() as HttpURLConnection
                    try {
                        conn.connectTimeout = 20000
                        conn.readTimeout = 45000
                        conn.inputStream.use { readModel(it, dest) }
                    } finally {
                        conn.disconnect()
                    }
                }
                check(dest.setReadOnly())
                error = R.string.nss_runtime_error
                val manifest = JSONArray(app.assets.open("hexen.json").bufferedReader().use { it.readText() })
                val parts = (0 until manifest.length()).map { manifest.getJSONObject(it) }
                    .filter { it.optString("name") in libraries.map { name -> "lib$name.so" } }
                require(parts.size == libraries.size)
                val total = parts.sumOf { it.getLong("size") }
                var done = 0L
                for (part in parts) {
                    HexenInstaller.fetch(work, part) { bytes ->
                        state.value = Status(true, R.string.hexen_downloading, ((done + bytes) * 100 / total).toInt())
                    }
                    val file = File(work, part.getString("name"))
                    check(file.setReadOnly())
                    verify(file, hashes.getValue(file.name))
                    done += part.getLong("size")
                }
                check(work.renameTo(dir(app)))
                state.value = Status(false, R.string.nss_installed)
            } catch (e: Exception) {
                Log.e("ArmNSS", "Setup failed", e)
                work.deleteRecursively()
                state.value = Status(false, error)
            }
        }
    }

    fun load(folder: File, gpu: Boolean): ByteArray {
        val model = File(folder, MODEL)
        verify(model, SHA)
        val bytes = ByteArray(148456 * 4)
        // The pinned checkpoint stores 14 convolution weight/bias pairs. Never interpret pickle.
        ZipFile(model).use { zip ->
            var offset = 0
            repeat(28) { i ->
                val entry = checkNotNull(zip.getEntry("nss_v1_high_fp32/data/$i"))
                zip.getInputStream(entry).use { input ->
                    java.io.DataInputStream(input).readFully(bytes, offset, entry.size.toInt())
                }
                offset += entry.size.toInt()
            }
            require(offset == bytes.size)
        }
        if (!gpu) {
            val path = "$folder;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp"
            Os.setenv("ADSP_LIBRARY_PATH", path, true)
            Os.setenv("DSP_LIBRARY_PATH", path, true)
        }
        val names = if (gpu) listOf("QnnSystem", "QnnGpu") else libraries - "QnnGpu"
        for (name in names) {
            val file = File(folder, "lib$name.so")
            verify(file, hashes.getValue(file.name))
        }
        for (name in names) if (!name.endsWith("Skel")) System.load(File(folder, "lib$name.so").path)
        System.loadLibrary("armnss")
        return bytes
    }
}

@androidx.annotation.Keep
@androidx.annotation.RequiresApi(27)
class NssService : Service() {
    private external fun open(dir: String, gpu: Boolean, weights: ByteArray): Long
    private external fun render(handle: Long, pixels: ByteBuffer, strength: Float, split: Boolean, temporal: Boolean): Float
    private external fun close(handle: Long)
    private var handle = 0L
    private var buffer: ByteBuffer? = null

    private fun release() {
        buffer?.let { SharedMemory.unmap(it) }
        buffer = null
        if (handle != 0L) close(handle)
        handle = 0L
    }

    private val endpoint = object : Binder() {
        @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != HexenService.OPEN && code != HexenService.FRAME)
                return super.onTransact(code, data, reply, flags)
            val result = runCatching {
                if (code == HexenService.OPEN) {
                    release()
                    SharedMemory.CREATOR.createFromParcel(data).use { buffer = it.mapReadWrite() }
                    val gpu = data.readInt() != 0
                    val dir = NssPack.dir(this@NssService)
                    handle = open(dir.path, gpu, NssPack.load(dir, gpu))
                    check(handle != 0L)
                    Log.i("ArmNSS", "Graph ready on " + if (gpu) "Adreno" else "Hexagon")
                    0f
                } else {
                    check(data.readInt() == 1280 && data.readInt() == 720)
                    render(handle, checkNotNull(buffer), data.readFloat(), data.readInt() != 0, data.readInt() != 0)
                }
            }.getOrElse {
                Log.e("ArmNSS", "Processing failed", it)
                -1f
            }
            reply!!.writeFloat(result)
            return true
        }
    }
    override fun onBind(intent: Intent) = endpoint as android.os.IBinder
    override fun onDestroy() {
        synchronized(endpoint) { release() }
        super.onDestroy()
    }
}
