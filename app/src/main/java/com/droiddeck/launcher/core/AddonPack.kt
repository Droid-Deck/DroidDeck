package com.droiddeck.launcher.core

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.lab.LabOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream

internal class AddonPack(
    val name: String, private val sha256: String, val size: Long, private val required: List<String>,
    private val reuseDeviceCopy: Boolean = sha256.isEmpty() && !BuildConfig.CI_BUILD,
    private val labBuild: Boolean = LabOverlay.active != null,
    private val bundle: (Context) -> java.io.InputStream = { it.assets.open("packs/$name.tar.zst") },
    private val sources: List<String>? = null,
) {
    sealed interface State {
        data object Missing : State
        data class Downloading(val progress: Float) : State
        data object Failed : State
        data object Ready : State
    }

    private val mutableState = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = mutableState.asStateFlow()
    private val lock = Any()

    @Volatile var failure: String? = null
        private set

    /** The last download was cut off and can continue, so its failure is not the pack's. */
    @Volatile var cutOff = false
        private set
    @Volatile private var patient = true

    val available: Boolean get() = sha256.isNotEmpty()
    private val tag get() = "pack-$name-${sha256.take(16)}"
    private val urls get() = sources ?: listOfNotNull(
        "https://github.com/$REPO/releases/download/$tag/$name.tar.zst",
        BuildConfig.PR_NUMBER.takeIf { it > 0 }?.let { "https://github.com/$PR_REPO/releases/download/pr-$it/$tag.tar.zst" },
    )

    private fun root(context: Context) = File(context.filesDir, "addons/$name")
    fun dir(context: Context) = File(root(context), version(context))
    fun file(context: Context, relative: String) = File(dir(context), relative)

    fun installed(context: Context): Boolean = version(context).isNotEmpty() && File(dir(context), COMPLETE).isFile

    private fun version(context: Context): String =
        if (reuseDeviceCopy || (labBuild && name != "proot")) deviceCopy(context) ?: sha256 else sha256

    private fun deviceCopy(context: Context): String? = root(context).listFiles().orEmpty()
        .filter { dir ->
            dir.isDirectory && runCatching { File(dir, COMPLETE).readText().trim() }.getOrNull() == dir.name &&
                required.all { File(dir, it).isFile }
        }
        .maxByOrNull { it.lastModified() }?.name

    fun refresh(context: Context): State {
        val now = mutableState.value
        if (now is State.Downloading) return now
        return (if (installed(context)) State.Ready else if (now == State.Failed) State.Failed else State.Missing)
            .also { mutableState.value = it }
    }

    @JvmOverloads
    fun ensure(context: Context, onReady: (Context) -> Unit = {}) = ensure(context, true, onReady)

    private fun ensure(context: Context, wait: Boolean, onReady: (Context) -> Unit = {}) {
        val app = context.applicationContext
        synchronized(lock) {
            if (installed(app)) { mutableState.value = State.Ready; return }
            if (mutableState.value is State.Downloading) {
                if (!wait) patient = false
                return
            }
            patient = wait
            mutableState.value = State.Downloading(0f)
            failure = null
            cutOff = false
        }
        scope.launch {
            val ok = runCatching { install(app) }.onFailure {
                Log.w(TAG, "$name: install failed", it)
                failure = it.toString()
            }.getOrDefault(false)
            mutableState.value = if (ok) State.Ready else State.Failed
            if (ok) onReady(app)
        }
    }

    @JvmOverloads
    fun await(context: Context, running: () -> Boolean = { true }, onState: (State) -> Unit = {}): Boolean {
        if (installed(context)) return true
        ensure(context)
        return follow(context, running, onState)
    }

    /** Like [await], but does not wait for a lost network: a session start goes on without the pack. */
    fun awaitNow(context: Context, running: () -> Boolean): Boolean {
        if (installed(context)) return true
        ensure(context, wait = false)
        return follow(context, running) {}
    }

    private fun follow(context: Context, running: () -> Boolean, onState: (State) -> Unit): Boolean {
        while (running()) {
            val now = state.value
            onState(now)
            when (now) {
                State.Ready -> return installed(context)
                State.Failed -> return false
                else -> try { Thread.sleep(250) } catch (e: InterruptedException) { return false }
            }
        }
        return false
    }

    private fun install(context: Context): Boolean {
        if (!available) {
            failure = if (reuseDeviceCopy) "this build has no pack and none is installed" else "this build has no pack"
            Log.w(TAG, "$name: $failure")
            return false
        }
        val root = root(context).apply { mkdirs() }
        // The bottom desktop runs in a separate process. Keep its lock outside pack cleanup.
        return synchronized(installLocks.computeIfAbsent(name) { Any() }) {
            File(root.parentFile, ".$name.lock").outputStream().channel.use { channel ->
                var remaining = 120
                var held = channel.tryLock()
                while (held == null) {
                    if (!patient && --remaining == 0) {
                        failure = "timed out waiting for another installer"
                        return false
                    }
                    Thread.sleep(250)
                    held = channel.tryLock()
                }
                held.use { installed(context) || installLocked(context, root) }
            }
        }
    }

    private fun installLocked(context: Context, root: File): Boolean {
        val archive = File(root, "$sha256.tar.zst")
        val problems = mutableListOf<String>()
        val downloaded = bundled(context, archive) || urls.any { url ->
            Downloader.downloadFile(url, archive, true, sha256, null, { p -> mutableState.value = State.Downloading(p.coerceIn(0f, 1f)) }, { patient })
                .also {
                    if (it) return@also
                    if (Downloader.canContinue(archive, size, sha256)) cutOff = true
                    Downloader.lastFailure()?.let(problems::add)
                }
        }
        if (!downloaded) {
            failure = problems.joinToString("; ").ifEmpty { "download failed" }
            return false
        }
        val staging = File(root, "$sha256.partial")
        staging.deleteRecursively()
        try {
            if (!FileInputStream(archive).use { TarZst.extract(it, staging) }) {
                failure = "could not unpack the pack"
                return false
            }
            check(required.all { File(staging, it).isFile }) { "$name pack is incomplete" }
            File(staging, COMPLETE).writeText(sha256)
            val target = dir(context)
            target.deleteRecursively()
            check(staging.renameTo(target)) { "could not move the $name pack into place" }
        } finally {
            staging.deleteRecursively()
            archive.delete()
        }
        root.listFiles().orEmpty().filter { it.name != sha256 }.forEach { it.deleteRecursively() }
        return true
    }

    internal fun bundled(context: Context, archive: File): Boolean {
        // Without a bundled pack the archive may be a partial download, which stays.
        val packed = runCatching { bundle(context) }.getOrNull() ?: return false
        val copied = runCatching {
            packed.use { input -> archive.outputStream().use { input.copyTo(it) } }
        }.isSuccess
        if (copied && Hashes.sha256(archive).equals(sha256, ignoreCase = true)) return true
        if (copied) Log.w(TAG, "$name: the bundled pack does not match the pinned digest")
        archive.delete()
        return false
    }

    companion object {
        private const val TAG = "AddonPack"
        private const val REPO = "Droid-Deck/DroidDeck-Components"
        private const val PR_REPO = "Droid-Deck/DroidDeck-CI"
        const val COMPLETE = ".complete"
        private val installLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @JvmField
        val PROOT = AddonPack("proot", BuildConfig.PACK_PROOT_SHA256, BuildConfig.PACK_PROOT_SIZE,
            listOf("libproot.so", "libproot-loader.so"))
        @JvmField
        val DIRECTAUDIO = AddonPack("directaudio", BuildConfig.PACK_DIRECTAUDIO_SHA256, BuildConfig.PACK_DIRECTAUDIO_SIZE,
            listOf("linux-wine11/version.txt", "linux-wine11-systhread/version.txt"))
        val TRACKING = AddonPack("tracking", BuildConfig.PACK_TRACKING_SHA256, BuildConfig.PACK_TRACKING_SIZE, listOf(
            "hand_landmarker.task", "hand_landmarker_lite.task", "pose_landmarker_lite.task",
            "libopencv_java4.so", "libmediapipe_tasks_jni.so"))
        val XBOX = AddonPack("xbox", BuildConfig.PACK_XBOX_SHA256, BuildConfig.PACK_XBOX_SIZE,
            listOf("version", "xodus-cli", "xodus-service"))
        val COMET = AddonPack("comet", BuildConfig.PACK_COMET_SHA256, BuildConfig.PACK_COMET_SIZE,
            listOf("version", "comet"))
        val BUTLER = AddonPack("butler", BuildConfig.PACK_BUTLER_SHA256, BuildConfig.PACK_BUTLER_SIZE,
            listOf("version", "butler", "7z.so", "libc7zip.so"))
        @JvmField
        val POWERVR = AddonPack("powervr", BuildConfig.PACK_POWERVR_SHA256, BuildConfig.PACK_POWERVR_SIZE,
            listOf("runtime.tzst", "version.txt"))
        val UBISOFT = AddonPack("ubisoft", BuildConfig.PACK_UBISOFT_SHA256, BuildConfig.PACK_UBISOFT_SIZE,
            listOf("droiddeck-upc.exe"))
        val ROCKSTAR = AddonPack("rockstar", BuildConfig.PACK_ROCKSTAR_SHA256, BuildConfig.PACK_ROCKSTAR_SIZE,
            listOf("Launcher32.exe", "Launcher64.exe"))
        val DIRT = AddonPack("dirt", BuildConfig.PACK_DIRT_SHA256, BuildConfig.PACK_DIRT_SIZE, listOf("ws2_32.dll"))
        /** The in-game upscaler's bridge DLLs (tools/upscale/bridges), staged by UpscaleComponent. */
        val UPSCALE = AddonPack("upscale", BuildConfig.PACK_UPSCALE_SHA256, BuildConfig.PACK_UPSCALE_SIZE,
            listOf("bridges/x86_64-windows/libxess.dll", "bridges/x86_64-windows/nvngx.dll"))
        val EPIC = AddonPack("epic", BuildConfig.PACK_EPIC_SHA256, BuildConfig.PACK_EPIC_SIZE, listOf("EpicGamesLauncher.exe"))
        /** The Machlator runtime for macOS arm64 games (tools/packs/machlator), staged by MacGames. */
        val MACHLATOR = AddonPack("machlator", BuildConfig.PACK_MACHLATOR_SHA256, BuildConfig.PACK_MACHLATOR_SIZE,
            listOf("version", "machlator"))
        val SYNCTHING = AddonPack("syncthing", BuildConfig.PACK_SYNCTHING_SHA256, BuildConfig.PACK_SYNCTHING_SIZE,
            listOf("libsyncthingnative.so"))
        val WEBRTC = AddonPack("webrtc", BuildConfig.PACK_WEBRTC_SHA256, BuildConfig.PACK_WEBRTC_SIZE,
            listOf("libjingle_peerconnection_so.so"))
        @JvmField
        val TURNIP = AddonPack("turnip", BuildConfig.PACK_TURNIP_SHA256, BuildConfig.PACK_TURNIP_SIZE, listOf(
            "adrenotools-turnip25.1.0.tzst", "adrenotools-turnip-sdk36.tzst",
            "adrenotools-turnip25.1.0-quest1.tzst", "adrenotools-turnip26.3.0-a6xx.tzst",
            "adrenotools-turnip26.3.0-quest2.tzst"))
        val MALI_XWAYLAND = AddonPack("mali-xwayland", BuildConfig.PACK_MALI_XWAYLAND_SHA256, BuildConfig.PACK_MALI_XWAYLAND_SIZE, listOf(
            "linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8/libgallium-26.0.8.so",
            "linuxfs/usr/local/libexec/droiddeck-panvk-x11/Xwayland"))
        val DESKTOP_REMOVAL = AddonPack("desktop-removal", BuildConfig.PACK_DESKTOP_REMOVAL_SHA256, BuildConfig.PACK_DESKTOP_REMOVAL_SIZE, listOf(
            "lxqt-r1.tsv.gzip", "kde-remove.tsv.gzip", "kde-keep.txt.gzip", "emulators-keep.txt.gzip",
            "versions.txt", "sources.json"))
        val VR = AddonPack("vr", BuildConfig.PACK_VR_SHA256, BuildConfig.PACK_VR_SIZE, listOf(
            "droiddeck/bin/linuxarm64/driver_droiddeck.so", "layer/libVkLayer_droiddeck_vr.so"))
        @JvmField
        val IME = AddonPack("ime", BuildConfig.PACK_IME_SHA256, BuildConfig.PACK_IME_SIZE, listOf(
            "usr/local/share/droiddeck/ime-files.json", "usr/local/lib/droiddeck-ime/ibus-engine-pinyin"))
    }
}
