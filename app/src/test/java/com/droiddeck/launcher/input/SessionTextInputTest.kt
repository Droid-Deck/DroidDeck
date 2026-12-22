package com.droiddeck.launcher.input

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import com.droiddeck.launcher.wayland.WaylandCompositor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [SessionTextInputTest.ShadowLocalSocket::class, SessionTextInputTest.ShadowWaylandCompositor::class])
@LooperMode(LooperMode.Mode.PAUSED)
class SessionTextInputTest {

    @Before
    fun setUp() {
        ShadowLocalSocket.reset()
        ShadowWaylandCompositor.reset()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun retriesUntilGuestProvesReadyThenCompletes() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            assertTrue(ShadowWaylandCompositor.submit(73))
            shadowOf(Looper.getMainLooper()).idle()
            val negative = ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS)
            assertEquals(73 to WaylandCompositor.TEXT_UNRESOLVED, negative)

            val firstAttempt = ShadowLocalSocket.attemptsQueue.poll(5, TimeUnit.SECONDS)
            assertEquals(1, firstAttempt)
            val retryAttempt = ShadowLocalSocket.attemptsQueue.poll(5, TimeUnit.SECONDS)
            assertEquals(2, retryAttempt)

            ShadowLocalSocket.proofAvailable.set(true)
            shadowOf(Looper.getMainLooper()).idle()

