package com.droiddeck.launcher.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.droiddeck.launcher.R
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.ArrayDeque

object WirelessAdbFix {
    private const val CERT_FILE = "wireless-adb-cert.pem"
    private const val KEY_FILE = "wireless-adb-key.pem"
    private const val HOST_FILE = "wireless-adb-host.txt"
    private const val CONNECTION_FILE = "wireless-adb-connection.txt"
    const val LOOPBACK = "127.0.0.1"
    private const val TCP_PORT = 5555
    private const val WIRELESS_START_MS = 2_000L
    private const val NETWORK_PROMPT_MS = 30_000L

    private data class SavedConnection(val host: String, val port: Int?)

    private const val PRIVILEGED_FILE = "agent-adb-privileged.txt"
    private const val PRIVILEGED_KEY = "agent-adb.pub"
    private const val PRIVILEGED_SCRIPT = "agent-adb-open.sh"
    private const val PRIVILEGED_WAIT_MS = 8_000L
    private const val PRIVILEGED_CHECK_MS = 30_000L
    @Volatile private var privilegedOpened = false
    @Volatile private var privilegedCheckedAt = 0L
    @Volatile private var privilegedTurnedOnAdb = false

    @Synchronized
    private fun loadOrCreateIdentity(context: Context) {
        val directory = context.noBackupFilesDir
        val cert = File(directory, CERT_FILE)
        val key = File(directory, KEY_FILE)
        if (cert.isFile && key.isFile) {
            KadbCert.set(cert.readBytes(), key.readBytes())
            return
        }

        val identity = KadbCert.get(notAfter = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(3650))
        KadbCert.set(identity.first, identity.second)
        writeAtomically(context, cert, identity.first)
        writeAtomically(context, key, identity.second)
    }

    @Synchronized
    private fun writeAtomically(context: Context, destination: File, contents: ByteArray) {
        val temporary = File(destination.parentFile, "${destination.name}.tmp")
        temporary.writeBytes(contents)
        check(temporary.renameTo(destination)) { context.getString(R.string.adbfix_save_failed) }
    }

    suspend fun pair(context: Context, host: String, port: Int, pairingCode: String) {
        loadOrCreateIdentity(context.applicationContext)
        Kadb.pair(host, port, pairingCode, "DroidDeck")
        writeAtomically(context, File(context.noBackupFilesDir, HOST_FILE), host.toByteArray())
        writeAtomically(context, File(context.noBackupFilesDir, CONNECTION_FILE), ByteArray(0))
    }

    /**
     * Quest has no pairing screen. adbd in TCP mode (`adb tcpip 5555`) asks "Allow debugging?" for an
     * unknown key, and Wireless debugging accepts a key allowed there, so this stands in for pairing.
     * Blocks until the prompt is answered or times out.
     */
    fun trustOnDevice(context: Context) {
        val app = context.applicationContext
        // Already trusted, as after a reboot: Wireless debugging takes the key, and port 5555 is closed by then.
        val live = if (savedConnection(app) != null) liveConnectAddress(app) else null
        if (live != null && acceptsKey(app, live.substringBeforeLast(':').trim('[', ']'), live.substringAfterLast(':').toInt())) return
        GlobalSettings.turnOnWirelessDebugging(app)
        loadOrCreateIdentity(app)
        Kadb.create(LOOPBACK, TCP_PORT, 2_000, 120_000).use { check(it.shell("true").exitCode == 0) }
        writeAtomically(app, File(app.noBackupFilesDir, HOST_FILE), LOOPBACK.toByteArray())
        writeAtomically(app, File(app.noBackupFilesDir, CONNECTION_FILE), ByteArray(0))
    }

    /**
     * This device lets DroidDeck run commands as root: the handheld's firmware service answers (AYN, some Retroid), or a
     * root helper is installed. The helper is not run here, since that can raise a root prompt. Blocks: call it off the
     * main thread.
     */
    fun privilegeAvailable(): Boolean =
        com.droiddeck.launcher.power.ServiceWriter.open() != null || com.droiddeck.launcher.power.PowerWriters.rootCouldWork()

    /**
     * Stands in for pairing where DroidDeck can run commands as root: its own adb key goes into adbd's trusted keys and
     * adbd listens on TCP 5555, where the agent's adb connects with that key. adbd cannot listen on loopback only, so
     * the port is reachable from the network until [closePrivileged]; a computer there still needs a key adbd trusts.
     * Root (not the firmware service) raises the root helper's prompt the first time. Blocks.
     */
    fun trustWithPrivilege(context: Context): Boolean {
        val app = context.applicationContext
        val writer = privilegedWriter() ?: return false
        loadOrCreateIdentity(app)
        if (!openPrivileged(app, writer)) return false
        writeAtomically(app, File(app.noBackupFilesDir, PRIVILEGED_FILE), ByteArray(0))
        return true
    }

