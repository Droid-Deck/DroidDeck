package com.droiddeck.launcher.stores.xbox

import android.content.Context
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.webrtc.VideoFrame

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class, shadows = [XboxNativeVideoTest.TrackingImageReaderShadow::class])
class XboxNativeVideoTest {
    @Before
    fun setUp() {
        TrackingImageReaderShadow.reset()
    }

    private fun frame(width: Int, height: Int): VideoFrame {
        val buffer = object : VideoFrame.Buffer {
            override fun getWidth() = width
            override fun getHeight() = height
            override fun toI420(): VideoFrame.I420Buffer = throw UnsupportedOperationException()
            override fun retain() = Unit
            override fun release() = Unit
            override fun cropAndScale(
                cropX: Int, cropY: Int, cropWidth: Int, cropHeight: Int, scaleWidth: Int, scaleHeight: Int,
            ): VideoFrame.Buffer = this
        }
        return VideoFrame(buffer, 0, 0L)
    }

    @Test
    fun resolutionChangeDefersClosingOldReaderUntilEglSurfaceReleaseCompletes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pendingReleases = ArrayList<Runnable>()
        val createdSurfaces = ArrayList<Surface>()
        val opened = ArrayList<ImageReader>()
        val video = XboxNativeVideo(
            context = context,
            log = {},
            releaseEglSurface = { pendingReleases.add(it) },
            createEglSurface = { createdSurfaces.add(it) },
            renderFrame = {},
            releaseEgl = {},
            openReader = { w, h ->
                ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4).also { opened.add(it) }
            },
        )
        try {
            video.onFrame(frame(1920, 1080))
            assertEquals(1, opened.size)
            assertEquals(1, createdSurfaces.size)
            assertTrue(pendingReleases.isEmpty())

            val first = opened[0]
            val firstShadow = Shadow.extract<TrackingImageReaderShadow>(first)
            assertEquals(0, firstShadow.closeCount)

            video.onFrame(frame(2560, 1440))
            assertEquals(2, opened.size)
            assertEquals(2, createdSurfaces.size)
            assertEquals(1, pendingReleases.size)
            assertTrue(firstShadow.listenerCleared)
            assertEquals("old ImageReader must stay open until EglRenderer releases its EGL surface", 0, firstShadow.closeCount)

            pendingReleases.removeAt(0).run()
            assertEquals(1, firstShadow.closeCount)

            video.release()
            assertEquals(1, firstShadow.closeCount)
            assertEquals(1, Shadow.extract<TrackingImageReaderShadow>(opened[1]).closeCount)
        } finally {
            video.release()
        }
    }

    @Test
    fun releaseClosesPendingRetiredReadersAndIgnoresLateFrames() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pendingReleases = ArrayList<Runnable>()
        val opened = ArrayList<ImageReader>()
        val video = XboxNativeVideo(
            context = context,
            log = {},
            releaseEglSurface = { pendingReleases.add(it) },
            createEglSurface = {},
            renderFrame = {},
            releaseEgl = {},
            openReader = { w, h ->
                ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4).also { opened.add(it) }
            },
        )

        video.onFrame(frame(1920, 1080))
        video.onFrame(frame(1280, 720))
        assertEquals(2, opened.size)
        assertEquals(1, pendingReleases.size)
        assertFalse(Shadow.extract<TrackingImageReaderShadow>(opened[0]).closeCount > 0)

        video.release()
        assertEquals(1, Shadow.extract<TrackingImageReaderShadow>(opened[0]).closeCount)
        assertEquals(1, Shadow.extract<TrackingImageReaderShadow>(opened[1]).closeCount)

        // Late callback after release must not close the reader a second time.
        pendingReleases.removeAt(0).run()
        assertEquals(1, Shadow.extract<TrackingImageReaderShadow>(opened[0]).closeCount)

        // Late frame after release must not allocate a new reader.
        video.onFrame(frame(1920, 1080))
        assertEquals(2, opened.size)
    }

    @Implements(ImageReader::class)
    class TrackingImageReaderShadow {
        @RealObject
        private lateinit var real: ImageReader
        var closeCount = 0
        var listenerCleared = false

        @Implementation
        protected fun setOnImageAvailableListener(listener: ImageReader.OnImageAvailableListener?, handler: Handler?) {
            if (listener == null) listenerCleared = true
        }

        @Implementation
        protected fun getSurface(): Surface = Surface(android.graphics.SurfaceTexture(0))

        @Implementation
        protected fun close() {
            closeCount++
        }

        @Implementation
        protected fun acquireLatestImage(): Image? = null

        companion object {
            fun reset() = Unit
        }
    }
}
