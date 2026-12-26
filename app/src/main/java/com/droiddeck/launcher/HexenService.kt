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
    private external fun stabilize(layer: ByteBuffer, guide: ByteBuffer, old: ByteBuffer,
                                   history: ByteBuffer, next: ByteBuffer, w: Int, h: Int, split: Boolean, warm: Boolean)
    private var handle = 0L
    private var loaded: File? = null
    private var buffer: ByteBuffer? = null
    private lateinit var guide: ByteBuffer
    private lateinit var old: ByteBuffer
    private lateinit var history: ByteBuffer
    private lateinit var next: ByteBuffer
    private var lastFrame = 0L
    private var lastGain = 0f
    private var lastSplit = false

    private fun render(data: Parcel): Float {
        val pixels = checkNotNull(buffer)
        val w = data.readInt()
        val h = data.readInt()
        val gain = data.readFloat()
        val split = data.readInt() != 0
        val smooth = data.readInt() != 0 && gain > 0f
        val now = android.os.SystemClock.uptimeMillis()
        if (smooth) {
            pixels.rewind()
            guide.clear()
            guide.put(pixels)
            pixels.rewind()
        }
        val ms = process(handle, pixels, w, h, gain, split)
        if (smooth && ms >= 0) {
            val warm = lastFrame != 0L && now - lastFrame <= 150 && lastGain == gain && lastSplit == split
            stabilize(pixels, guide, old, history, next, w, h, split, warm)
            val prior = history
            history = next
            next = prior
            val swap = old
            old = guide
            guide = swap
            lastGain = gain
            lastSplit = split
            lastFrame = now
        } else lastFrame = 0L
        return ms
    }

    private val endpoint = object : Binder() {
        @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != OPEN && code != FRAME) return super.onTransact(code, data, reply, flags)
            val result = try {
                if (code == OPEN) {
                    buffer?.let { SharedMemory.unmap(it) }
                    buffer = null
                    SharedMemory.CREATOR.createFromParcel(data).use { buffer = it.mapReadWrite() }
                    lastFrame = 0L
                    val size = checkNotNull(buffer).capacity()
                    guide = ByteBuffer.allocateDirect(size)
                    old = ByteBuffer.allocateDirect(size)
                    history = ByteBuffer.allocateDirect(size * 2)
                    next = ByteBuffer.allocateDirect(size * 2)
                    System.loadLibrary("hexcompiler")
                    val gpu = data.readInt() != 0
                    val dir = HexenPack.dir(this@HexenService, gpu, data.readInt() != 0)
                    if (handle != 0L && loaded != dir) {
                        close(handle)
                        handle = 0L
                    }
                    if (handle == 0L) {
                        HexenPack.verify(dir, gpu)
                        if (!gpu) {
                            val path = "$dir;/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/dsp"
                            Os.setenv("ADSP_LIBRARY_PATH", path, true)
                            Os.setenv("DSP_LIBRARY_PATH", path, true)
                        }
                        val libs = if (gpu) listOf("QnnSystem", "QnnGpu", "hexpreview")
                            else listOf("QnnSystem", HexenPack.stub, "QnnHtp", "hexpreview")
                        for (name in libs)
                            System.load(File(dir, "lib$name.so").absolutePath)
                        handle = open(dir.absolutePath)
                        loaded = dir
                    }
                    if (handle == 0L) -1f else 0f
                } else {
                    check(handle != 0L)
                    render(data)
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