    fun privilegedTrusted(context: Context): Boolean =
        File(context.applicationContext.noBackupFilesDir, PRIVILEGED_FILE).isFile && File(context.applicationContext.noBackupFilesDir, KEY_FILE).isFile

    /** Port 5555 takes the app's key, opened again when a restart or [closePrivileged] shut it. Blocks. */
    fun ensurePrivilegedOpen(context: Context): Boolean {
        val app = context.applicationContext
        if (!privilegedTrusted(app)) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (privilegedOpened && now - privilegedCheckedAt < PRIVILEGED_CHECK_MS) return true
        if (answers(LOOPBACK, TCP_PORT, 300) && acceptsKey(app, LOOPBACK, TCP_PORT)) {
            privilegedCheckedAt = now
            return true
        }
        val writer = privilegedWriter() ?: return false
        return openPrivileged(app, writer)
    }

    /** Shuts port 5555 again when this process opened it, and USB debugging when the open turned it on. Blocks. */
    fun closePrivileged(context: Context) {
        if (!privilegedOpened) return
        privilegedOpened = false
        val adbOff = if (privilegedTurnedOnAdb) "; settings put global adb_enabled 0" else ""
        privilegedTurnedOnAdb = false
        privilegedWriter()?.exec("setprop service.adb.tcp.port ''; setprop ctl.restart adbd$adbOff")
    }

    private fun privilegedWriter(): com.droiddeck.launcher.power.PowerWriter? =
        com.droiddeck.launcher.power.ServiceWriter.open() ?: com.droiddeck.launcher.power.RootWriter.open()

