package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.LaunchCoordinator
import com.droiddeck.launcher.stores.Store
import java.io.File

class WindowsClient(
    val store: Store,
    val appId: Long,
    val installerUrl: String,
    private val setupPath: String,
    private val launcherPath: String,
    private val iconPath: String,
    val library: String,
    val nameRes: Int,
) {
    val downloadId: String get() = "${store.id}-client"
    val downloadKey: String get() = "${store.id}:$downloadId"

    private class OpenRequest(val args: List<String>, val since: Long?) {
        val current: Boolean get() = since == null || since == LaunchCoordinator.mark()
    }

    @Volatile private var pendingOpen: OpenRequest? = null

    @Volatile private var fetchRequest = 0L

    @Volatile var opener: ((List<String>) -> Unit)? = null
        set(value) {
            field = value
            if (value != null) pendingOpen?.let { request -> pendingOpen = null; if (request.current) value(request.args) }
        }

    fun prefix(context: Context) = File(LinuxRuntime.rootDir(context), "$COMPATDATA/$appId")

    fun launcher(context: Context) = File(prefix(context), "pfx/drive_c/$launcherPath")

    fun installed(context: Context) = launcher(context).isFile

    fun setup(context: Context) = File(LinuxRuntime.rootDir(context), setupPath)

    private val guestPrefix: String get() = "/$COMPATDATA/$appId"

    val guestLauncher: String get() = "$guestPrefix/pfx/drive_c/$launcherPath"

    val guestSetup: String get() = "/$setupPath"

    fun profile(context: Context): Pair<String, String>? =
        (appId.toString() to context.getString(nameRes)).takeIf { installed(context) }

    fun launcherEntry(installed: Boolean): Library.SteamGame? =
        if (!installed) null
        else Library.SteamGame(appId = appId.toInt(), name = store.label, art = null, library = library, gameId = appId, source = store.id)

    fun icon(context: Context): File? {
        val out = File(context.filesDir, "${store.id}-art/launcher/icon.png")
        if (out.isFile) return out
        val exe = File(prefix(context), "pfx/drive_c/$iconPath").takeIf { it.isFile } ?: return null
        val bitmap = runCatching { com.droiddeck.launcher.files.PeIconExtractor.extract(exe) }.getOrNull() ?: return null
        return runCatching {
            out.parentFile?.mkdirs()
            val tmp = File(out.path + ".tmp")
            tmp.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            check(tmp.renameTo(out))
            out
        }.getOrNull()
    }

    fun open(args: List<String> = emptyList()) = deliver(OpenRequest(args, null))

    internal fun requestFetch(since: Long) {
        fetchRequest = since
    }

    internal fun openFetched() = deliver(OpenRequest(emptyList(), fetchRequest))

    private fun deliver(request: OpenRequest) {
        com.droiddeck.launcher.stores.StoresState.post {
            if (request.current) opener?.invoke(request.args) ?: run { pendingOpen = request }
        }
    }

    companion object {
        private const val COMPATDATA = "root/.local/share/Steam/steamapps/compatdata"
        internal const val MIN_SETUP = 1L shl 20

        val all: List<WindowsClient> get() = listOf(BattleNet.CLIENT, Nexon.CLIENT)

        fun byLibrary(library: String): WindowsClient? = all.firstOrNull { it.library == library }

        fun byStore(store: Store?): WindowsClient? = all.firstOrNull { it.store == store }

        fun setupReady(file: File): Boolean = runCatching {
            file.length() >= MIN_SETUP && file.inputStream().use { input ->
                val head = ByteArray(2)
                input.read(head) == 2 && head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte()
            }
        }.getOrDefault(false)
    }
}
