package com.droiddeck.launcher.stores

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.frontend.Library
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

object StoreLaunch {
    private const val TAG = "StoreLaunch"
    const val LAUNCHER = ".droiddeck-launch.bat"
    const val EPIC_CODE = ".droiddeck-epic-code"
    const val EPIC_ARGS = ".droiddeck-epic-args"
    const val EPIC_OWNERSHIP = ".droiddeck-epic-ovt"
    const val EPIC_OWNERSHIP_REQUIRED = "ownershipToken"
    const val UBISOFT_LAUNCH = ".droiddeck-ubisoft.json"
    /** DroidDeck-Bionic's Wine has Android's root on Z:; that tool sets this to the guest's root as its Wine names it. */
    const val GUEST_ROOT = "DROIDDECK_GUEST_ROOT"
    private const val ROOT_VAR = "DD_R"
    private const val UBISOFT_SERVICE = "%$ROOT_VAR%\\usr\\local\\lib\\droiddeck-ubisoft\\droiddeck-upc.exe"
    const val EPIC_PARENT = "%$ROOT_VAR%\\usr\\local\\lib\\droiddeck-epic\\EpicGamesLauncher.exe"
    /** Per-game environment switch: 1 starts any Epic game under [EPIC_PARENT], 0 never does. */
    const val EPIC_PARENT_SWITCH = "DD_EPIC_PARENT"
    /** Epic app names whose launchers treat the game as unowned unless a process named EpicGamesLauncher.exe started it. */
    val EPIC_PARENT_TITLES = setOf(
        "9d2d0eb64d5c44529cece33fe2a46482", "8769e24080ea413b8ebca3f1b8c50951", "Heather",
        "c180bd9859624278aa20f1333918498a", "0828ecd4297c4f89bfcc45420e695b67",
        "e5f031908d2e460b8757387d1a136e48", "afd9f29c1af44610b9e0f9b69742e257",
        "7133a8c315324112a3eee2458f0a8242",
    )
    const val EA_ENV = ".droiddeck-ea-env"
    /** A sleeping stand-in that the launch hook installs; older EA SDKs require a running Origin process. */
    const val EA_ORIGIN = "C:\\Program Files (x86)\\Origin\\Origin.exe"

    fun writeLauncher(folder: File, sidecar: StoreGameSidecar): StoreGameSidecar {
        val needs = sidecar.args.isNotEmpty() || sidecar.env.isNotEmpty() || sidecar.store == Store.EPIC || sidecar.store == Store.EA || sidecar.store == Store.UBISOFT || sidecar.store == Store.ROCKSTAR
        val file = File(folder, LAUNCHER)
        if (sidecar.store == Store.ROCKSTAR && java.nio.file.Files.isSymbolicLink(file.toPath())) return sidecar.copy(launcher = null)
        if (!needs || sidecar.isMac) { file.delete(); return sidecar.copy(launcher = null) }
        file.writeText(launcherText(sidecar))
        return sidecar.copy(launcher = LAUNCHER)
    }

