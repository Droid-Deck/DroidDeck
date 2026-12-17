package com.droiddeck.launcher.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.droiddeck.launcher.R
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import java.io.File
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

    internal data class SavedConnection(val host: String, val port: Int?)

    internal class LegacySyncRecoveryException(message: String) : IllegalStateException(message)

    class Operation {
        private var active = true

        private var commandRunning = false
        private var afterCommand: (() -> Unit)? = null

        fun cancel(onIdle: () -> Unit = {}) {
            synchronized(this) {
                active = false
                if (commandRunning) {
                    afterCommand = onIdle
                    return
                }
            }
            onIdle()
        }

        // Admit one command atomically with cancellation, without holding the UI thread on ADB I/O.
        internal fun command(action: () -> ShellResult): ShellResult {
            synchronized(this) {
                check(active) { "Wireless ADB operation cancelled" }
                check(!commandRunning)
                commandRunning = true
            }
            try {
                return action()
            } finally {
                val notify = synchronized(this) {
                    commandRunning = false
                    afterCommand.also { afterCommand = null }
                }
                notify?.invoke()
            }
        }

        @Synchronized fun isCurrent(): Boolean = active
        @Synchronized fun commit(action: () -> Unit) {
            check(active) { "Wireless ADB operation cancelled" }
            action()
        }
    }

    internal data class ShellResult(val exitCode: Int, val output: String, val allOutput: String = output)

    internal data class LimitReadResult(
        val global: String?,
        val override: String?,
        val maxPhantom: String?,
        val globalReadable: Boolean,
        val overrideReadable: Boolean,
        val deviceConfigReadable: Boolean,
        val diagnostics: String,
    )

    internal data class LimitChangeResult(
        val readings: LimitReadResult,
        val confirmed: Boolean,
        val diagnostics: String,
        val legacySyncRecovered: Boolean = false,
        val legacySyncFailure: Boolean = false,
    )

    private fun runShell(shell: (String) -> ShellResult, command: String): ShellResult = try {
        shell(command)
    } catch (failure: Exception) {
        ShellResult(-1, "", failure.message ?: failure.javaClass.simpleName)
    }

    private fun commandDiagnostic(command: String, result: ShellResult): String =
        "$command: ${result.allOutput.trim().ifBlank { "exit ${result.exitCode}" }}"

    internal fun readLimit(shell: (String) -> ShellResult): LimitReadResult {
        val global = shell(PhantomProcessLimit.GLOBAL_QUERY)
        val override = shell(PhantomProcessLimit.OVERRIDE_QUERY)
        val deviceConfig = shell(PhantomProcessLimit.DEVICE_CONFIG_QUERY)
        val globalReadable = global.exitCode == 0 && global.output.isNotBlank()
        val deviceConfigReadable = deviceConfig.exitCode == 0 && deviceConfig.output.isNotBlank()
        return LimitReadResult(
            global.output.takeIf { globalReadable },
            override.output.takeIf { override.exitCode == 0 },
            deviceConfig.output.takeIf { deviceConfigReadable },
            globalReadable,
            override.exitCode == 0,
            deviceConfigReadable,
            listOf(
                PhantomProcessLimit.GLOBAL_QUERY to global,
                PhantomProcessLimit.OVERRIDE_QUERY to override,
                PhantomProcessLimit.DEVICE_CONFIG_QUERY to deviceConfig,
            ).joinToString("\n") { (command, result) -> commandDiagnostic(command, result) },
        )
    }

    internal fun changeLimit(
        enabled: Boolean,
        sdk: Int,
        legacySyncPending: Boolean = false,
        recoverLegacySync: Boolean = false,
        operation: Operation = Operation(),
        shell: (String) -> ShellResult,
    ): LimitChangeResult {
        check(!enabled || !legacySyncPending || recoverLegacySync) { "Legacy DeviceConfig sync recovery requires confirmation" }
        val guardedShell: (String) -> ShellResult = { command ->
            operation.command { shell(command) }
        }
        val changes = PhantomProcessLimit.shellCommands(enabled, sdk).map { it to runShell(guardedShell, it) }
        val readings = readLimit { runShell(guardedShell, it) }
        val diagnostics = buildList {
            changes.filter { (_, result) -> result.exitCode != 0 }.forEach { (command, result) ->
                add(commandDiagnostic(command, result))
            }
            add(readings.diagnostics)
        }.joinToString("\n")
        val normal = LimitChangeResult(
            readings,
            PhantomProcessLimit.verificationMatches(
                readings.global,
                readings.maxPhantom,
                readings.globalReadable,
                readings.deviceConfigReadable,
                enabled,
                sdk,
                readings.override,
                readings.overrideReadable,
            ),
            diagnostics,
        )
        if (!enabled || !legacySyncPending || !normal.confirmed) return normal
        val recovery = LegacyDeviceConfigSync.recover(guardedShell)
        val confirmed = recovery.confirmed && operation.isCurrent()
        return normal.copy(
            confirmed = confirmed,
            diagnostics = "$diagnostics\n${recovery.diagnostics}",
            legacySyncRecovered = confirmed,
            legacySyncFailure = !confirmed,
        )
    }

    private fun rememberVerification(context: Context, readings: LimitReadResult) {
        PhantomProcessLimit.rememberVerification(
            context,
            readings.global,
            readings.maxPhantom,
            readings.globalReadable,
            readings.deviceConfigReadable,
            readings.override,
            readings.overrideReadable,
        )
    }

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

    fun isLocalAddress(address: InetAddress): Boolean = isLocalAddress(address) {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }
    }

    internal fun isLocalAddress(address: InetAddress, localAddresses: () -> List<InetAddress>): Boolean {
        if (address.isLoopbackAddress) return true
        return runCatching {
            localAddresses().any { it.address.contentEquals(address.address) }
        }.getOrDefault(false)
    }

    internal fun <T> usingLocalHost(
        host: String,
        errorMessage: () -> String,
        resolve: (String) -> InetAddress = { InetAddress.getByName(it) },
        localAddress: (InetAddress) -> Boolean = ::isLocalAddress,
        action: (String) -> T,
    ): T {
        val address = runCatching { resolve(host).takeIf(localAddress) }.getOrNull()
        requireNotNull(address) { errorMessage() }
        return action(address.hostAddress)
    }

    fun localConnectPort(context: Context): Int? =
        discoverConnectPort(context, LOOPBACK)

    private fun discoverConnectPort(context: Context, host: String, exclude: Int? = null, automatic: Boolean = false): Int? =
        chooseConnectPort(host, exclude,
            property = ::tlsPortProperty,
            advertised = { acceptable -> findConnectPort(context, host, timeoutSeconds = if (automatic) 2 else 12, accept = acceptable) },
            answers = { port -> answers(host, port) },
            // Some local devices never advertise their connect port. Try only
            // loopback and require the app's existing paired key to authenticate.
            authenticatedLocal = { if (automatic) null else loopbackAdbPort(context.applicationContext, exclude) },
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

    @Synchronized
    fun setChildProcessLimit(
        context: Context, host: String, port: Int, enabled: Boolean,
        recoverLegacySync: Boolean = false, operation: Operation = Operation(),
    ) {
        check(operation.isCurrent()) { "Wireless ADB operation cancelled" }
        PhantomProcessLimit.clearVerification()
        val legacySyncPending = requireLegacySyncConsent(context, enabled, recoverLegacySync)
        usingLocalHost(host, { context.getString(R.string.adbfix_local_only) }) { localHost ->
            loadOrCreateIdentity(context.applicationContext)
            val result = Kadb.create(localHost, port, connectTimeout = 2_000, socketTimeout = 5_000).use { adb ->
                val result = changeLimit(enabled, Build.VERSION.SDK_INT, legacySyncPending, recoverLegacySync, operation) { command ->
                    val response = adb.shell(command)
                    ShellResult(response.exitCode, response.output, response.allOutput)
                }
                if (!result.confirmed) {
                    val message = context.getString(
                        if (result.legacySyncFailure) R.string.adbfix_legacy_sync_not_confirmed else R.string.adbfix_not_confirmed,
                        result.diagnostics,
                    )
                    if (result.legacySyncFailure) throw LegacySyncRecoveryException(message)
                    throw IllegalStateException(message)
                }
                result
            }
            operation.commit {
                saveConnection(context, host, port)
                if (result.legacySyncRecovered) LegacyDeviceConfigSync.clear(context)
                rememberVerification(context, result.readings)
            }
        }
    }

    @Synchronized
    fun setUsingSavedPairing(context: Context, enabled: Boolean, recoverLegacySync: Boolean = false) {
        PhantomProcessLimit.clearVerification()
        requireLegacySyncConsent(context, enabled, recoverLegacySync)
        usingSavedConnection(context) { host, port -> setChildProcessLimit(context, host, port, enabled, recoverLegacySync) }
    }

    private fun requireLegacySyncConsent(context: Context, enabled: Boolean, recoverLegacySync: Boolean): Boolean {
        val pending = LegacyDeviceConfigSync.pending(context)
        check(!enabled || !pending || recoverLegacySync) { context.getString(R.string.adbfix_legacy_sync_confirmation_required) }
        return pending
    }

    @Synchronized
    fun refreshUsingSavedPairing(context: Context): Boolean {
        if (!GlobalSettings.wirelessDebuggingOn(context)) return false
        PhantomProcessLimit.clearVerification()
        return runCatching {
            val readings = usingSavedConnection(context, automatic = true) { host, port ->
                usingLocalHost(host, { context.getString(R.string.adbfix_local_only) }) { localHost ->
                    loadOrCreateIdentity(context.applicationContext)
                    // Kadb makes up to five connection attempts. Avoid repeating them for each query.
                    val result = Kadb.create(localHost, port, connectTimeout = 1_000, socketTimeout = 1_000).use { adb ->
                        readLimit { command ->
                            val response = adb.shell(command)
                            ShellResult(response.exitCode, response.output, response.allOutput)
                        }
                    }
                    check(result.globalReadable || result.overrideReadable || result.deviceConfigReadable) { result.diagnostics }
                    saveConnection(context, host, port)
                    result
                }
            }
            rememberVerification(context, readings)
            val confirmed = PhantomProcessLimit.read(context) in setOf(
                PhantomProcessStatus.DISABLED,
                PhantomProcessStatus.ENABLED,
                PhantomProcessStatus.NOT_APPLICABLE,
            )
            if (!confirmed) PhantomProcessLimit.clearVerification()
            confirmed
        }.getOrElse {
            PhantomProcessLimit.clearVerification()
            false
        }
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

    @Synchronized
    fun shell(context: Context, command: String): String {
        val appContext = context.applicationContext
        return usingSavedConnection(appContext) { host, port ->
            usingLocalHost(host, { appContext.getString(R.string.adbfix_local_only) }) { localHost ->
                loadOrCreateIdentity(appContext)
                val output = Kadb.create(localHost, port).use { adb ->
                    val result = adb.shell(command)
                    check(result.exitCode == 0) { result.allOutput.ifBlank { appContext.getString(R.string.adbfix_command_failed, result.exitCode) } }
                    result.output
                }
                saveConnection(appContext, host, port)
                output
            }
        }
    }

    private fun <T> usingSavedConnection(
        context: Context,
        automatic: Boolean = false,
        action: (String, Int) -> T,
    ): T {
        val appContext = context.applicationContext
        val saved = savedConnection(appContext)
            ?: error(appContext.getString(R.string.adbfix_no_pairing))
        return usingLocalHost(saved.host, { appContext.getString(R.string.adbfix_local_only) }) {
            connectUsingSavedAddress(appContext, saved, discoverPort = { app, host, exclude ->
                discoverConnectPort(app, host, exclude, automatic)
            }, action = action)
        }
    }

    internal fun <T> connectUsingSavedAddress(
        context: Context,
        saved: SavedConnection,
        discoverPort: (Context, String, Int?) -> Int?,
        action: (String, Int) -> T,
    ): T {
        val cachedPort = saved.port
        if (cachedPort != null) {
            val cachedResult = runCatching {
                action(saved.host, cachedPort)
            }
            if (cachedResult.isSuccess) return cachedResult.getOrThrow()
            cachedResult.exceptionOrNull()?.let { if (it is LegacySyncRecoveryException) throw it }
            val discoveredPort = discoverPort(context, saved.host, cachedPort)
            return if (discoveredPort != null && discoveredPort != cachedPort) {
                action(saved.host, discoveredPort)
            } else {
                cachedResult.getOrThrow()
            }
        } else {
            val discoveredPort = discoverPort(context, saved.host, null)
                ?: error(context.getString(R.string.adbfix_enter_address))
            return action(saved.host, discoveredPort)
        }
    }
}
