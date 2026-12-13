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
        FAILED,
    }

    private val bionic: ProtonExtras.Tool get() = ProtonExtras.tools.first { it.id == ProtonExtras.BIONIC }

    private const val PENDING_PREFS = "upscaler-bionic-pending"
    private const val PENDING_KEY = "scopes"

    /** Games whose move to DroidDeck-Bionic waited ([Result.BUSY]): retried by [runPending] when no session runs. */
    fun addPending(context: Context, scope: String) {
        val prefs = context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
        val now = prefs.getStringSet(PENDING_KEY, emptySet()).orEmpty()
        if (scope !in now) prefs.edit().putStringSet(PENDING_KEY, now + scope).apply()
    }

    /**
     * Retries the waiting moves for games that still have an NPU engine; a game switched off or to a GPU engine meanwhile
     * is dropped. Blocks: call it off the main thread. [onResult] gets each game's result.
     */
    fun runPending(context: Context, onInstall: () -> Unit = {}, onResult: (Result, String?) -> Unit = { _, _ -> }) {
        if (SessionState.running) return
        val prefs = context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
        val waiting = prefs.getStringSet(PENDING_KEY, emptySet()).orEmpty()
        if (waiting.isEmpty()) return
        val config = runCatching { GameEnvironmentStore.read(context) }.getOrNull() ?: return
        val left = waiting.filter { scope ->
            if (com.droiddeck.launcher.core.GameUpscaler.choice(config, scope)?.engine?.npu != true) return@filter false
            val (result, problem) = ensureBionic(context, scope, onInstall)
            onResult(result, problem)
            result == Result.BUSY
        }.toSet()
        prefs.edit().putStringSet(PENDING_KEY, left).apply()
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
