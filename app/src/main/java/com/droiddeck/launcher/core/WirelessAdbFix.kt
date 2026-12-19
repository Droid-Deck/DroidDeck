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
    fun liveConnectAddress(context: Context): String? = liveConnect(context)?.address

    private data class LiveConnect(val address: String, val restarted: Boolean)

    private fun liveConnect(context: Context): LiveConnect? {
        val app = context.applicationContext
        val saved = savedConnection(app) ?: return null
        val turnedOn = GlobalSettings.turnOnWirelessDebugging(app)
        val host = if (':' in saved.host) "[${saved.host}]" else saved.host
        val savedPort = saved.port
        val serviceOn = turnedOn || GlobalSettings.wirelessDebuggingOn(app)
        if (!turnedOn && savedPort != null && answers(saved.host, savedPort)) return LiveConnect("$host:$savedPort", false)
        val loopback = runCatching { InetAddress.getByName(saved.host).isLoopbackAddress }.getOrDefault(false)
        // Turning it on can first ask "Allow wireless debugging on this network?", so keep looking while that is answered.
        val deadline = android.os.SystemClock.elapsedRealtime() + if (serviceOn) NETWORK_PROMPT_MS else 0L
        var port: Int?
        do {
            if (serviceOn) Thread.sleep(WIRELESS_START_MS)
            port = if (loopback) loopbackAdbPort(app) else findConnectPort(app, saved.host, accept = { answers(saved.host, it) })
        } while (port == null && android.os.SystemClock.elapsedRealtime() < deadline)
        port ?: return null
        saveConnection(app, saved.host, port)
        return LiveConnect("$host:$port", turnedOn || serviceOn)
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

    internal fun shouldRetryLivePort(cachedPort: Int, livePort: Int, restarted: Boolean, refused: Boolean): Boolean =
        livePort != cachedPort || restarted || refused

    private fun Throwable.isRefused(): Boolean =
        generateSequence(this) { it.cause }.any { it is java.net.ConnectException }

    private fun withSavedPairing(context: Context, action: (Context, String, Int) -> Unit) {
        val appContext = context.applicationContext
        val saved = savedConnection(appContext)
            ?: error(appContext.getString(R.string.adbfix_no_pairing))
        val cachedPort = saved.port
        if (cachedPort != null) {
            val cachedResult = runCatching { action(appContext, saved.host, cachedPort) }
            if (cachedResult.isSuccess) return
            val discoveredPort = discoverConnectPort(appContext, saved.host, exclude = cachedPort)
            if (discoveredPort != null) {
                action(appContext, saved.host, discoveredPort)
            } else {
                val live = liveConnect(appContext)
                val livePort = live?.address?.substringAfterLast(':')?.toIntOrNull()
                if (livePort != null && shouldRetryLivePort(cachedPort, livePort, live.restarted, cachedResult.exceptionOrNull()?.isRefused() == true)) {
                    action(appContext, saved.host, livePort)
                } else {
                    cachedResult.getOrThrow()
                }
            }
        } else {
            val discoveredPort = discoverConnectPort(appContext, saved.host)
                ?: error(appContext.getString(R.string.adbfix_enter_address))
            action(appContext, saved.host, discoveredPort)
        }
    }
}
