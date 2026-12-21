package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.HostProcess
import com.droiddeck.launcher.session.OrphanReaper
import com.droiddeck.launcher.session.SessionFiles
import com.droiddeck.launcher.session.SessionPaths
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object GuestCommand {
    fun run(context: Context, argv: List<String>, fakeRoot: Boolean = false, logName: String? = null,
            linkDir: File? = null, extraBinds: List<String>? = null, fastPath: Boolean = false, cancelled: AtomicBoolean? = null,
            redact: Regex? = null, onLine: (String) -> Unit): Int {
        return withLog(LinuxRuntime.logDir(context), logName, argv, onLine, redact) { emit ->
            runLogged(context, argv, fakeRoot, linkDir, extraBinds, fastPath, cancelled, emit)
        }
    }

    internal fun withLog(directory: File, logName: String?, argv: List<String>, onLine: (String) -> Unit,
                         redact: Regex? = null, execute: ((String) -> Unit) -> Int): Int {
        val log = logName?.let {
            try {
                File(File(directory, SessionPaths.TOOLS_DIR).apply { mkdirs() }, "$it.log").printWriter()
            } catch (e: Exception) { null }
        }
        log?.println("== ${java.util.Date()} ${redacted(argv.joinToString(" "), redact)}")
        try {
            return execute { line -> log?.println(redacted(line, redact)); log?.flush(); onLine(line) }
        } finally {
            log?.close()
        }
    }

    internal fun redacted(text: String, redact: Regex?): String = redact?.replace(text, "<redacted>") ?: text

    private fun runLogged(context: Context, argv: List<String>, fakeRoot: Boolean, linkDir: File?, extraBinds: List<String>?,
                          fastPath: Boolean, cancelled: AtomicBoolean?, onLine: (String) -> Unit): Int {
        val root = LinuxRuntime.rootDir(context)
        LinuxRuntime.writeAccounts(context)
        SessionFiles.stage(context, root)
        LinuxNetworkLinkComponent(context, root).publish()
        val runtimeDir = File(context.filesDir, ".flatpak-rt").apply { mkdirs() }
        val binds = LinuxRuntime.binds(context, null, runtimeDir, LinuxRuntime.sharedStorage(context), extraBinds)
        val native = NativeGuest.forSession(context)
        val fastPathKey = if (!native && fastPath && !fakeRoot && linkDir == null && ProotFastPath.enabled(context)) ProotFastPath.key(root, binds) else null
        val guest = mutableListOf(
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "LANG=C.UTF-8",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games", "XDG_RUNTIME_DIR=${LinuxRuntime.GUEST_RUNTIME_DIR}",
            "XDG_DATA_HOME=/root/.local/share", "FLATPAK_BWRAP=${FlatpakManager.BWRAP}",
            "DROIDDECK_BWRAP_SOCKET=${BwrapSpawner.socket(context)}",
            "XDG_DATA_DIRS=/root/.local/share/flatpak/exports/share:/usr/local/share:/usr/share",
        )
        DownloadSource.proxyHostPort(context).takeIf { it.isNotEmpty() }?.let { hostPort ->
            guest += listOf(
                "http_proxy=http://$hostPort", "https_proxy=http://$hostPort",
                "HTTP_PROXY=http://$hostPort", "HTTPS_PROXY=http://$hostPort",
                "no_proxy=localhost,127.0.0.1,::1", "NO_PROXY=localhost,127.0.0.1,::1",
            )
        }
        fastPathKey?.let { guest += ProotFastPath.guestEnv(root, binds, it) }
        guest += argv
        val builder = if (native) {
            NativeGuest.processBuilder(context, root, binds, guest).redirectErrorStream(true)
        } else {
            val cmd = LinuxRuntime.prootPrefix(context, root, "/root", fakeRoot)
            if (linkDir != null) cmd.add("--link2symlink")
            binds.forEach { cmd.add("-b"); cmd.add(it) }
            cmd += guest
            ProcessBuilder(cmd).directory(root).redirectErrorStream(true).also { b ->
                b.environment().apply {
                    put("PROOT_LOADER", LinuxRuntime.prootLoader(context).path)
                    put("PROOT_TMP_DIR", LinuxRuntime.prootTempDir(context).path)
                    if (linkDir != null) put("PROOT_L2S_DIR", linkDir.path)
                    fastPathKey?.let { ProotFastPath.hostEnv(it).let { (k, v) -> put(k, v) } }
                    LinuxRuntime.prootLibraryPath(context).takeIf { it.isNotEmpty() }?.let { put("LD_LIBRARY_PATH", it) }
                }
            }
        }
        return runProcess(builder, cancelled, onLine)
    }

    internal fun runProcess(builder: ProcessBuilder, cancelled: AtomicBoolean?, onLine: (String) -> Unit): Int {
        if (cancelled?.get() == true) return 130
        val process = builder.start()
        val pid = HostProcess.pidOf(process)
        OrphanReaper.keep(pid)
        val watcher = cancelled?.let { flag ->
            Thread({
                try {
                    while (process.isAlive && !flag.get()) Thread.sleep(200)
                    if (flag.get()) {
                        if (pid > 0) {
                            runCatching { android.system.Os.kill(pid, android.system.OsConstants.SIGQUIT) }
                        } else {
                            process.destroy()
                        }
                        if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
                    }
                } catch (_: InterruptedException) {
                }
            }, "guest-cancel").apply { isDaemon = true; start() }
        }
        try {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLine) }
            return process.waitFor()
        } finally {
            watcher?.interrupt()
            OrphanReaper.release(pid)
        }
    }
}