            val completion = ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS)
            assertEquals(73 to WaylandCompositor.TEXT_NOT_DELIVERED, completion)
            assertEquals(1, ShadowLocalSocket.frameCount.get())
            assertNull(ShadowWaylandCompositor.completions.poll())
        } finally {
            input.stop()
        }
    }

    @Test
    fun stopCancelsPendingRetryAndNewGenerationCanSucceed() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            assertTrue(ShadowWaylandCompositor.submit(74))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, ShadowLocalSocket.attemptsQueue.poll(5, TimeUnit.SECONDS))
            val negative = ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS)
            assertEquals(74 to WaylandCompositor.TEXT_UNRESOLVED, negative)

            input.stop()
            shadowOf(Looper.getMainLooper()).idle()

            val extra = ShadowLocalSocket.attemptsQueue.poll(600, TimeUnit.MILLISECONDS)
            assertNull(extra)

            ShadowLocalSocket.proofAvailable.set(true)
            input.start()
            shadowOf(Looper.getMainLooper()).idle()

            val completion = ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS)
            assertEquals(74 to WaylandCompositor.TEXT_NOT_DELIVERED, completion)
            assertEquals(1, ShadowLocalSocket.frameCount.get())
        } finally {
            input.stop()
        }
    }

    @Test
    fun replacementActivityRecoversPendingTokenAndKeepsItsListener() {
        val app = RuntimeEnvironment.getApplication()
        val first = SessionTextInput(app) { true }
        val replacement = SessionTextInput(app) { true }
        try {
            first.start()
            assertTrue(ShadowWaylandCompositor.submit(80))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(80 to WaylandCompositor.TEXT_UNRESOLVED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            first.stop()
            replacement.start()
            first.stop()
            ShadowLocalSocket.proofAvailable.set(true)
            assertEquals(80 to WaylandCompositor.TEXT_NOT_DELIVERED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertEquals(1, ShadowLocalSocket.frameCount.get())
            ShadowLocalSocket.frameAck.set(1)
            assertTrue(ShadowWaylandCompositor.submit(81))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(81 to WaylandCompositor.TEXT_DELIVERED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertEquals(2, ShadowLocalSocket.frameCount.get())
        } finally {
            replacement.stop()
            first.stop()
        }
    }

    @Test
    fun guestRefusalCompletesWithoutProbeAndNextCommitIsDelivered() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            ShadowLocalSocket.frameAck.set(0)
            assertTrue(ShadowWaylandCompositor.submit(75))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(75 to WaylandCompositor.TEXT_NOT_DELIVERED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertNull(ShadowLocalSocket.attemptsQueue.poll())
            ShadowLocalSocket.frameAck.set(1)
            assertTrue(ShadowWaylandCompositor.submit(76))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(76 to WaylandCompositor.TEXT_DELIVERED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertNull(ShadowLocalSocket.attemptsQueue.poll())
        } finally {
            input.stop()
        }
    }

    @Test
    fun partialGuestAckCompletesAsPartialEdit() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            ShadowLocalSocket.frameAck.set(2)
            assertTrue(ShadowWaylandCompositor.submit(86))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(86 to WaylandCompositor.TEXT_PARTIAL,
                ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
        } finally {
            input.stop()
        }
    }

    @Test
    fun recipientChangeBeforeSendCompletesWithoutWriting() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            ShadowWaylandCompositor.recipientGeneration = 1
            assertTrue(ShadowWaylandCompositor.submit(85, 1))
            ShadowWaylandCompositor.recipientGeneration = 2
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(85 to WaylandCompositor.TEXT_NOT_DELIVERED,
                ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertEquals(0, ShadowLocalSocket.frameCount.get())
        } finally {
            input.stop()
        }
    }

    @Test
    fun successfulProbeDoesNotConvertMissingCommitAckToDelivered() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            ShadowLocalSocket.proofAvailable.set(true)
            assertTrue(ShadowWaylandCompositor.submit(77))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(77 to WaylandCompositor.TEXT_NOT_DELIVERED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertEquals(1, ShadowLocalSocket.attemptsQueue.poll())
            assertNull(ShadowWaylandCompositor.completions.poll())
        } finally {
            input.stop()
        }
    }

    @Test
    fun nativeReadTimeoutCancelsThenHonorsDeliveredAck() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            ShadowLocalSocket.frameReadError = IOException(Os.strerror(OsConstants.EAGAIN))
            ShadowLocalSocket.frameAck.set(1)
            assertTrue(ShadowWaylandCompositor.submit(82))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(82 to WaylandCompositor.TEXT_DELIVERED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertEquals(1, ShadowLocalSocket.shutdowns.get())
            assertNull(ShadowLocalSocket.attemptsQueue.poll())
        } finally {
            input.stop()
        }
    }

    @Test
    fun brokenSocketUsesRecoveryAfterFinalAckReadAlsoFails() {
        val input = SessionTextInput(RuntimeEnvironment.getApplication()) { true }
        try {
            input.start()
            ShadowLocalSocket.frameReadError = IOException("Connection reset by peer")
            ShadowLocalSocket.finalFrameReadError = IOException("Socket closed")
            ShadowLocalSocket.proofAvailable.set(true)
            assertTrue(ShadowWaylandCompositor.submit(83))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(83 to WaylandCompositor.TEXT_NOT_DELIVERED, ShadowWaylandCompositor.completions.poll(5, TimeUnit.SECONDS))
            assertEquals(1, ShadowLocalSocket.shutdowns.get())
            assertEquals(1, ShadowLocalSocket.attemptsQueue.poll())
        } finally {
            input.stop()
        }
    }

    @Implements(LocalSocket::class)
    class ShadowLocalSocket {
        private val written = ByteArrayOutputStream()
        private var connected = false

        @Implementation
        fun connect(address: LocalSocketAddress) { connected = true }

        @Implementation
        fun setSoTimeout(timeout: Int) {
            if (!connected) throw IOException("socket not created")
        }

        @Implementation
        fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) { written.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { written.write(b, off, len) }
        }

        @Implementation
        fun getInputStream(): InputStream {
            val bytes = written.toByteArray()
            val isProbe = bytes.size == 4 && bytes.all { it == 0.toByte() }
            return if (isProbe) {
                probeCount.incrementAndGet()
                val allowProof = proofAvailable.get()
                attemptsQueue.offer(probeCount.get())
                ByteArrayInputStream(byteArrayOf(if (allowProof) 0 else 42))
            } else {
                frameCount.incrementAndGet()
                object : InputStream() {
                    private var attempts = 0
                    override fun read(): Int {
                        val error = if (attempts++ == 0) frameReadError else finalFrameReadError
                        if (error != null) throw error
                        return frameAck.get()
                    }
                }
            }
        }

        @Implementation
        fun close() {}

        @Implementation
        fun shutdownOutput() { shutdowns.incrementAndGet() }

        companion object {
            private val probeCount = AtomicInteger(0)
            val attemptsQueue = LinkedBlockingQueue<Int>()
            val frameCount = AtomicInteger(0)
            val frameAck = AtomicInteger(42)
            val shutdowns = AtomicInteger(0)
            @Volatile var frameReadError: IOException? = null
            @Volatile var finalFrameReadError: IOException? = null
            val proofAvailable = java.util.concurrent.atomic.AtomicBoolean(false)

            fun reset() {
                probeCount.set(0)
                attemptsQueue.clear()
                frameCount.set(0)
                frameAck.set(42)
                shutdowns.set(0)
                frameReadError = null
                finalFrameReadError = null
                proofAvailable.set(false)
            }
        }
    }

    @Implements(WaylandCompositor::class, isInAndroidSdk = false)
    class ShadowWaylandCompositor {
        companion object {
            val completions = LinkedBlockingQueue<Pair<Int, Int>>()
            @Volatile private var listener: WaylandCompositor.TextInputFallbackListener? = null
            @Volatile var recipientGeneration = 0

            fun reset() {
                completions.clear()
                listener = null
                recipientGeneration = 0
            }

            fun submit(token: Int, hardware: Boolean = false): Boolean =
                listener!!.onTextInputFallback("abc", token, recipientGeneration, hardware)

            fun submit(token: Int, generation: Int, hardware: Boolean = false): Boolean =
                listener!!.onTextInputFallback("abc", token, generation, hardware)

            @Implementation
            @JvmStatic
            fun textInputGeneration(): Int = recipientGeneration

            @Implementation
            @JvmStatic
            fun textInputTargetEpoch(): Int = 0

            @Implementation
            @JvmStatic
            fun textInputCommit(text: String, generation: Int, targetEpoch: Int, batch: Int,
                                hardware: Boolean) {
                recipientGeneration = generation
            }

            @Implementation
            @JvmStatic
            fun __staticInitializer__() {}

            @Implementation
            @JvmStatic
            fun completeTextInputFallback(token: Int, result: Int) {
                completions.offer(token to result)
            }

            @Implementation
            @JvmStatic
            fun setTextInputFallbackListener(l: WaylandCompositor.TextInputFallbackListener?) {
                listener = l
            }

            @Implementation
            @JvmStatic
            fun isTextInputFallbackListener(l: WaylandCompositor.TextInputFallbackListener?): Boolean =
                listener != null && listener === l

            @Implementation
            @JvmStatic
            fun clearTextInputFallbackListener(l: WaylandCompositor.TextInputFallbackListener?) {
                if (listener === l) listener = null
            }
        }
    }
}
