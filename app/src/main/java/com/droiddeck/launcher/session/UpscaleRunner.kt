package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.runtime.NativeGuest

/**
 * NPU engines of the in-game upscaler run only in bionic games: the PRoot/glibc build of the layer has no QNN, so a
 * game on any other Proton runs the matching GPU engine. Picking an NPU engine therefore moves the game to
 * DroidDeck-Bionic, installing it first when it is missing. Left alone: a game on the x86-64 anti-cheat build (its
 * anti-cheat needs that build), and devices without Run without proot (DroidDeck-Bionic is not offered there).
 */
object UpscaleRunner {
    private const val TAG = "UpscaleRunner"

    enum class Result {
        /** The game already starts with DroidDeck-Bionic. */
        ALREADY,
        /** The game's pick now names DroidDeck-Bionic (from its next start). */
        MOVED,
        /** Kept on the x86-64 anti-cheat build. */
        KEPT_ANTICHEAT,
        /** DroidDeck-Bionic is not offered here (Run without proot is off). */
        NO_NATIVE,
        /** DroidDeck-Bionic is missing and cannot be installed now (a session runs, or another Proton install does). */
        BUSY,
        /** The game was switched off its NPU engine while DroidDeck-Bionic downloaded: its Proton is left as it was. */
        NOT_WANTED,
        FAILED,
    }

    private val bionic: ProtonExtras.Tool get() = ProtonExtras.tools.first { it.id == ProtonExtras.BIONIC }

    private const val PENDING_PREFS = "upscaler-bionic-pending"
    private const val PENDING_KEY = "scopes"

    private val pendingLock = Any()
    private val pendingRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Runs the waiting moves after a Proton install ends (set by the front end, which reports the results). */
    @Volatile var retryPending: ((Context) -> Unit)? = null

    private fun pending(context: Context): Set<String> =
        context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).getStringSet(PENDING_KEY, emptySet()).orEmpty()

    /** Games whose move to DroidDeck-Bionic waited ([Result.BUSY]): retried by [runPending] when no session runs. */
    fun addPending(context: Context, scope: String) = synchronized(pendingLock) {
        val now = pending(context)
        if (scope !in now) context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(PENDING_KEY, now + scope).commit()
    }

    private fun removePending(context: Context, scope: String) = synchronized(pendingLock) {
        val now = pending(context)
        if (scope in now) context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(PENDING_KEY, now - scope).commit()
    }

    /** The game's saved upscaler choice still names an NPU engine (read now, not from an earlier copy). */
    internal fun wantsNpu(context: Context, scope: String): Boolean =
        runCatching { GameEnvironmentStore.read(context) }.getOrNull()
            ?.let { com.droiddeck.launcher.core.GameUpscaler.choice(it, scope)?.engine?.npu } == true

    /**
     * Retries the waiting moves when nothing blocks them now: called when a Proton install ends and right after a move
     * is queued (the install that blocked it may have ended in between). A session or another install keeps them queued.
     */
    fun retryIfFree(context: Context) {
        if (SessionState.running || ProtonExtras.installInProgress || pending(context).isEmpty()) return
        retryPending?.invoke(context.applicationContext)
    }

    /**
     * Retries the waiting moves for games that still have an NPU engine; a game switched off or to a GPU engine meanwhile
     * is dropped. Games queued while this runs are taken in the same pass. Blocks: call it off the main thread.
     * [onResult] gets each game's result.
     */
    fun runPending(context: Context, onInstall: () -> Unit = {}, onResult: (Result, String?) -> Unit = { _, _ -> }) {
        if (SessionState.running) return
        // Set before taking the guard: a request refused here is then seen by the pass that holds it.
        rerun = true
        if (!pendingRunning.compareAndSet(false, true)) return
        try {
            while (rerun && !SessionState.running) {
                rerun = false
                pass(context, onInstall, onResult)
            }
        } finally {
            pendingRunning.set(false)
        }
        if (rerun && !SessionState.running) runPending(context, onInstall, onResult)
    }

    @Volatile private var rerun = false

    private fun pass(context: Context, onInstall: () -> Unit, onResult: (Result, String?) -> Unit) {
        val tried = HashSet<String>()
        while (!SessionState.running) {
            val scope = synchronized(pendingLock) { pending(context).firstOrNull { it !in tried } } ?: break
            tried += scope
            if (!wantsNpu(context, scope)) {
                removePending(context, scope)
                continue
            }
            val (result, problem) = ensureBionic(context, scope, onInstall)
            onResult(result, problem)
            if (result != Result.BUSY) removePending(context, scope)
        }
    }

    internal fun isBionic(dir: String?, prefix: String): Boolean = dir != null && dir.startsWith(prefix)

    /** The Proton folder name the game starts with: its own pick, else the default; null when neither is known. */
    internal fun effectiveDir(pick: ProtonDefault.GameChoice?, defaultDir: String?): String? = pick?.dir ?: defaultDir

    /**
     * Moves [scope] to DroidDeck-Bionic for its NPU engine. Blocks (it may download DroidDeck-Bionic): call it off the
     * main thread. [onInstall] is called once before a download starts. Returns what happened and, for [Result.FAILED],
     * why.
     */
    fun ensureBionic(context: Context, scope: String, onInstall: () -> Unit = {}): Pair<Result, String?> = runCatching {
        if (!NativeGuest.enabled(context)) return@runCatching Result.NO_NATIVE to null
        val tool = bionic
        val protons = ComponentsManager.protons(context)
        val pick = ProtonDefault.gameChoice(context, scope)
        val defaultDir = ProtonDefault.selectedId(context, protons)?.let { id -> protons.firstOrNull { it.id == id }?.dir?.name }
        val current = effectiveDir(pick, defaultDir)
        if (isBionic(current, tool.prefix)) return@runCatching Result.ALREADY to null
        val currentProton = current?.let { dir -> protons.firstOrNull { !it.valve && it.dir.name == dir } }
        if (currentProton != null && ProtonExtras.x86_64Build(currentProton.dir)) return@runCatching Result.KEPT_ANTICHEAT to null
        if (ProtonExtras.installed(context, tool) == null) {
            if (SessionState.running || ProtonExtras.installInProgress) return@runCatching Result.BUSY to null
            onInstall()
            ProtonExtras.install(context, tool) { _, _ -> }?.let { problem -> return@runCatching Result.FAILED to problem }
            // The download can take minutes: the player may have picked a GPU engine or Off meanwhile.
            if (!wantsNpu(context, scope)) return@runCatching Result.NOT_WANTED to null
        }
        val dir = ProtonExtras.installed(context, tool) ?: return@runCatching Result.FAILED to null
        val proton = ComponentsManager.protons(context).firstOrNull { !it.valve && it.dir.name == dir }
            ?: return@runCatching Result.FAILED to null
        ProtonDefault.requestGame(context, scope, proton)
        Log.i(TAG, "upscaler NPU engine: $scope now starts with $dir (was ${current ?: "the default"})")
        Result.MOVED to null
    }.getOrElse {
        Log.w(TAG, "could not move $scope to DroidDeck-Bionic", it)
        Result.FAILED to (it.message ?: it.javaClass.simpleName)
    }
}