    private fun openPrivileged(app: Context, writer: com.droiddeck.launcher.power.PowerWriter): Boolean {
        val dir = app.noBackupFilesDir
        val key = File(dir, PRIVILEGED_KEY)
        writeAtomically(app, key, (AdbPublicKey.line(File(dir, KEY_FILE).readBytes(), "DroidDeck") + "\n").toByteArray())
        val script = File(dir, PRIVILEGED_SCRIPT)
        writeAtomically(app, script, openScript(key.path, TCP_PORT).toByteArray())
        val adbWasOff = runCatching {
            android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.ADB_ENABLED, 0) == 0
        }.getOrDefault(false)
        // The firmware service takes 240 characters per call, so the steps run from a file.
        writer.exec("sh ${script.path}")
        val deadline = android.os.SystemClock.elapsedRealtime() + PRIVILEGED_WAIT_MS
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (answers(LOOPBACK, TCP_PORT, 300) && acceptsKey(app, LOOPBACK, TCP_PORT)) {
                if (adbWasOff) privilegedTurnedOnAdb = true
                privilegedOpened = true
                privilegedCheckedAt = android.os.SystemClock.elapsedRealtime()
                return true
            }
            Thread.sleep(300)
        }
        return false
    }

    /** Trusts the key in [keyPath] (once) and restarts adbd on TCP [port]; [keys] may lack a final newline. */
    internal fun openScript(keyPath: String, port: Int, keys: String = "/data/misc/adb/adb_keys"): String = """
        k='$keys'
        line=${'$'}(cat '$keyPath')
        [ -f ${'$'}k ] || { touch ${'$'}k; chown system:shell ${'$'}k; chmod 640 ${'$'}k; }
        if ! grep -qF "${'$'}{line%% *}" ${'$'}k; then
          [ -s ${'$'}k ] && [ -n "${'$'}(tail -c 1 ${'$'}k)" ] && echo >> ${'$'}k
          echo "${'$'}line" >> ${'$'}k
        fi
        settings put global adb_enabled 1
        setprop service.adb.tcp.port $port
        setprop ctl.restart adbd
    """.trimIndent() + "\n"

    private fun savedConnection(context: Context): SavedConnection? {
        val directory = context.applicationContext.noBackupFilesDir
        if (!File(directory, CERT_FILE).isFile || !File(directory, KEY_FILE).isFile) return null
        val host = File(directory, HOST_FILE).takeIf(File::isFile)?.readText()?.trim()
            ?.takeIf(String::isNotEmpty) ?: return null
        val lines = File(directory, CONNECTION_FILE).takeIf(File::isFile)?.readLines()
        val port = lines?.takeIf { it.size == 2 && it[0] == host }
            ?.get(1)?.toIntOrNull()?.takeIf { it in 1..65535 }
        return SavedConnection(host, port)
    }

    fun savedConnectionAddress(context: Context): String? = savedConnection(context)?.let { saved ->
        val host = if (':' in saved.host) "[${saved.host}]" else saved.host
        "$host:${saved.port ?: ""}"
    }

    /**
     * The saved pairing's connect address, looked up again when it no longer answers: Wireless
     * debugging moves to another port whenever it restarts.
     */
    fun liveConnectAddress(context: Context): String? {
        val app = context.applicationContext
        val saved = savedConnection(app) ?: return null
        val turnedOn = GlobalSettings.turnOnWirelessDebugging(app)
        val host = if (':' in saved.host) "[${saved.host}]" else saved.host
        if (!turnedOn) saved.port?.takeIf { answers(saved.host, it) }?.let { return "$host:$it" }
        val loopback = runCatching { InetAddress.getByName(saved.host).isLoopbackAddress }.getOrDefault(false)
        // Turning it on can first ask "Allow wireless debugging on this network?", so keep looking while that is answered.
        val deadline = android.os.SystemClock.elapsedRealtime() + if (turnedOn) NETWORK_PROMPT_MS else 0L
        var port: Int?
        do {
            if (turnedOn) Thread.sleep(WIRELESS_START_MS)
            port = if (loopback) loopbackAdbPort(app) else findConnectPort(app, saved.host, accept = { answers(saved.host, it) })
        } while (port == null && android.os.SystemClock.elapsedRealtime() < deadline)
        port ?: return null
        saveConnection(app, saved.host, port)
        return "$host:$port"
    }

    /**
     * Wireless debugging's port on this device. Apps can read neither service.adb.tls.port nor the
     * socket table, and mDNS often advertises nothing, so the ephemeral range Linux gives adbd is
     * scanned on loopback (closed ports refuse at once) and the open ports are tried with our key.
     */
    private fun loopbackAdbPort(app: Context, exclude: Int? = null): Int? {
        val open = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val workers = 32
        val range = EPHEMERAL_PORTS
        (0 until workers).map { worker ->
            Thread {
                var port = range.first + worker
                while (port <= range.last) {
                    if (port != exclude && answers(LOOPBACK, port, 150)) open += port
                    port += workers
                }
            }.apply { start() }
        }.forEach { it.join() }
        return open.sorted().firstOrNull { port -> acceptsKey(app, LOOPBACK, port) }
    }

    private fun acceptsKey(app: Context, host: String, port: Int): Boolean {
        loadOrCreateIdentity(app)
        return runCatching { Kadb.create(host, port, 1_000, 3_000).use { it.shell("true").exitCode == 0 } }.getOrDefault(false)
    }

    private val EPHEMERAL_PORTS = 32768..60999

    private fun answers(host: String, port: Int, timeoutMs: Int = 500) = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), timeoutMs) }
    }.isSuccess

    private fun saveConnection(context: Context, host: String, port: Int) {
        writeAtomically(
            context,
            File(context.applicationContext.noBackupFilesDir, CONNECTION_FILE),
            "$host\n$port".toByteArray(),
        )
    }

    fun isLocalAddress(address: InetAddress): Boolean = runCatching {
        if (address.isLoopbackAddress) return true
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { network ->
            network.inetAddresses.toList().any { it.address.contentEquals(address.address) }
        }
    }.getOrDefault(address is Inet4Address)

    fun localConnectPort(context: Context): Int? =
        discoverConnectPort(context, LOOPBACK)

    private fun discoverConnectPort(context: Context, host: String, exclude: Int? = null): Int? =
        chooseConnectPort(host, exclude,
            property = ::tlsPortProperty,
            advertised = { acceptable -> findConnectPort(context, host, accept = acceptable) },
            answers = { port -> answers(host, port) },
            // Some local devices never advertise their connect port. Try only
            // loopback and require the app's existing paired key to authenticate.
            authenticatedLocal = { loopbackAdbPort(context.applicationContext, exclude) },
        )

    internal fun chooseConnectPort(
        host: String, exclude: Int?,
        property: () -> Int?, advertised: ((Int) -> Boolean) -> Int?,
        answers: (Int) -> Boolean, authenticatedLocal: () -> Int?,
    ): Int? {
        val local = host == LOOPBACK
        val acceptable: (Int) -> Boolean = { port -> port != exclude && (!local || answers(port)) }
        val propertyPort = if (local) property()?.takeIf(acceptable) else null
        return propertyPort ?: advertised(acceptable) ?: if (local) authenticatedLocal() else null
    }

    private fun tlsPortProperty(): Int? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "service.adb.tls.port") as? String
    }.getOrNull()?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }

    /** [accept] can pass over stale services that still advertise a port Wireless debugging left. */
    fun findConnectPort(context: Context, pairedHost: String, timeoutSeconds: Long = 12, accept: (Int) -> Boolean = { true }): Int? {
        val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
        val paired = runCatching { InetAddress.getByName(pairedHost) }.getOrNull() ?: return null
        val matches: (InetAddress) -> Boolean =
            if (paired.isLoopbackAddress) ::isLocalAddress else { address -> address.address.contentEquals(paired.address) }
        val resolvedPort = AtomicInteger(-1)
        val finished = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val queue = ArrayDeque<NsdServiceInfo>()
        val seen = mutableSetOf<String>()
        var resolving = false
        val lock = Any()

        lateinit var resolveNext: () -> Unit
        resolveNext = {
            val next = synchronized(lock) {
                if (finished.get() || resolving || queue.isEmpty()) null
                else queue.removeFirst().also { resolving = true }
            }
            if (next != null) {
                val listener = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        synchronized(lock) { resolving = false }
                        resolveNext()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val address = serviceInfo.host
                        if (address != null && matches(address) && accept(serviceInfo.port) && finished.compareAndSet(false, true)) {
                            resolvedPort.set(serviceInfo.port)
                            latch.countDown()
                        } else {
                            synchronized(lock) { resolving = false }
                            resolveNext()
                        }
                    }
                }
                runCatching { manager.resolveService(next, listener) }.onFailure {
                    synchronized(lock) { resolving = false }
                    resolveNext()
                }
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains("_adb-tls-connect._tcp") == true) {
                    synchronized(lock) {
                        if (seen.add(serviceInfo.serviceName)) queue.addLast(serviceInfo)
                    }
                    resolveNext()
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) { latch.countDown() }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { latch.countDown() }
        }

        try {
            manager.discoverServices("_adb-tls-connect._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            latch.await(timeoutSeconds, TimeUnit.SECONDS)
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { manager.stopServiceDiscovery(discoveryListener) }
        }
        return resolvedPort.get().takeIf { it in 1..65535 }
    }

    fun setChildProcessLimit(context: Context, host: String, port: Int, enabled: Boolean) {
        loadOrCreateIdentity(context.applicationContext)
        Kadb.create(host, port).use { adb ->
            PhantomProcessLimit.shellCommands(enabled).forEach { command ->
                val change = adb.shell(command)
                check(change.exitCode == 0) { change.allOutput.ifBlank { context.getString(R.string.adbfix_command_failed, change.exitCode) } }
            }
            val result = adb.shell(PhantomProcessLimit.verifyCommand())
            check(result.exitCode == 0 && PhantomProcessLimit.verified(result.output, enabled)) {
                context.getString(R.string.adbfix_not_confirmed, result.allOutput.trim())
            }
        }
        if (PhantomProcessLimit.usesDeviceConfig()) PhantomProcessLimit.rememberAndroid12(context, !enabled)
        saveConnection(context, host, port)
    }

    fun setUsingSavedPairing(context: Context, enabled: Boolean) {
        withSavedPairing(context) { appContext, host, port -> setChildProcessLimit(appContext, host, port, enabled) }
    }

    fun hasSavedPairing(context: Context): Boolean = savedConnection(context.applicationContext) != null

    fun savedPairingIsLocal(context: Context): Boolean = savedConnection(context.applicationContext)?.host
        ?.let { host ->
            // Unlike isLocalAddress, an address that cannot be matched to this device's own counts as remote.
            runCatching {
                val address = InetAddress.getByName(host)
                address.isLoopbackAddress || NetworkInterface.getNetworkInterfaces().toList().any { network ->
                    network.inetAddresses.toList().any { it.address.contentEquals(address.address) }
                }
            }.getOrDefault(false)
        } == true

    fun clearCachedApps(context: Context) {
        shell(context, "am kill-all")
    }

    fun shell(context: Context, command: String): String {
        var output = ""
        withSavedPairing(context) { appContext, host, port ->
            loadOrCreateIdentity(appContext)
            Kadb.create(host, port).use { adb ->
                val result = adb.shell(command)
                check(result.exitCode == 0) { result.allOutput.ifBlank { appContext.getString(R.string.adbfix_command_failed, result.exitCode) } }
                output = result.output
            }
            saveConnection(appContext, host, port)
        }
        return output
    }

    private fun withSavedPairing(context: Context, action: (Context, String, Int) -> Unit) {
        val appContext = context.applicationContext
        val saved = savedConnection(appContext)
            ?: error(appContext.getString(R.string.adbfix_no_pairing))
        val cachedPort = saved.port
        if (cachedPort != null) {
            val cachedResult = runCatching { action(appContext, saved.host, cachedPort) }
            if (cachedResult.isSuccess) return
            val discoveredPort = discoverConnectPort(appContext, saved.host, exclude = cachedPort)
            if (discoveredPort != null && discoveredPort != cachedPort) {
                action(appContext, saved.host, discoveredPort)
            } else {
                cachedResult.getOrThrow()
            }
        } else {
            val discoveredPort = discoverConnectPort(appContext, saved.host)
                ?: error(appContext.getString(R.string.adbfix_enter_address))
            action(appContext, saved.host, discoveredPort)
        }
    }
}
