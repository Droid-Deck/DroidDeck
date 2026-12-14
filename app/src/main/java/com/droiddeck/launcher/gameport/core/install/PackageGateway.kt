package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/PackageGateway.kt

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.droiddeck.launcher.gameport.core.device.DeviceProfile
import com.droiddeck.launcher.gameport.di.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.droiddeck.launcher.gameport.core.model.InstallStep
import kotlin.coroutines.resume

/** Talks to Android's package installer. Both install and uninstall may ask the user to confirm. */
@Singleton
class PackageGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val device: DeviceProfile,
) {
    private val packageManager get() = context.packageManager

    /** False on a device without VR: VR patches make no sense there. */
    val isHeadset: Boolean get() = device.isHeadset

    /** The headset family of this device (`meta`, `pico`, `openxr`), null when it is not a headset. */
    val vrFamily: String? get() = device.vrPlatform?.id

    /** True when a game can be given GamePort's name and logo on this system, to get round a block of the games its store knows (see [com.droiddeck.launcher.gameport.core.model.vr.VrPlatform.storeDisguise]). */
    val storeDisguise: Boolean by lazy {
        val platform = device.vrPlatform ?: return@lazy false
        platform.storeDisguise(platform.osVersionProperty?.let(::systemProperty))
    }

    private fun systemProperty(name: String): String? = runCatching {
        ProcessBuilder("getprop", name).redirectErrorStream(true).start().inputStream.bufferedReader().use { it.readText().trim() }
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    /** True when the installed copy of [packageName] carries GamePort's name or logo: the disguise was applied to it, whatever the game's settings say now. */
    fun carriesStoreDisguise(packageName: String): Boolean =
        metaDataString(packageName, com.droiddeck.launcher.gameport.patch.patches.PicoDisguisePatch.MARK) != null || runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString().endsWith(com.droiddeck.launcher.gameport.patch.patches.AppLabelPatch.DISGUISE_SUFFIX)
        }.getOrDefault(false)

    /** The Android version of this device: a game that asks for a newer one is not installable here as it is ([com.droiddeck.launcher.gameport.patch.patches.MinSdkPatch]). */
    val deviceSdk: Int get() = android.os.Build.VERSION.SDK_INT

    fun packageNameOf(apk: File): String? = runCatching {
        packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.packageName
    }.getOrNull()

    /** The APK files of an installed package: the base and its splits. */
    fun apkFilesOf(packageName: String): List<File> = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        (listOf(info.sourceDir) + info.splitSourceDirs.orEmpty()).map(::File)
    }.getOrDefault(emptyList())

    /** An integer from the package's manifest metadata, or null when it has none. */
    fun metaDataInt(packageName: String, key: String): Int? = runCatching {
        packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            .metaData?.takeIf { it.containsKey(key) }?.getInt(key)
    }.getOrNull()

    /** A text from the package's manifest metadata, or null when it has none. */
    fun metaDataString(packageName: String, key: String): String? = runCatching {
        packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            .metaData?.takeIf { it.containsKey(key) }?.getString(key)
    }.getOrNull()

    /**
     * The package name the game's APK declares, when GamePort installed it under a name of its own
     * ([com.droiddeck.launcher.gameport.core.model.RenamedPackages]): Steam names the game's expansion files and its save folders after that one, and they have to be
     * recognised under either. Null for a game installed under its own name.
     */
    fun originalPackageOf(packageName: String): String? =
        metaDataString(packageName, com.droiddeck.launcher.gameport.patch.patches.PackageRenamePatch.META_ORIGINAL)?.takeIf { it != packageName }

    /**
     * The GamePort that patched [packageName], by its package name: the one written into the game, or the released one for a game patched before it was.
     * Null for a package GamePort did not patch.
     */
    fun ownerOf(packageName: String): String? = runCatching {
        val meta = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA).metaData
        meta?.getString("app.gameport.owner")?.takeIf { it.isNotEmpty() }
            ?: if (meta?.containsKey("app.gameport.patch_version") == true) "app.gameport" else null
    }.getOrNull()

    /** The version code of the installed package, or null when it is not installed. */
    /** When the package was last installed or updated (a patch counts), in milliseconds, or null if it is not installed. */
    fun lastUpdateTimeOf(packageName: String): Long? = runCatching { packageManager.getPackageInfo(packageName, 0).lastUpdateTime }.getOrNull()

    fun versionCodeOf(packageName: String): Long? = runCatching { packageManager.getPackageInfo(packageName, 0).longVersionCode }.getOrNull()

    /** The version name of the installed package (one per build of a game, which a patch does not change), or null when it is not installed. */
    fun versionNameOf(packageName: String): String? = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()

    /** The version name an APK file declares, or null when it cannot be read. */
    fun versionNameOfApk(apk: File): String? = runCatching { packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.versionName }.getOrNull()

    /** The version code the game had before GamePort raised it (written into the patched APK), or null for a package GamePort did not patch that way. */
    fun originalVersionCodeOf(packageName: String): Long? = metaDataInt(packageName, "app.gameport.original_version_code")?.toLong()

    fun isInstalled(packageName: String): Boolean = runCatching {
        packageManager.getPackageInfo(packageName, 0)
        true
    }.getOrDefault(false)

    /**
     * Installs one APK, or a base APK with its splits, in a single session. [note] is told the steps (the files handed to the system, the confirmation it asks for),
     * so that a report says where an installation that seems stuck is.
     */
    /**
     * One install at a time. Android shows one confirmation window at a time, and on a headset a window asked while another one is open is lost: its install then waits for ever.
     * An install that comes while another is under way waits its turn here ([InstallStep.WAITING_TURN]); downloads and patches are not held by this.
     */
    private val installTurn = Mutex()

    /** The confirmation window Android asked for the install in flight, kept to be opened again; null when there is none. */
    @Volatile private var confirmation: Intent? = null

    /** The session of the install in flight, -1 when there is none. */
    @Volatile private var inFlightSession = -1

    /**
     * Called with the turn held, before the session of the install is made: installs go one at a time, so every other session of GamePort is nobody's. A process that ended while a
     * confirmation was asked leaves its session behind, with a copy of the game in the system's storage; it is given up here, and what the system answers is told.
     */
    private fun abandonOtherSessions(note: (String) -> Unit) {
        val installer = packageManager.packageInstaller
        val others = runCatching { installer.mySessions }.getOrDefault(emptyList())
        if (others.isEmpty()) return
        var given = 0
        var refused = 0
        var why = ""
        others.forEach { session ->
            runCatching { installer.abandonSession(session.sessionId) }
                .onSuccess { given++ }
                .onFailure { refused++; why = "${it.javaClass.simpleName}: ${it.message}" }
        }
        note("install: $given earlier session(s) of GamePort given up" + if (refused > 0) ", $refused refused by the system ($why)" else "")
    }

    /**
     * Installs one APK, or a base APK with its splits, one install at a time. [onStep] is told where it is, with the progress of the copy. [confirmTimeoutMs], when given, bounds
     * the wait for the confirmation: unconfirmed in time, the session is given up and the outcome is [Outcome.Cancelled]. A job cancelled meanwhile gives up its session too.
     */
    suspend fun install(
        apks: List<File>,
        note: (String) -> Unit = {},
        confirmTimeoutMs: Long? = null,
        onStep: (InstallStep, Float) -> Unit = { _, _ -> },
        onTurn: suspend () -> Unit = {},
    ): Outcome {
        if (!installTurn.tryLock()) {
            note("install: waiting for the install of another game to be done")
            onStep(InstallStep.WAITING_TURN, 0f)
            installTurn.lock()
        }
        try {
            // Told when the turn is there, for what has to be done only for the install under way (and not while it waits).
            onTurn()
            return installInTurn(apks, note, confirmTimeoutMs, onStep)
        } finally {
            confirmation = null
            inFlightSession = -1
            installTurn.unlock()
        }
    }

    private suspend fun installInTurn(apks: List<File>, note: (String) -> Unit, confirmTimeoutMs: Long?, onStep: (InstallStep, Float) -> Unit): Outcome {
        val installer = packageManager.packageInstaller
        val total = apks.sumOf { it.length() }
        onStep(InstallStep.COPYING, 0f)
        abandonOtherSessions(note)
        val copyStartedAt = android.os.SystemClock.elapsedRealtime()
        val sessionId = withContext(Dispatchers.IO) {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            // From Android 12, an installer may update, without asking, an app it installed itself, when the system's conditions are met
            // (the app is not running, among others). If they are not, the system asks as before, which is also what Android 11 always does
            // (the Nvidia Shield): the confirmation is handled below either way.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = installer.createSession(params)
            inFlightSession = id
            try {
                installer.openSession(id).use { session ->
                    var written = 0L
                    var reportedAtMs = 0L
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    apks.forEach { apk ->
                        apk.inputStream().use { input ->
                            session.openWrite(apk.name, 0, apk.length()).use { output ->
                                while (true) {
                                    // A cancelled install stops copying, not at the end of a file of gigabytes.
                                    ensureActive()
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    output.write(buffer, 0, read)
                                    written += read
                                    // Told a few times a second, not at each block: on a fast storage a block takes a few milliseconds.
                                    val nowMs = android.os.SystemClock.elapsedRealtime()
                                    if (nowMs - reportedAtMs >= COPY_REPORT_EVERY_MS) {
                                        reportedAtMs = nowMs
                                        onStep(InstallStep.COPYING, if (total > 0) written.toFloat() / total else 0f)
                                    }
                                }
                                session.fsync(output)
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                runCatching { installer.abandonSession(id) }
                throw e
            }
            id
        }
        note("install: ${total / (1024 * 1024)} MB handed to the system's installer, committing (copied in ${(android.os.SystemClock.elapsedRealtime() - copyStartedAt) / 1000} s)")
        // Committed: Android works, and asks for a confirmation when it needs one ([InstallStep.AWAITING_CONFIRMATION]).
        onStep(InstallStep.WORKING, 1f)
        var installed = false
        try {
            val await: suspend () -> Outcome = {
                awaitStatus(sessionId, note, onConfirmation = { window -> confirmation = window; onStep(InstallStep.AWAITING_CONFIRMATION, 1f) }) { intentSender ->
                    installer.openSession(sessionId).use { it.commit(intentSender) }
                }
            }
            val outcome = if (confirmTimeoutMs == null) await() else withTimeoutOrNull(confirmTimeoutMs) { await() }
                ?: Outcome.Cancelled.also { note("install: the confirmation did not come in time, the install is given up") }
            installed = outcome == Outcome.Success
            return outcome
        } finally {
            // Not installed (cancelled, refused, timed out, or the job ended): the session does not stay behind with its copy of the game.
            if (!installed) runCatching { installer.abandonSession(sessionId) }
        }
    }

    /** What an APK says about itself, enough to tell the builds of one game apart. Null when it cannot be read. */
    fun inspect(apk: java.io.File): ApkInfo? {
        val info = packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_CONFIGURATIONS) ?: return null
        val features = info.reqFeatures.orEmpty().mapNotNull { it.name }
        return ApkInfo(
            file = apk,
            packageName = info.packageName,
            versionCode = info.longVersionCode,
            versionName = info.versionName,
            forWatch = "android.hardware.type.watch" in features,
            forHeadset = "android.hardware.vr.headtracking" in features,
        )
    }

    suspend fun uninstall(packageName: String): Outcome =
        awaitStatus(packageName.hashCode()) { intentSender -> packageManager.packageInstaller.uninstall(packageName, intentSender) }

    /**
     * Removes a package with the turn of the installs held: Android shows one confirmation at a time and loses the others, so a removal that opens its window while an
     * install's is open is never seen. Gives up after [waitMs] without an answer, so a window nobody sees does not hold the other installs for ever.
     */
    suspend fun uninstallInTurn(packageName: String, waitMs: Long = UNINSTALL_WAIT_MS): Outcome {
        installTurn.lock()
        try {
            return kotlinx.coroutines.withTimeoutOrNull(waitMs) { uninstall(packageName) } ?: Outcome.Cancelled
        } finally {
            installTurn.unlock()
        }
    }

    private suspend fun awaitStatus(token: Int, note: (String) -> Unit = {}, onConfirmation: ((Intent) -> Unit)? = null, start: (android.content.IntentSender) -> Unit): Outcome =
        suspendCancellableCoroutine { continuation ->
            val action = "${context.packageName}.PACKAGE_RESULT.$token"
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            @Suppress("DEPRECATION")
                            val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            if (confirmation == null) note("install: the system asks for a confirmation but gave no window to open")
                            else {
                                note("install: the system asks for a confirmation, its window is opened")
                                onConfirmation?.invoke(Intent(confirmation))
                                runCatching { context.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                    .onFailure { note("install: the confirmation window could not be opened (${it.javaClass.simpleName}: ${it.message})") }
                            }
                        }
                        else -> {
                            context.unregisterReceiver(this)
                            val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                            if (continuation.isActive) {
                                continuation.resume(
                                    when (status) {
                                        PackageInstaller.STATUS_SUCCESS -> Outcome.Success
                                        PackageInstaller.STATUS_FAILURE_ABORTED -> Outcome.Cancelled
                                        PackageInstaller.STATUS_FAILURE_CONFLICT -> Outcome.Conflict
                                        else -> Outcome.Failure(message)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            continuation.invokeOnCancellation { runCatching { context.unregisterReceiver(receiver) } }

            val pending = PendingIntent.getBroadcast(
                context,
                token,
                Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            runCatching { start(pending.intentSender) }.onFailure {
                runCatching { context.unregisterReceiver(receiver) }
                if (continuation.isActive) continuation.resume(Outcome.Failure(it.message))
            }
        }

    sealed interface Outcome {
        data object Success : Outcome

        /** The user dismissed the confirmation. */
        data object Cancelled : Outcome

        /** Another version signed with a different key is installed. */
        data object Conflict : Outcome

        data class Failure(val reason: String?) : Outcome
    }

    /** Emits whenever any package is added or removed on the device. */
    fun packageChanges(): kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        trySend(Unit)
        awaitClose { context.unregisterReceiver(receiver) }
    }
}

/** The copy of the APKs into the install session is done in blocks of this size, and its progress is told a few times a second. */
private const val COPY_BUFFER_BYTES = 1 shl 20
private const val COPY_REPORT_EVERY_MS = 250L
private const val UNINSTALL_WAIT_MS = 60_000L

/** The facts about an APK that decide which build of a game suits a device. */
data class ApkInfo(
    val file: java.io.File,
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val forWatch: Boolean,
    val forHeadset: Boolean,
)

private const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"

/** The permissions that stand for the access to files once the system no longer offers it as it was, any of which given means the access is there. */
private val STORAGE_ALTERNATIVES = listOf(
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.READ_MEDIA_IMAGES",
    "android.permission.READ_MEDIA_VIDEO",
    "android.permission.READ_MEDIA_AUDIO",
    "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
)
