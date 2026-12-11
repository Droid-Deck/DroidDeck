package com.droiddeck.launcher.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.droiddeck.launcher.core.SessionPart
import com.droiddeck.launcher.core.WifiDiscovery
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import org.json.JSONArray
import org.json.JSONObject

class LinuxNetworkLinkComponent(
    context: Context,
    private val rootDir: File,
) : SessionPart() {
    private val appContext = context.applicationContext
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var currentNetwork: Network? = null
    private var currentProperties: LinkProperties? = null
    private var currentCapabilities: NetworkCapabilities? = null
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var scanThread: HandlerThread? = null
    @Volatile private var stopped = false
    @Volatile private var scanHandler: Handler? = null
    private var wifiReceiver: BroadcastReceiver? = null
    private var scanRequestStamp = 0L
    private var lastScanRequest = -SCAN_INTERVAL_MS
    @Volatile private var lastNamesAllowed = false
    private val scanRequests = object : Runnable {
        override fun run() {
            if (stopped) return
            if (canReadWifiNames() != lastNamesAllowed) {
                synchronized(networkWriteLock) { writeNetworkState(currentProperties, currentCapabilities) }
                requestWifiScan()
            }
            val stamp = File(rootDir, "etc/droiddeck-wifi-scan-request").lastModified()
            if (stamp != 0L && stamp != scanRequestStamp) {
                scanRequestStamp = stamp
                requestWifiScan()
            }
            scanHandler?.postDelayed(this, 1000)
        }
    }

    fun publish() = synchronized(networkWriteLock) {
        if (stopped) return@synchronized
        currentNetwork = connectivity.activeNetwork
        currentProperties = currentNetwork?.let(connectivity::getLinkProperties)
        currentCapabilities = currentNetwork?.let(connectivity::getNetworkCapabilities)
        write(currentProperties, currentCapabilities)
    }

    @Synchronized
    override fun start() {
        if (stopped || scanThread != null) return
        val worker = HandlerThread("droiddeck-network").apply { start() }
        val handler = Handler(worker.looper)
        scanThread = worker
        scanHandler = handler
        val registered = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = synchronized(networkWriteLock) {
                currentNetwork = network
                currentProperties = null
                currentCapabilities = null
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = synchronized(networkWriteLock) {
                if (network == currentNetwork) {
                    currentCapabilities = capabilities
                    if (currentProperties != null) write(currentProperties, capabilities)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = synchronized(networkWriteLock) {
                if (network == currentNetwork) {
                    currentProperties = properties
                    write(properties, currentCapabilities)
                }
            }

            override fun onLost(network: Network) = synchronized(networkWriteLock) {
                if (network == currentNetwork) {
                    currentNetwork = null
                    currentProperties = null
                    currentCapabilities = null
                    write(null, null)
                }
            }
        }
        callback = registered
        connectivity.registerDefaultNetworkCallback(registered, handler)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                synchronized(networkWriteLock) { writeNetworkState(currentProperties, currentCapabilities) }
            }
        }
        val wifiFilter = IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiManager.RSSI_CHANGED_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(receiver, wifiFilter, null, handler, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(receiver, wifiFilter, null, handler)
        }
        wifiReceiver = receiver
        handler.post {
            scanRequestStamp = File(rootDir, "etc/droiddeck-wifi-scan-request").lastModified()
            requestWifiScan()
            handler.post(scanRequests)
        }
    }

    @Synchronized
    override fun stop() {
        synchronized(networkWriteLock) { stopped = true }
        scanHandler?.removeCallbacksAndMessages(null)
        scanHandler = null
        scanThread?.quit()
        scanThread = null
        wifiReceiver?.let { receiver ->
            try {
                appContext.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Wi-Fi receiver was already gone", e)
            }
        }
        wifiReceiver = null
        val registered = callback.also { callback = null } ?: return
        try {
            connectivity.unregisterNetworkCallback(registered)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Network callback was already gone", e)
        }
    }

    private fun canReadWifiNames(): Boolean = WifiDiscovery.available(appContext)

    @Suppress("DEPRECATION")
    private fun requestWifiScan() {
        if (stopped) return
        val now = SystemClock.elapsedRealtime()
        if (!canReadWifiNames() || wifiManager?.isWifiEnabled != true || now - lastScanRequest < SCAN_INTERVAL_MS) return
        lastScanRequest = now
        try {
            Log.i(TAG, "Wi-Fi scan requested: accepted=${wifiManager.startScan()}")
        } catch (e: SecurityException) {
            Log.w(TAG, "Wi-Fi scan permission unavailable")
        }
        synchronized(networkWriteLock) { writeNetworkState(currentProperties, currentCapabilities) }
    }

    private fun write(properties: LinkProperties?, capabilities: NetworkCapabilities?) {
        synchronized(networkWriteLock) {
            if (stopped) return
            val file = File(rootDir, LINK_FILE)
            try {
                file.parentFile?.mkdirs()
                replace(file, describe(properties, capabilities))
            } catch (e: IOException) {
                Log.w(TAG, "Could not publish the network link", e)
            }
            writeNetworkState(properties, capabilities)
            if (!stopped) writeResolver(properties)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeNetworkState(properties: LinkProperties?, capabilities: NetworkCapabilities?) {
        if (stopped) return
        val namesAllowed = canReadWifiNames()
        lastNamesAllowed = namesAllowed
        val scans = if (namesAllowed && wifiManager?.isWifiEnabled == true) {
            try { wifiManager.scanResults.orEmpty() } catch (e: SecurityException) { emptyList() }
        } else emptyList()
        val transport = when {
            capabilities == null -> "none"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
        val state = JSONObject().apply {
            put("transport", transport)
            put("interface", properties?.interfaceName ?: "android")
            put("mtu", properties?.mtu?.takeIf { it > 0 } ?: DEFAULT_MTU)
            put("connected", properties != null && capabilities != null)
            put("validated", capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            put("captivePortal", capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true)
            put("metered", capabilities?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) })
            put("wifiEnabled", wifiManager?.isWifiEnabled == true)
            put("scanAllowed", namesAllowed)
            put("lastScan", scans.maxOfOrNull { it.timestamp / 1000 } ?: -1L)
            put("accessPoints", JSONArray().apply {
                scans.filter { it.SSID.isNotEmpty() }.forEach {
                    put(JSONObject().apply {
                        put("ssid", it.SSID)
                        put("bssid", it.BSSID)
                        put("strength", WifiManager.calculateSignalLevel(it.level, 101))
                        put("frequency", it.frequency)
                        put("capabilities", it.capabilities)
                        put("lastSeen", it.timestamp / 1_000_000)
                    })
                }
            })
            put("addresses", JSONArray().apply {
                properties?.linkAddresses.orEmpty().forEach {
                    put(JSONObject().put("address", it.address.hostAddress?.substringBefore('%')).put("prefix", it.prefixLength))
                }
            })
            put("gateways", JSONArray().apply {
                gateways(properties, capabilities).forEach { put(it.hostAddress?.substringBefore('%')) }
            })
            put("dns", JSONArray().apply {
                properties?.dnsServers.orEmpty().filter { !it.isLinkLocalAddress }.forEach {
                    put(it.hostAddress?.substringBefore('%'))
                }
            })
            if (transport == "wifi") {
                val connectionInfo = try { wifiManager?.connectionInfo } catch (e: SecurityException) { null }
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    (capabilities?.transportInfo as? WifiInfo) ?: connectionInfo
                } else {
                    connectionInfo
                }
                if (info != null) {
                    if (namesAllowed) {
                        val namedInfo = connectionInfo ?: info
                        namedInfo.ssid?.takeUnless { it == WifiManager.UNKNOWN_SSID || it.isEmpty() }
                            ?.removeSurrounding("\"")?.let { put("ssid", it) }
                        namedInfo.bssid?.takeUnless { it == "02:00:00:00:00:00" }?.let { put("bssid", it) }
                    }
                    put("strength", WifiManager.calculateSignalLevel(info.rssi, 101))
                    put("frequency", info.frequency.coerceAtLeast(0))
                    put("bitrate", info.linkSpeed.coerceAtLeast(0) * 1000)
                }
            }
        }
        try {
            val file = File(rootDir, "etc/droiddeck-network.json")
            replace(file, state.toString())
        } catch (e: IOException) {
            Log.w(TAG, "Could not publish the network state", e)
        }
    }

    private fun localDnsServers(): Pair<List<String>, List<String>> {
        val active = connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        if (active?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return Pair(emptyList(), emptyList())
        val servers = LinkedHashSet<String>()
        val gateways = LinkedHashSet<String>()
        for (network in connectivity.allNetworks) {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val link = connectivity.getLinkProperties(network) ?: continue
            for (address in link.dnsServers) {
                if (address.isLinkLocalAddress || address.isLoopbackAddress || address.isAnyLocalAddress) continue
                address.hostAddress?.substringBefore('%')?.let { servers.add(it) }
            }
            link.routes.firstOrNull {
                it.isDefaultRoute && (it.gateway as? Inet4Address)?.let { g -> !g.isLoopbackAddress && !g.isAnyLocalAddress } == true
            }?.gateway?.hostAddress?.substringBefore('%')?.let { gateways.add(it) }
        }
        val order = compareBy<String>({ if (it.contains(':')) 1 else 0 })
        return Pair(servers.sortedWith(order), gateways.sortedWith(order))
    }

    /**
     * Writes [text] to [file] through a staged copy. The copy is synced before the rename, or a
     * crash or power cut can keep the rename and lose the data, leaving a file of NUL bytes.
     */
    private fun replace(file: File, text: String) {
        synchronized(WRITES) {
            if (runCatching { file.isFile && file.readText() == text }.getOrDefault(false)) return
            val staged = File(file.path + ".staged")
            java.io.FileOutputStream(staged).use { out ->
                out.write(text.toByteArray())
                out.fd.sync()
            }
            if (!staged.renameTo(file)) throw IOException("Could not replace $file")
        }
    }

    private fun writeResolver(properties: LinkProperties?) {
        val own = properties?.dnsServers.orEmpty()
            .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress && !it.isAnyLocalAddress }
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
        val (discovered, gateways) = localDnsServers()
        val servers = (own + discovered + listOf("8.8.8.8", "1.1.1.1", "2001:4860:4860::8888") + gateways).distinct().take(6)
        val text = buildString {
            append("# Written by the app from the device's active network; edits are overwritten.\n")
            for (server in servers) append("nameserver $server\n")
            append("options timeout:2 attempts:2\n")
        }
        try {
            val etc = File(rootDir, "etc")
            replace(File(etc, "resolv.conf"), text)
            val hosts = File(etc, "hosts")
            val existing = if (hosts.isFile) hosts.readText() else null
            val wanted = hostsText(existing)
            if (wanted != existing) replace(hosts, wanted)
            Log.i(TAG, "resolver: " + servers.joinToString(" "))
        } catch (e: IOException) {
            Log.w(TAG, "Could not write the resolver", e)
        }
    }

    internal fun describe(properties: LinkProperties?, capabilities: NetworkCapabilities?): String {
        val addresses = properties?.linkAddresses.orEmpty()
            .filter { it.address is Inet4Address || it.address is Inet6Address }
        val name = properties?.interfaceName?.takeIf { addresses.isNotEmpty() } ?: OFFLINE_NAME
        val mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) properties?.mtu ?: 0 else 0
        return buildString {
            append("if $name $LINK_INDEX ${if (mtu > 0) mtu else DEFAULT_MTU}\n")
            append("mac ${seededMac()}\n")
            if (addresses.isEmpty()) {
                append("addr $OFFLINE_ADDRESS\n")
                return@buildString
            }
            for (address in addresses) {
                append("addr ${address.address.hostAddress?.substringBefore('%')} ${address.prefixLength}\n")
            }
            for (gateway in gateways(properties, capabilities)) {
                append("gw ${gateway.hostAddress?.substringBefore('%')}\n")
            }
        }
    }

    private fun seededMac(): String =
        seededMac { Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID) }

    companion object {
        private val networkWriteLock = Any()
        private val WRITES = Any()

        private const val HOSTS_BLOCK_START = "# DroidDeck: Unity telemetry is refused (start)"
        private const val HOSTS_BLOCK_END = "# DroidDeck: Unity telemetry is refused (end)"

        // Unity 5's player seeds its bundled OpenSSL before its first HTTPS request, and that code jumps
        // to a bad address under FEX (Windlands, 428370). Refusing these telemetry hosts makes the request
        // fail before TLS starts; the games run without them.
        internal val UNITY_TELEMETRY_HOSTS = listOf(
            "config.uca.cloud.unity3d.com", "api.uca.cloud.unity3d.com", "cdp.cloud.unity3d.com",
            "stats.unity3d.com", "perf-events.cloud.unity3d.com",
        )

        internal fun hostsText(existing: String?): String {
            val kept = mutableListOf<String>()
            var block: MutableList<String>? = null
            for (line in existing.orEmpty().lines()) {
                when {
                    line == HOSTS_BLOCK_START -> {
                        block?.let(kept::addAll)
                        block = mutableListOf()
                    }
                    line == HOSTS_BLOCK_END -> block = null
                    block != null -> block!!.add(line)
                    else -> kept.add(line)
                }
            }
            block?.let(kept::addAll)
            kept.removeAll { it.isBlank() }
            return buildString {
                if (kept.none { it.substringBefore('#').contains("localhost") }) append("127.0.0.1 localhost\n::1 localhost\n")
                kept.forEach { append(it).append('\n') }
                append(HOSTS_BLOCK_START).append('\n')
                append("0.0.0.0 ").append(UNITY_TELEMETRY_HOSTS.joinToString(" ")).append('\n')
                append(HOSTS_BLOCK_END).append('\n')
            }
        }

        internal fun gateways(properties: LinkProperties?, capabilities: NetworkCapabilities?): List<InetAddress> =
            listOf(Inet4Address::class.java, Inet6Address::class.java).mapNotNull { family ->
                properties?.routes.orEmpty()
                    .firstOrNull { it.isDefaultRoute && family.isInstance(it.gateway) && !it.gateway!!.isAnyLocalAddress }
                    ?.gateway
                    ?: if (family == Inet4Address::class.java &&
                        capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        properties?.interfaceName != null &&
                        properties.routes.any {
                            it.destination.address is Inet4Address &&
                                (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || it.type == RouteInfo.RTN_UNICAST)
                        }
                    ) {
                        properties.linkAddresses.firstOrNull {
                            it.address is Inet4Address && !it.address.isAnyLocalAddress &&
                                !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress
                        }?.address
                    } else null
            }

        internal fun seededMac(readId: () -> String?): String {
            val id = runCatching(readId).getOrNull() ?: "bannerlator"
            val bytes = java.security.MessageDigest.getInstance("SHA-1").digest(id.toByteArray())
            val b0 = (bytes[0].toInt() and 0xfc) or 0x02
            return listOf(b0, bytes[1].toInt(), bytes[2].toInt(), bytes[3].toInt(), bytes[4].toInt(), bytes[5].toInt())
                .joinToString(":") { "%02x".format(it and 0xff) }
        }

        private const val TAG = "LinuxNetworkLink"
        private const val LINK_FILE = "etc/droiddeck-net"
        private const val LINK_INDEX = 2
        private const val DEFAULT_MTU = 1500
        private const val OFFLINE_NAME = "eth0"
        private const val OFFLINE_ADDRESS = "10.0.0.2 24"
        private const val SCAN_INTERVAL_MS = 30_000L
    }
}
