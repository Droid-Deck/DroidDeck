package com.droiddeck.launcher.input

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.util.Log
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.WaylandCompositor
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class SessionClipboard(private val context: Context, private val hasFocus: () -> Boolean) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val handler = Handler(Looper.getMainLooper())
    private val hostFile = File(context.filesDir, "session/android-clipboard")
    private val guestObserverLock = Any()
    private var guestObserver: FileObserver? = null
    private var guestQueueExecutor: ExecutorService? = null
    private var watchedGuestFile: File? = null
    private val pendingGuestClaims = mutableMapOf<File, File>()
    private val deferredGuestCopies = mutableListOf<DeferredCopy>()
    private val restoredBaselines = mutableMapOf<File, Baseline?>()
    private var restoredBaselinesDir: File? = null
    private val replayedFromBaseline = mutableMapOf<String?, String>()
    private var baseline: Baseline? = null
    private var active = false
    private var published = false
    private var shared: String? = null
    private var echo: String? = null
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

    private class Baseline(val text: String?)

    private class DeferredCopy(val claimed: File, val source: File, val text: String, val baseline: Baseline?)

    private fun androidText() = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()

    private fun receiveGuestText(text: String, current: Boolean): Boolean {
        val taken = capture?.takeIf { text != captureBefore }
        if (taken != null && current) {
            capture = null
            handler.removeCallbacks(captureTimeout)
            WaylandCompositor.setClipboardText(shared)
            taken(text)
            return true
        }
        if (!active || !hasFocus() || !current) return false
        shared = text
        published = true
        baseline = Baseline(text)
        if (androidText() != text) {
            echo = text
            clipboard.setPrimaryClip(ClipData.newPlainText("DroidDeck", text))
        }
        return true
    }

    private fun replayDeferredCopies(): Boolean {
        val due = synchronized(guestObserverLock) { deferredGuestCopies.toList().also { deferredGuestCopies.clear() } }
        if (due.isEmpty()) return false
        val now = androidText()
        var applied = false
        due.forEach { copy ->
            val fresh = copy.baseline == null || copy.baseline.text == now ||
                (replayedFromBaseline.containsKey(copy.baseline.text) && replayedFromBaseline[copy.baseline.text] == now)
            if (fresh && receiveGuestText(copy.text, true)) {
                applied = true
                copy.baseline?.let { replayedFromBaseline[it.text] = copy.text }
            }
            synchronized(guestObserverLock) { pendingGuestClaims.remove(copy.claimed) }
            copy.claimed.delete()
        }
        return applied
    }

    private fun watchGuestFile(guestFile: File, initialBaseline: Baseline?) {
        val parent = guestFile.parentFile ?: return
        @Suppress("DEPRECATION")
        val observer = object : FileObserver(parent.path, MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || !isGuestQueueFile(guestFile, path)) return
                synchronized(guestObserverLock) {
                    if (!active || guestObserver !== this) return
                    guestQueueExecutor?.execute { consumeGuestFile(this, File(parent, path)) }
                }
            }
        }
        synchronized(guestObserverLock) {
            if (!active) return
            val executor = Executors.newSingleThreadExecutor { Thread(it, "SessionClipboard") }
            guestQueueExecutor = executor
            executor.execute {
                parent.mkdirs()
                synchronized(guestObserverLock) {
                    if (!active || guestQueueExecutor !== executor) return@execute
                    guestObserver = observer
                    observer.startWatching()
                    executor.execute {
                        readyGuestFiles(guestFile).forEach { consumeGuestFile(observer, it, initialBaseline) }
                    }
                }
            }
        }
    }

    private fun isGuestQueueFile(guestFile: File, name: String) =
        name.startsWith("${guestFile.name}.queue.") && name.endsWith(".ready")

    private fun consumeGuestFile(source: FileObserver, file: File, initialBaseline: Baseline? = null) {
        val claimed = File(file.parentFile, "${file.name}.${System.nanoTime()}.claimed")
        val current = synchronized(guestObserverLock) {
            active && guestObserver === source && file.renameTo(claimed)
        }
        if (!current) return
        val text = try {
            GuestClipboardTextReader.read(claimed)
        } catch (e: IOException) {
            Log.w("SessionClipboard", "Could not read text copied in the desktop", e)
            null
        }
        if (text.isNullOrEmpty()) {
            claimed.delete()
            return
        }
        val deliver = synchronized(guestObserverLock) {
            if (active && guestObserver === source) {
                pendingGuestClaims[claimed] = file
                true
            } else {
                claimed.renameTo(file)
                false
            }
        }
        if (!deliver) return
        handler.post {
            synchronized(guestObserverLock) {
                pendingGuestClaims.remove(claimed)
                if (active && guestObserver === source) {
                    if (restoredBaselines.containsKey(file) || initialBaseline != null) {
                        val copyBaseline = if (restoredBaselines.containsKey(file)) {
                            restoredBaselines.remove(file)
                        } else {
                            initialBaseline
                        }
                        pendingGuestClaims[claimed] = file
                        deferredGuestCopies.add(DeferredCopy(claimed, file, text, copyBaseline))
                        refresh()
                    } else if (receiveGuestText(text, true)) {
                        claimed.delete()
                    } else {
                        pendingGuestClaims[claimed] = file
                        deferredGuestCopies.add(DeferredCopy(claimed, file, text, baseline))
                    }
                } else {
                    claimed.renameTo(file)
                }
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
        bindGuestQueue()
        refresh()
    }

    private fun releaseGuestQueue() {
        guestObserver?.stopWatching()
        guestObserver = null
        guestQueueExecutor?.shutdown()
        guestQueueExecutor = null
        watchedGuestFile = null
        pendingGuestClaims.toMap().forEach { (claimed, file) ->
            claimed.renameTo(file)
            restoredBaselines[file] = baseline
        }
        pendingGuestClaims.clear()
        deferredGuestCopies.forEach { restoredBaselines[it.source] = it.baseline }
        deferredGuestCopies.clear()
    }

    private fun bindGuestQueue() {
        synchronized(guestObserverLock) {
            if (!active) return
            val target = desktopGuestFile(context)
            if (target == watchedGuestFile) return
            releaseGuestQueue()
            val sameQueue = target?.parentFile == restoredBaselinesDir
            if (!sameQueue) restoredBaselines.clear()
            restoredBaselinesDir = target?.parentFile
            watchedGuestFile = target
            target?.let { watchGuestFile(it, baseline.takeIf { sameQueue }) }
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
        baseline = Baseline(androidText())
        val clip = clipboard.primaryClip
        if (clip != null && clip.itemCount == 0) return
        val text = clip?.getItemAt(0)?.text?.toString()
        if (echo != null && text == echo) {
            echo = null
            return
        }
        echo = null
        replayedFromBaseline.clear()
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