    fun launcherText(sidecar: StoreGameSidecar): String {
        val exe = sidecar.exe.replace('/', '\\').replace("%", "%%")
        val dir = sidecar.workdir?.let { if (it.isEmpty()) "" else it.replace('/', '\\').replace("%", "%%") }
            ?: exe.substringBeforeLast('\\', "")
        val lines = ArrayList<String>()
        lines += "@echo off"
        lines += if (sidecar.store == Store.ROCKSTAR) "setlocal DisableDelayedExpansion" else "setlocal"
        if (sidecar.store != Store.ROCKSTAR) lines += "rem Written by DroidDeck for ${sidecar.store.label}: ${sidecar.title}. Steam's shortcut runs this file."
        lines += "cd /d \"%~dp0$dir\""
        for ((k, v) in sidecar.env) if (ENV_NAME.matches(k)) lines += "set \"$k=${v.replace("\"", "")}\""
        val fromStore = if (sidecar.store == Store.EPIC) com.droiddeck.launcher.stores.epic.EpicClientLibrary.savedLaunchArgs(sidecar) else emptyList()
        val args = sidecar.args.joinToString(" ") { if (needsBatchArg(sidecar.store, it, it in fromStore)) batchArg(it) else quoteArg(it) }
        val run = "\"%~dp0$exe\"" + (if (args.isNotEmpty()) " $args" else "")
        if (sidecar.store == Store.EPIC || sidecar.store == Store.UBISOFT) {
            lines += "set \"$ROOT_VAR=Z:\""
            lines += "if defined $GUEST_ROOT set \"$ROOT_VAR=%$GUEST_ROOT%\""
        }
        if (sidecar.store == Store.EPIC) {
            lines += "set \"$PARENT_VAR=${if (sidecar.id in EPIC_PARENT_TITLES) "1" else ""}\""
            lines += "if \"%$EPIC_PARENT_SWITCH%\"==\"1\" set \"$PARENT_VAR=1\""
            lines += "if \"%$EPIC_PARENT_SWITCH%\"==\"0\" set \"$PARENT_VAR=\""
            lines += "if defined $PARENT_VAR set \"SteamAppId=\""
            lines += "if defined $PARENT_VAR if not exist \"$EPIC_PARENT\" set \"$PARENT_VAR=\""
            lines += "if defined $PARENT_VAR set $PARENT_VAR=\"$EPIC_PARENT\""
            val game = "%$PARENT_VAR% $run"
            lines += "if exist \"%~dp0$EPIC_ARGS\" goto client"
            lines += "set \"$CODE_VAR=\""
            lines += "if exist \"%~dp0$EPIC_CODE\" set /p $CODE_VAR=<\"%~dp0$EPIC_CODE\""
            lines += "if exist \"%~dp0$EPIC_CODE\" del \"%~dp0$EPIC_CODE\""
            lines += "if defined $CODE_VAR goto signed"
            lines += "$game %*"
            lines += "goto :eof"
            lines += ":signed"
            lines += "set \"$OWNERSHIP_VAR=\""
            lines += "if exist \"%~dp0$EPIC_OWNERSHIP\" set $OWNERSHIP_VAR=-epicovt=\"%~dp0$EPIC_OWNERSHIP\""
            lines += "set \"$CODE_VAR=\" & set \"$OWNERSHIP_VAR=\" & $game -AUTH_LOGIN=unused -AUTH_PASSWORD=%$CODE_VAR% -AUTH_TYPE=exchangecode %$OWNERSHIP_VAR% %*"
            lines += "goto :eof"
            lines += ":client"
            lines += "set \"$CLIENT_VAR=\""
            lines += "set /p $CLIENT_VAR=<\"%~dp0$EPIC_ARGS\""
            lines += "del \"%~dp0$EPIC_ARGS\""
            lines += "if exist \"%~dp0$EPIC_CODE\" del \"%~dp0$EPIC_CODE\""
            lines += "set \"$CLIENT_VAR=\" & %$PARENT_VAR% \"%~dp0$exe\" %$CLIENT_VAR% %*"
        } else if (sidecar.store == Store.ROCKSTAR) {
            lines += "if not exist \"C:\\Program Files\\Rockstar Games\\Launcher\\launch.json\" goto direct"
            lines += "\"C:\\Program Files\\Rockstar Games\\Launcher\\Launcher.exe\""
            lines += "exit /b %errorlevel%"
            lines += ":direct"
            lines += run
        } else if (sidecar.store == Store.UBISOFT) {
            lines += "if not exist \"%~dp0$UBISOFT_LAUNCH\" goto direct"
            lines += "if not exist \"$UBISOFT_SERVICE\" goto direct"
            lines += "\"$UBISOFT_SERVICE\" \"%~dp0$UBISOFT_LAUNCH\""
            lines += "goto :eof"
            lines += ":direct"
            lines += run
        } else if (sidecar.store == Store.EA) {
            lines += "if not exist \"%~dp0$EA_ENV\" goto run"
            lines += "for /f \"usebackq tokens=1,* delims==\" %%a in (\"%~dp0$EA_ENV\") do set \"%%a=%%b\""
            lines += "del \"%~dp0$EA_ENV\""
            lines += ":run"
            lines += "if exist \"$EA_ORIGIN\" start \"\" \"$EA_ORIGIN\""
            lines += "$run %*"
            lines += "taskkill /f /im Origin.exe >nul 2>&1"
        } else if (sidecar.store == Store.GOG) {
            lines += "$run %*"
        } else {
            lines += run
        }
        return lines.joinToString("\r\n") + "\r\n"
    }

    private const val BATCH_META = "%^&|<>()\""

    private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

    private fun needsBatchArg(store: Store, arg: String, fromStore: Boolean): Boolean = when (store) {
        Store.ROCKSTAR -> true
        Store.GOG -> arg.isEmpty() || arg.any { it in BATCH_META } || ' ' in arg && arg.endsWith('\\')
        Store.EPIC -> (fromStore || '"' !in arg) && (arg.any { it in BATCH_META } || ' ' in arg && arg.endsWith('\\'))
        else -> false
    }

    private fun batchArg(arg: String): String {
        val quoted = StringBuilder("\"")
        var slashes = 0
        for (c in arg.filter { it >= ' ' && it != '\u007f' }) {
            if (c == '\\') { slashes++; continue }
            quoted.append("\\".repeat(if (c == '"') slashes * 2 + 1 else slashes)).append(c)
            slashes = 0
        }
        quoted.append("\\".repeat(slashes * 2)).append('"')
        return quoted.toString().map { c -> when (c) {
            '%' -> "%%"
            in "^&|<>()\"" -> "^$c"
            else -> c.toString()
        } }.joinToString("")
    }

    fun quoteArg(arg: String): String {
        val clean = arg.filter { it >= ' ' && it != '\u007f' }
        return if (' ' in clean && !clean.contains('"')) "\"$clean\"" else clean
    }

    private const val CODE_VAR = "DD_X"
    private const val CLIENT_VAR = "DD_A"
    private const val PARENT_VAR = "DD_P"
    private const val OWNERSHIP_VAR = "DD_O"

    fun installedGame(context: Context, store: Store, id: String): Library.SteamGame? {
        val folder = StoreInstallRoot.gameFolders(context).firstOrNull { folder ->
            StoreGameSidecar.read(folder)?.let { it.store == store && it.id == id && it.isInstalled } == true
        } ?: return null
        val game = AddedGames.single(context, folder.path) ?: return null
        return Library.addedGame(context, game)
    }

    fun adopt(folder: File, sidecar: StoreGameSidecar): StoreGameSidecar {
        if (sidecar.store == Store.GOG) return com.droiddeck.launcher.stores.gog.GogBackend.adoptPlayTask(folder, sidecar)
        if (sidecar.store !in listOf(Store.UBISOFT, Store.ROCKSTAR) || !sidecar.isInstalled) return sidecar
        if (sidecar.store == Store.ROCKSTAR && java.nio.file.Files.isSymbolicLink(File(folder, LAUNCHER).toPath())) return sidecar.copy(launcher = null)
        val wrongExe = !sidecar.exeFile(folder).isFile || sidecar.exe.contains("installer", ignoreCase = true) || sidecar.exe.contains("autorun", ignoreCase = true)
        val metadataExe = if (sidecar.store == Store.ROCKSTAR) com.droiddeck.launcher.stores.rockstar.RockstarMetadata.find(folder)?.exe
            ?.takeIf { File(folder, it).isFile && File(folder, it).canonicalPath.startsWith(folder.canonicalPath + File.separator) } else null
        val exe = metadataExe ?: if (wrongExe) StoreExe.pick(folder, null, sidecar.title).ifEmpty { sidecar.exe } else sidecar.exe
        if (exe == sidecar.exe && sidecar.launcher == LAUNCHER &&
            runCatching { File(folder, LAUNCHER).readText() }.getOrNull() == launcherText(sidecar)) return sidecar
        return runCatching {
            StoreGameSidecar.withoutUpdates {
                val now = StoreGameSidecar.read(folder)
                if (now != null && now.toJson().toString() != sidecar.toJson().toString()) now
                else writeLauncher(folder, sidecar.copy(exe = exe)).also { it.write(folder) }
            }
        }.getOrDefault(sidecar)
    }

    private val SESSION_LAUNCHERS = setOf(Store.EA)

    fun runsPicked(folder: File, sidecar: StoreGameSidecar, exe: File): Boolean =
        sidecar.store in SESSION_LAUNCHERS && sidecar.launcher == LAUNCHER && exe.isFile &&
            runCatching { exe.canonicalPath.startsWith(folder.canonicalPath + File.separator) }.getOrDefault(false)

    fun launching(folder: File, sidecar: StoreGameSidecar, picked: File?): StoreGameSidecar {
        if (picked == null || !runsPicked(folder, sidecar, picked)) return sidecar
        val own = runCatching { sidecar.exeFile(folder).canonicalFile }.getOrNull()
        val chosen = runCatching { picked.canonicalFile }.getOrNull() ?: return sidecar
        if (own == chosen) return sidecar
        val relative = runCatching { chosen.relativeTo(folder.canonicalFile).invariantSeparatorsPath }.getOrNull() ?: return sidecar
        return sidecar.copy(exe = relative, args = emptyList(), workdir = null)
    }

    private val committing = Any()

    fun refreshLauncher(context: Context, folder: File, sidecar: StoreGameSidecar): Boolean {
        if (sidecar.store !in SESSION_LAUNCHERS) return true
        return synchronized(committing) {
            runCatching { refreshLauncher(folder, launching(folder, sidecar, AddedGames.pickedExe(context, folder))) }
                .onFailure { Log.w(TAG, "launcher not rewritten for ${sidecar.id}: ${it.javaClass.simpleName}") }
                .isSuccess
        }
    }

    fun refreshLauncher(folder: File, sidecar: StoreGameSidecar) {
        if (sidecar.launcher != LAUNCHER) return
        val file = File(folder, LAUNCHER)
        val text = launcherText(sidecar)
        if (runCatching { file.readText() }.getOrNull() != text) {
            writeLauncherAtomically(folder, file, text)
            Log.i(TAG, "launcher rewritten for ${sidecar.id}")
        }
    }

    internal fun writeLauncherAtomically(
        folder: File,
        file: File,
        text: String,
        write: (File, String) -> Unit = { target, content -> target.writeText(content) },
        replace: (File, File) -> Unit = { src, dst ->
            java.nio.file.Files.move(
                src.toPath(),
                dst.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        },
    ) {
        val tmp = java.nio.file.Files.createTempFile(folder.toPath(), "$LAUNCHER.", ".tmp").toFile()
        try {
            write(tmp, text)
            replace(tmp, file)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    fun prepare(context: Context, store: Store, id: String, onReady: () -> Unit) =
        prepare(context, store, id, null, onReady)

    fun prepare(context: Context, store: Store, id: String, folder: File?, onReady: () -> Unit) {
        if (store != Store.EPIC && store != Store.GOG) { onReady(); return }
        val app = context.applicationContext
        Thread({
            if (store == Store.EPIC) epicCode(app, id) else refreshInstalledLauncher(app, Store.GOG, id, folder)
            StoresState.post(onReady)
        }, "stores-launch-prep").start()
    }

    internal fun refreshInstalledLauncher(context: Context, store: Store, id: String, folder: File? = null) {
        try {
            val match = if (folder != null) {
                StoreGameSidecar.read(folder)?.takeIf { it.store == store && it.id == id }?.let { folder to it }
            } else {
                StoreInstallRoot.gameFolders(context).firstNotNullOfOrNull { candidate ->
                    StoreGameSidecar.read(candidate)?.takeIf { it.store == store && it.id == id }?.let { candidate to it }
                }
            } ?: return
            refreshLauncher(match.first, match.second)
        } catch (e: Exception) {
            Log.w(TAG, "${store.id} launcher refresh failed for $id", e)
        }
    }

    class CodeResult(val written: Boolean, val reason: String, val ownership: Boolean = false)

    fun epicCode(context: Context, id: String, argumentsWaitMs: Long = 15_000L, claim: () -> Boolean = { true }): CodeResult {
        val app = context.applicationContext
        val result = try {
            val folder = StoreInstallRoot.gameFolders(app).firstOrNull { f -> StoreGameSidecar.read(f)?.let { it.store == Store.EPIC && it.id == id } == true }
            val claimed by lazy(claim)
            val support = StoresState.backend(Store.EPIC) as? EpicLaunchSupport
            val installed = folder?.let { StoreGameSidecar.read(it) }
            val sidecar = installed?.let { known ->
                if (support == null || known.epic.offline || support.launchArgsKnown(known) || !claimed) known
                else manifestArguments(app, folder, known, support, argumentsWaitMs) ?: known
            }
            sidecar?.let { refreshSaved(folder, it) }
            val options = sidecar?.epic
            if (folder == null) CodeResult(false, "not-installed")
            else if (options != null && !options.wantsCode) {
                File(folder, EPIC_CODE).delete()
                File(folder, EPIC_OWNERSHIP).delete()
                CodeResult(false, if (options.offline) "offline" else "eos-off")
            } else {
                val file = File(folder, EPIC_CODE)
                val ownershipFile = File(folder, EPIC_OWNERSHIP)
                file.delete()
                ownershipFile.delete()
                val code = support?.exchangeCode(app)
                when {
                    support == null -> CodeResult(false, "no-backend")
                    code != null -> {
                        file.writeText(code)
                        val ownership = sidecar != null && claimed &&
                            runCatching { epicOwnership(app, folder, sidecar, support)?.let { publish(ownershipFile, it) } == true }.getOrDefault(false)
                        CodeResult(true, "ok", ownership)
                    }
                    StoreAccounts.signedInAs(app, Store.EPIC) == null -> CodeResult(false, "signed-out")
                    support.signInExpired(app) -> { StoresState.markSignInExpired(Store.EPIC); CodeResult(false, "sign-in-expired") }
                    else -> CodeResult(false, "exchange-failed")
                }
            }
        } catch (e: Exception) {
            CodeResult(false, "error-" + e.javaClass.simpleName)
        }
        Log.i(TAG, "epic launch id=$id code=${if (result.written) "yes" else "no"} ownership=${if (result.ownership) "yes" else "no"} reason=${result.reason}")
        return result
    }

    internal fun refreshSaved(folder: File, sidecar: StoreGameSidecar) = synchronized(committing) {
        refreshLauncher(folder, StoreGameSidecar.read(folder)?.takeIf { it.store == sidecar.store && it.id == sidecar.id } ?: sidecar)
    }

    private fun manifestArguments(context: Context, folder: File, sidecar: StoreGameSidecar, support: EpicLaunchSupport, waitMs: Long): StoreGameSidecar? {
        val read = FutureTask { support.launchArgs(context, folder, sidecar)?.also { refreshSaved(folder, it) } }
        Thread(read, "epic-launch-arguments").apply { isDaemon = true }.start()
        return runCatching { read.get(waitMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun publish(target: File, bytes: ByteArray): Boolean {
        val tmp = File.createTempFile(target.name + ".", ".tmp", target.parentFile)
        return try {
            tmp.writeBytes(bytes)
            tmp.renameTo(target)
        } finally {
            tmp.delete()
        }
    }

    private fun epicOwnership(context: Context, folder: File, sidecar: StoreGameSidecar, support: EpicLaunchSupport): ByteArray? {
        val namespace = sidecar.extra["namespace"].orEmpty()
        val item = sidecar.extra["catalogItemId"].orEmpty()
        if (namespace.isEmpty() || item.isEmpty()) return null
        val required = sidecar.extra[EPIC_OWNERSHIP_REQUIRED]?.toBooleanStrictOrNull()
            ?: support.requiresOwnershipToken(context, namespace, item)?.also { known ->
                StoreGameSidecar.update(folder) { current ->
                    current.takeIf { it.store == Store.EPIC && it.id == sidecar.id }
                        ?.let { it.copy(extra = it.extra + (EPIC_OWNERSHIP_REQUIRED to known.toString())) }
                }
            }
        return if (required == true) support.ownershipToken(context, namespace, item) else null
    }

    fun prepare(context: Context, game: Library.SteamGame, onReady: () -> Unit) {
        val store = Store.byId(game.source)
        val id = game.storeId
        if (store == null || id == null) { onReady(); return }
        prepare(context, store, id, game.gameFiles, onReady)
    }
}

interface EpicLaunchSupport {
    fun exchangeCode(context: Context): String?
    fun requiresOwnershipToken(context: Context, namespace: String, catalogItemId: String): Boolean?
    fun ownershipToken(context: Context, namespace: String, catalogItemId: String): ByteArray?
    fun launchArgsKnown(sidecar: StoreGameSidecar): Boolean
    fun launchArgs(context: Context, folder: File, sidecar: StoreGameSidecar): StoreGameSidecar?
    fun signInExpired(context: Context): Boolean
}
