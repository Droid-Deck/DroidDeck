package com.droiddeck.launcher.assistant

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

object GameFrameCapture {
    suspend fun capture(surface: SurfaceView, gameId: String): CapturedGameFrame? = withContext(Dispatchers.Main) {
        if (!surface.holder.surface.isValid || surface.width <= 0 || surface.height <= 0) return@withContext null
        val scale = minOf(1f, 1280f / maxOf(surface.width, surface.height))
        val width = (surface.width * scale).roundToInt().coerceAtLeast(1)
        val height = (surface.height * scale).roundToInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            // PixelCopy owns the bitmap until its callback; cancellation must not recycle it early.
            val copied = suspendCoroutine<Boolean> { continuation ->
                try {
                    PixelCopy.request(surface, bitmap, { result -> continuation.resume(result == PixelCopy.SUCCESS) },
                        Handler(Looper.getMainLooper()))
                } catch (_: IllegalArgumentException) { continuation.resume(false) }
            }
            if (!copied) return@withContext null
            withContext(Dispatchers.Default) {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 75, output)) return@withContext null
                CapturedGameFrame(gameId, output.toByteArray(), width, height, System.currentTimeMillis())
            }
        } finally { if (!bitmap.isRecycled) bitmap.recycle() }
    }
}
