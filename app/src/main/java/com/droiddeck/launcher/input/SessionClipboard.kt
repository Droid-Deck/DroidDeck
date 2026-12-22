package com.droiddeck.launcher.input

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.util.Log
import androidx.lifecycle.ViewModel
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class SessionClipboard(
    private val context: Context,
    private val readGuestText: (File) -> String? = GuestClipboardTextReader::read,
    private val queueState: DesktopQueueState = DesktopQueueState(),
    private val hasFocus: () -> Boolean,
) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val handler = Handler(Looper.getMainLooper())
    private val hostFile = File(context.filesDir, "session/android-clipboard")
    private val guestObserverLock = queueState.lock
    private var guestObserver: FileObserver? = null
    private var guestQueueExecutor: ExecutorService? = null
    private var watchedGuestFile: File? = null
    private val pendingGuestClaims = mutableMapOf<File, GuestClaim>()
    private val deferredGuestCopies = mutableListOf<DeferredCopy>()
    private var active = false
    private var published = false
    private var shared: String? = null
    private var echo: String? = null
    private var guestWrite: String? = null
    private var capture: ((String?) -> Unit)? = null
    private var captureBefore: String? = null
    private var captureLate: (() -> Unit)? = null
    private val androidListener = ClipboardManager.OnPrimaryClipChangedListener { refresh(changed = true) }
    private val sessionIdListener: () -> Unit = { handler.post { bindGuestQueue() } }
    private val guestListener = object : WaylandCompositor.ClipboardListener {
        override fun onGuestClipboardText(text: String) {
            handler.post { receiveGuestText(text, WaylandCompositor.isClipboardListener(this)) }
        }
    }

    internal data class AndroidSelection(val text: String?, val hasClip: Boolean, val timestamp: Long?)

    class DesktopQueueState : ViewModel() {
        internal val lock = Any()
        internal val admittedGenerations = mutableMapOf<File, Long>()
        internal var directory: File? = null
        internal var selection: AndroidSelection? = null
        @Volatile internal var generation = 0L
    }

    private class GuestClaim(val source: File, val generation: Long)

    private class DeferredCopy(val claimed: File, val text: String, val generation: Long)

    private fun observeAndroidSelection(clip: ClipData? = clipboard.primaryClip): AndroidSelection {
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        val selection = AndroidSelection(text, clip != null, clip?.description?.timestamp)
        if (selection != queueState.selection) {
            // A guest write advances the selection without invalidating other copies admitted in this generation.
            if (guestWrite == null || guestWrite != text) {
                queueState.generation++
            }
            queueState.selection = selection
        }
        return selection
    }

    private fun receiveGuestText(text: String, current: Boolean) {
        if (!current) return
        val taken = capture?.takeIf { text != captureBefore }
        if (taken != null) {
            capture = null
            handler.removeCallbacks(captureTimeout)
            WaylandCompositor.setClipboardText(shared)
            taken(text)
            return
        }
        if (active && hasFocus()) applyGuestClipboard(text, observeAndroidSelection())
    }

    private fun applyGuestClipboard(text: String, selection: AndroidSelection) {
        shared = text
        published = true
        if (selection.text != text) {
            echo = text
            guestWrite = text
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("DroidDeck", text))
                observeAndroidSelection()
            } catch (e: RuntimeException) {
                // Text within the queue's limits can still exceed the Binder transaction limit.
                Log.w("SessionClipboard", "Could not copy the desktop's text to Android", e)
                echo = null
                shared = selection.text
            } finally {
                guestWrite = null
            }
        }
    }

    private fun replayDeferredCopies(): Boolean {
        val due = synchronized(guestObserverLock) { deferredGuestCopies.toList().also { deferredGuestCopies.clear() } }
        if (due.isEmpty()) return false
        var applied = false
        due.forEach { copy ->
            val selection = observeAndroidSelection()
            if (copy.generation == queueState.generation) {
                applyGuestClipboard(copy.text, selection)
                applied = true
            }
            synchronized(guestObserverLock) { pendingGuestClaims.remove(copy.claimed) }
            copy.claimed.delete()
        }
        return applied
    }

    private fun watchGuestFile(guestFile: File, initialGeneration: Long) {
        val parent = guestFile.parentFile ?: return
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(parent.path, MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || !isGuestQueueFile(guestFile, path)) return
                synchronized(guestObserverLock) {
                    if (!active || guestObserver !== this) return
                    val file = File(parent, path)
                    queueState.admittedGenerations.putIfAbsent(file, queueState.generation)
                    guestQueueExecutor?.execute { consumeGuestFile(this, file) }
                }
            }
        }
        synchronized(guestObserverLock) {
            if (!active) return
            val backlog = readyGuestFiles(guestFile).toSet()
            val executor = Executors.newSingleThreadExecutor { Thread(it, "SessionClipboard") }
            guestQueueExecutor = executor
            executor.execute {
                parent.mkdirs()
                synchronized(guestObserverLock) {
                    if (!active || guestQueueExecutor !== executor) return@execute
                    guestObserver = observer
                    observer.startWatching()
                    val ready = readyGuestFiles(guestFile)
                    ready.forEach {
                        val generation = if (it in backlog) initialGeneration else queueState.generation
                        queueState.admittedGenerations.putIfAbsent(it, generation)
                    }
                    executor.execute {
                        ready.forEach { consumeGuestFile(observer, it) }
                    }
                }
            }
        }
    }

    private fun isGuestQueueFile(guestFile: File, name: String) =
        name.startsWith("${guestFile.name}.queue.") && name.endsWith(".ready")

    private fun consumeGuestFile(source: FileObserver, file: File) {
        val claimed = File(file.parentFile, "${file.name}.${System.nanoTime()}.claimed")
        val claim = synchronized(guestObserverLock) {
            if (!active || guestObserver !== source) return
            val admitted = queueState.admittedGenerations
            val generation = admitted[file] ?: return
            if (!file.renameTo(claimed)) {
                if (!file.exists()) admitted.remove(file)
                return
            }
            admitted.remove(file)
            GuestClaim(file, generation).also { pendingGuestClaims[claimed] = it }
        }
        val text = try {
            readGuestText(claimed).orEmpty()
        } catch (e: IOException) {
            Log.w("SessionClipboard", "Could not read text copied in the desktop", e)
            ""
        }
        synchronized(guestObserverLock) {
            if (pendingGuestClaims[claimed] !== claim) {
                if (queueState.admittedGenerations.containsKey(file)) claimed.renameTo(file)
                return
            }
            if (text.isEmpty()) {
                pendingGuestClaims.remove(claimed)
                claimed.delete()
                return
            }
        }
        handler.post {
            synchronized(guestObserverLock) {
                if (pendingGuestClaims[claimed] !== claim) return@synchronized
                deferredGuestCopies.add(DeferredCopy(claimed, text, claim.generation))
                refresh()
            }
        }
    }

    private val captureTimeout = Runnable {
        val taken = capture ?: return@Runnable
        capture = null
        captureLate?.invoke()
        taken(null)
    }

    fun captureGuest(timeoutMs: Long, onTimeout: () -> Unit = {}, onText: (String?) -> Unit) {
        capture?.let { handler.removeCallbacks(captureTimeout); it(null) }
        capture = onText
        captureLate = onTimeout
        captureBefore = shared
        handler.postDelayed(captureTimeout, timeoutMs)
    }

    fun start() {
        synchronized(guestObserverLock) {
            if (active) return
            active = true
        }
        clipboard.addPrimaryClipChangedListener(androidListener)
        WaylandCompositor.setClipboardListener(guestListener)
        SessionState.sessionIdListener = sessionIdListener
        if (queueState.generation == 0L && hasFocus()) observeAndroidSelection()
        bindGuestQueue()
        refresh()
    }

    private fun releaseGuestQueue() {
        guestObserver?.stopWatching()
        guestObserver = null
        guestQueueExecutor?.shutdown()
        guestQueueExecutor = null
        watchedGuestFile = null
        pendingGuestClaims.forEach { (claimed, claim) ->
            queueState.admittedGenerations[claim.source] = claim.generation
            claimed.renameTo(claim.source)
        }
        pendingGuestClaims.clear()
        deferredGuestCopies.clear()
    }

    private fun bindGuestQueue() {
        synchronized(guestObserverLock) {
            if (!active) return
            val target = desktopGuestFile(context)
            if (target == watchedGuestFile) return
            releaseGuestQueue()
            val sameQueue = target?.parentFile == queueState.directory
            if (!sameQueue) queueState.admittedGenerations.clear()
            queueState.directory = target?.parentFile
            watchedGuestFile = target
            target?.let { watchGuestFile(it, queueState.generation) }
        }
    }

    fun stop() {
        synchronized(guestObserverLock) {
            if (!active) return
            active = false
            releaseGuestQueue()
        }
        if (SessionState.sessionIdListener === sessionIdListener) SessionState.sessionIdListener = null
        handler.removeCallbacks(captureTimeout)
        capture?.let { capture = null; it(null) }
        clipboard.removePrimaryClipChangedListener(androidListener)
        WaylandCompositor.clearClipboardListener(guestListener)
        handler.removeCallbacksAndMessages(null)
    }

    fun refresh(changed: Boolean = false) {
        if (!active || !hasFocus()) return
        if (replayDeferredCopies()) return
        val clip = clipboard.primaryClip
        if (clip != null && clip.itemCount == 0) return
        val text = observeAndroidSelection(clip).text
        if (echo != null && text == echo) {
            echo = null
            return
        }
        echo = null
        if (!changed && published && text == shared) return
        publish(text)
    }

    private fun publish(text: String?) {
        published = true
        shared = text
        WaylandCompositor.setClipboardText(text)
        val pending = File(hostFile.parentFile, "android-clipboard.pending")
        try {
            hostFile.parentFile?.mkdirs()
            pending.writeText(text.orEmpty(), Charsets.UTF_8)
            Os.rename(pending.path, hostFile.path)
        } catch (e: IOException) {
            Log.w("SessionClipboard", "Could not share text with Xwayland", e)
        } catch (e: android.system.ErrnoException) {
            Log.w("SessionClipboard", "Could not publish text for Xwayland", e)
        } finally {
            pending.delete()
        }
    }

    companion object {
        private fun guestRoot(context: Context) = File(context.filesDir, "session/guest-clipboard")

        fun guestFile(context: Context, sessionId: String) = File(File(guestRoot(context), sessionId), "text")

        private fun desktopGuestFile(context: Context): File? {
            val sessionId = SessionState.sessionId ?: return null
            return if (SessionState.mode == SessionService.MODE_DESKTOP) guestFile(context, sessionId) else null
        }

        fun readyGuestFiles(guestFile: File): List<File> =
            guestFile.parentFile?.listFiles()
                ?.filter { it.name.startsWith("${guestFile.name}.queue.") && it.name.endsWith(".ready") }
                ?.sortedBy { it.name }
                .orEmpty()

        fun clearGuestQueue(context: Context, keepSessionId: String) {
            guestRoot(context).listFiles()?.filter { it.name != keepSessionId }?.forEach { it.deleteRecursively() }
        }
    }
}
