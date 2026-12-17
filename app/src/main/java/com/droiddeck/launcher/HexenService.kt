package com.droiddeck.launcher

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Parcel
import android.os.SharedMemory
import android.system.Os
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

// The game and LSFG may already have initialized FastRPC. Keep this
// version's library search path and native state private to :hexen.
@androidx.annotation.Keep
@androidx.annotation.RequiresApi(27)
class HexenService : Service() {
    companion object {
        const val OPEN = Binder.FIRST_CALL_TRANSACTION
        const val FRAME = OPEN + 1
    }

    private external fun open(path: String): Long
    private external fun process(handle: Long, pixels: ByteBuffer, w: Int, h: Int, strength: Float, split: Boolean): Float
    private external fun close(handle: Long)
    private var handle = 0L
    private var buffer: ByteBuffer? = null

    private val endpoint = object : Binder() {
        @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != OPEN && code != FRAME) return super.onTransact(code, data, reply, flags)
            val result = try {
                if (code == OPEN) {
                    buffer?.let { SharedMemory.unmap(it) }
                    buffer = null
                    SharedMemory.CREATOR.createFromParcel(data).use { buffer = it.mapReadWrite() }
                    if (handle == 0L) {
                        val gpu = data.readInt() != 0
                        val dir = HexenPack.dir(this@HexenService, gpu)
                        HexenPack.verify(dir, gpu)
                        if (!gpu) {
                            val path = "$dir;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp"
                            Os.setenv("ADSP_LIBRARY_PATH", path, true)
                            Os.setenv("DSP_LIBRARY_PATH", path, true)
                        }
                        val libs = if (gpu) listOf("QnnSystem", "QnnGpu", "hexpreview")
                            else listOf("QnnSystem", "QnnHtpV79Stub", "QnnHtp", "hexpreview")
                        for (name in libs)
                            System.load(File(dir, "lib$name.so").absolutePath)
                        handle = open(dir.absolutePath)
                    }
                    if (handle == 0L) -1f else 0f
                } else {
                    check(handle != 0L)
                    process(handle, checkNotNull(buffer), data.readInt(), data.readInt(),
                        data.readFloat(), data.readInt() != 0)
                }
            } catch (e: Exception) {
                Log.e("HexEn", "Processing failed", e)
                -1f
            } catch (e: LinkageError) {
                Log.e("HexEn", "Runtime unavailable", e)
                -1f
            }
            reply!!.writeFloat(result)
            return true
        }
    }

    override fun onBind(intent: Intent) = endpoint as android.os.IBinder

    override fun onDestroy() {
        super.onDestroy()
        synchronized(endpoint) {
            buffer?.let { SharedMemory.unmap(it) }
            if (handle != 0L) close(handle)
        }
    }
}
