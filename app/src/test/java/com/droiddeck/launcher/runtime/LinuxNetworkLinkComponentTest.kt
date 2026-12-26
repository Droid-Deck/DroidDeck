package com.droiddeck.launcher.runtime

import android.content.Context
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], manifest = Config.NONE)
class LinuxNetworkLinkComponentTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun capabilities(vpn: Boolean = true, internet: Boolean = true) = NetworkCapabilities().apply {
        ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(this, "addTransportType",
            from(Int::class.javaPrimitiveType, if (vpn) NetworkCapabilities.TRANSPORT_VPN else NetworkCapabilities.TRANSPORT_WIFI))
        if (internet) ReflectionHelpers.callInstanceMethod<NetworkCapabilities>(this, "addCapability",
            from(Int::class.javaPrimitiveType, NetworkCapabilities.NET_CAPABILITY_INTERNET))
    }

    private fun properties(vararg addresses: String) = LinkProperties().apply {
        interfaceName = "tun0"
        addresses.forEach {
            val address = ReflectionHelpers.callConstructor<LinkAddress>(LinkAddress::class.java,
                from(InetAddress::class.java, InetAddress.getByName(it.substringBefore('/'))),
                from(Int::class.javaPrimitiveType, it.substringAfter('/').toInt()))
            ReflectionHelpers.callInstanceMethod<Boolean>(this, "addLinkAddress", from(LinkAddress::class.java, address))
        }
    }

    private fun LinkProperties.route(destination: String, prefix: Int, gateway: String = "0.0.0.0",
                                     type: Int = RouteInfo.RTN_UNICAST) = apply {
        addRoute(ReflectionHelpers.callConstructor<RouteInfo>(RouteInfo::class.java,
            from(IpPrefix::class.java, IpPrefix(InetAddress.getByName(destination), prefix)),
            from(InetAddress::class.java, InetAddress.getByName(gateway)),
            from(String::class.java, interfaceName),
            from(Int::class.javaPrimitiveType, type)))
    }

    private fun gateways(properties: LinkProperties?, capabilities: NetworkCapabilities?) =
        LinuxNetworkLinkComponent.gateways(properties, capabilities).map { it.hostAddress }

    @Test fun vpnWithOnLinkDefaultRouteHasNonzeroCompatibilityGateway() {
        val link = properties("10.0.0.1/24").route("0.0.0.0", 0)
        assertEquals(listOf("10.0.0.1"), gateways(link, capabilities()))
    }

    @Test fun vpnWithSplitRoutesHasCompatibilityGatewayWithoutDefaultRoute() {
        val link = properties("10.0.0.1/24").route("1.0.0.0", 8).route("128.0.0.0", 1)
        assertEquals(listOf("10.0.0.1"), gateways(link, capabilities()))
        assertTrue(link.routes.none { it.isDefaultRoute })
        assertTrue(link.routes.all { it.gateway!!.isAnyLocalAddress })
    }

    @Test fun realDefaultGatewayIsPreservedEvenForVpn() {
        val link = properties("10.0.0.2/24").route("0.0.0.0", 0, "10.0.0.1")
        assertEquals(listOf("10.0.0.1"), gateways(link, capabilities()))
    }

    @Test fun wifiDefaultGatewayIsUnchanged() {
        val link = properties("192.168.1.2/24").route("0.0.0.0", 0, "192.168.1.1")
        assertEquals(listOf("192.168.1.1"), gateways(link, capabilities(vpn = false)))
    }

    @Test fun nonVpnLinkWithoutGatewayDoesNotBecomeInternetConnected() {
        val link = properties("192.168.1.2/24").route("0.0.0.0", 0)
        assertTrue(gateways(link, capabilities(vpn = false)).isEmpty())
    }

    @Test fun vpnWithoutInternetCapabilityDoesNotGetGateway() {
        val link = properties("10.0.0.1/24").route("0.0.0.0", 0)
        assertTrue(gateways(link, capabilities(internet = false)).isEmpty())
    }

    @Test fun missingNetworkOrCapabilitiesDoesNotGetGateway() {
        val link = properties("10.0.0.1/24").route("0.0.0.0", 0)
        assertTrue(gateways(null, capabilities()).isEmpty())
        assertTrue(gateways(link, null).isEmpty())
    }

    @Test fun vpnWithoutRoutesDoesNotGetGateway() {
        assertTrue(gateways(properties("10.0.0.1/24"), capabilities()).isEmpty())
    }

    @Test fun vpnWithoutIpv4AddressDoesNotGetIpv4Gateway() {
        val link = properties("fd00::2/64").route("0.0.0.0", 0)
        assertTrue(gateways(link, capabilities()).isEmpty())
    }

    @Test fun vpnWithoutIpv4RoutesDoesNotGetIpv4Gateway() {
        val link = properties("10.0.0.1/24").route("::", 0, "::")
        assertTrue(gateways(link, capabilities()).isEmpty())
    }

    @Test fun reconnectingVpnWithRetainedAddressDoesNotGetGateway() {
        val link = properties("10.0.0.1/24").apply { interfaceName = null }
            .route("0.0.0.0", 0, type = RouteInfo.RTN_UNREACHABLE)
            .route("128.0.0.0", 1, type = RouteInfo.RTN_UNREACHABLE)
        assertTrue(gateways(link, capabilities()).isEmpty())
        val description = LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext<Context>(), temporary.root)
            .describe(link, capabilities())
        assertTrue(description.contains("addr 10.0.0.1 24\n"))
        assertFalse(description.contains("gw "))
    }

    @Config(sdk = [34])
    @Test fun vpnWithoutUnicastIpv4RouteDoesNotGetGateway() {
        val link = properties("10.0.0.1/24")
            .route("0.0.0.0", 0, type = RouteInfo.RTN_UNREACHABLE)
            .route("10.0.0.0", 8, type = RouteInfo.RTN_THROW)
        assertTrue(gateways(link, capabilities()).isEmpty())
    }

    @Test fun unspecifiedLoopbackAndLinkLocalAddressesAreNotGateways() {
        val link = properties("0.0.0.0/32", "127.0.0.1/8", "169.254.1.2/16").route("0.0.0.0", 0)
        assertTrue(gateways(link, capabilities()).isEmpty())
    }

    @Test fun ipv6DefaultGatewayIsPreservedAlongsideVpnIpv4Gateway() {
        val link = properties("10.0.0.1/24", "fd00::2/64")
            .route("0.0.0.0", 0).route("::", 0, "fe80::1")
        assertEquals(listOf(InetAddress.getByName("10.0.0.1"), InetAddress.getByName("fe80::1")),
            LinuxNetworkLinkComponent.gateways(link, capabilities()))
    }

    @Test fun publishedLinkContainsGatewayAndKeepsVpnInterfaceAndAddress() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val component = LinuxNetworkLinkComponent(context, temporary.root)
        val link = properties("10.0.0.1/24").route("1.0.0.0", 8).route("128.0.0.0", 1)
        val before = ReflectionHelpers.callConstructor<LinkProperties>(LinkProperties::class.java, from(LinkProperties::class.java, link))
        val description = component.describe(link, capabilities())
        assertTrue(description.contains("if tun0 2 1500\n"))
        assertTrue(description.contains("addr 10.0.0.1 24\n"))
        assertTrue(description.contains("gw 10.0.0.1\n"))
        ReflectionHelpers.callInstanceMethod<Unit>(component, "write",
            from(LinkProperties::class.java, link), from(NetworkCapabilities::class.java, capabilities()))
        assertEquals(description, temporary.root.resolve("etc/droiddeck-net").readText())
        assertEquals(LinuxNetworkLinkComponent.GUEST_RESOLVER, temporary.root.resolve("etc/resolv.conf").readText())
        val state = org.json.JSONObject(temporary.root.resolve("etc/droiddeck-network.json").readText())
        assertEquals("tun0", state.getString("interface"))
        assertEquals("vpn", state.getString("transport"))
        assertEquals(listOf("10.0.0.1"), (0 until state.getJSONArray("gateways").length()).map {
            state.getJSONArray("gateways").getString(it)
        })
        assertEquals(before, link)
    }

    @Test fun parallelPublishersFromSeparateComponentsAllLandAndLeaveNoStagedCopy() {
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val threads = (0 until 8).map {
            Thread {
                repeat(25) {
                    runCatching {
                        LinuxNetworkLinkComponent.replace(temporary.root.resolve("etc/droiddeck-net").apply { parentFile!!.mkdirs() }, "if tun0 $it\n")
                    }.onFailure { failures.incrementAndGet() }
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        assertEquals(0, failures.get())
        assertFalse(temporary.root.resolve("etc/droiddeck-net.staged").exists())
        assertEquals("if tun0 24\n", temporary.root.resolve("etc/droiddeck-net").readText())
    }

    @Test fun upgradesReplaceTheOldFlatpakDnsMirror() {
        val component = LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext<Context>(), temporary.root)
        val rootResolver = temporary.root.resolve("etc/resolv.conf").apply {
            parentFile!!.mkdirs()
            writeText("nameserver 8.8.8.8\n")
        }
        val flatpakResolver = temporary.root.resolve("run/host/monitor/resolv.conf").apply {
            parentFile!!.mkdirs()
            writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        }
        component.writeResolver(properties("192.168.1.10/24"))
        assertEquals(LinuxNetworkLinkComponent.GUEST_RESOLVER, rootResolver.readText())
        assertEquals(LinuxNetworkLinkComponent.GUEST_RESOLVER, flatpakResolver.readText())
    }

    @Test fun aFlatpakMirrorWriteFailureDoesNotSkipTheHostsUpdate() {
        val component = LinuxNetworkLinkComponent(ApplicationProvider.getApplicationContext<Context>(), temporary.root)
        temporary.root.resolve("etc").mkdirs()
        val flatpakResolver = temporary.root.resolve("run/host/monitor/resolv.conf").apply {
            parentFile!!.mkdirs()
            writeText("nameserver 8.8.8.8\n")
        }
        assertTrue(java.io.File(flatpakResolver.path + ".staged").mkdir())
        component.writeResolver(properties("192.168.1.10/24"))
        assertEquals(LinuxNetworkLinkComponent.GUEST_RESOLVER, temporary.root.resolve("etc/resolv.conf").readText())
        assertTrue(temporary.root.resolve("etc/hosts").readText().contains(telemetryLine))
        assertTrue(temporary.root.resolve("etc/hosts").readText().contains("192.168.1.10 DroidDeck $note"))
    }

    @Test fun anUnchangedFileIsNotRewritten() {
        val file = temporary.root.resolve("etc/resolv.conf").apply { parentFile!!.mkdirs(); writeText("nameserver 1.1.1.1\n") }
        assertTrue(file.setLastModified(1_000_000L))
        LinuxNetworkLinkComponent.replace(file, "nameserver 1.1.1.1\n")
        assertEquals(1_000_000L, file.lastModified())
        LinuxNetworkLinkComponent.replace(file, "nameserver 8.8.8.8\n")
        assertEquals("nameserver 8.8.8.8\n", file.readText())
    }

    @Test(timeout = 20_000) fun aPipeOrALinkInPlaceOfTheStagedFileIsReplaced() {
        val file = temporary.root.resolve("etc/droiddeck-net").apply { parentFile!!.mkdirs() }
        val staged = java.io.File(file.path + ".staged")
        assertEquals(0, ProcessBuilder("mkfifo", staged.path).start().waitFor())
        LinuxNetworkLinkComponent.replace(file, "first\n")
        assertEquals("first\n", file.readText())
        val outside = temporary.newFile("outside").apply { writeText("keep") }
        java.nio.file.Files.createSymbolicLink(staged.toPath(), outside.toPath())
        LinuxNetworkLinkComponent.replace(file, "second\n")
        assertEquals("second\n", file.readText())
        assertEquals("keep", outside.readText())
    }

    private val telemetryLine = "0.0.0.0 " + LinuxNetworkLinkComponent.UNITY_TELEMETRY_HOSTS.joinToString(" ")

    @Test
    fun newHostsFileHasLocalhostAndRefusesUnityTelemetry() {
        val text = LinuxNetworkLinkComponent.hostsText(null)
        assertTrue(text.startsWith("127.0.0.1 localhost\n::1 localhost\n"))
        assertTrue(text.contains("$telemetryLine\n"))
        assertTrue("stats.unity3d.com" in LinuxNetworkLinkComponent.UNITY_TELEMETRY_HOSTS)
    }

    @Test
    fun hostsKeepsTheUsersLinesAndWritesTheBlockOnce() {
        val user = "127.0.0.1 localhost\n::1 localhost\n10.0.0.5 nas.lan\n"
        val once = LinuxNetworkLinkComponent.hostsText(user)
        assertTrue(once.startsWith(user))
        assertEquals(once, LinuxNetworkLinkComponent.hostsText(once))
        assertEquals(1, once.lines().count { it == telemetryLine })
    }

    @Test
    fun hostsReplacesAnOlderBlockWithTheCurrentList() {
        val old = "127.0.0.1 localhost\n# DroidDeck: Unity telemetry is refused (start)\n0.0.0.0 old.example\n" +
            "# DroidDeck: Unity telemetry is refused (end)\n10.0.0.5 nas.lan\n"
        val text = LinuxNetworkLinkComponent.hostsText(old)
        assertFalse(text.contains("old.example"))
        assertTrue(text.contains("10.0.0.5 nas.lan\n"))
        assertTrue(text.contains("$telemetryLine\n"))
    }

    @Test
    fun hostsKeepsTheUsersLinesAfterAStartMarkerWithoutAnEnd() {
        val broken = "127.0.0.1 localhost\n# DroidDeck: Unity telemetry is refused (start)\n10.0.0.5 nas.lan\n"
        val once = LinuxNetworkLinkComponent.hostsText(broken)
        assertTrue(once.contains("10.0.0.5 nas.lan\n"))
        assertEquals(1, once.lines().count { it == "# DroidDeck: Unity telemetry is refused (start)" })
        val twice = LinuxNetworkLinkComponent.hostsText(once)
        assertTrue(twice.contains("10.0.0.5 nas.lan\n"))
        assertEquals(once, twice)
    }

    @Test
    fun hostsDropsAStrayEndMarker() {
        val text = LinuxNetworkLinkComponent.hostsText("127.0.0.1 localhost\n# DroidDeck: Unity telemetry is refused (end)\n10.0.0.5 nas.lan\n")
        assertTrue(text.startsWith("127.0.0.1 localhost\n10.0.0.5 nas.lan\n"))
        assertEquals(1, text.lines().count { it == "# DroidDeck: Unity telemetry is refused (end)" })
    }

    @Test
    fun hostsAddsLocalhostOnlyWhenItIsMissing() {
        assertTrue(LinuxNetworkLinkComponent.hostsText("10.0.0.5 nas.lan\n").startsWith("127.0.0.1 localhost\n::1 localhost\n10.0.0.5 nas.lan\n"))
        assertEquals(1, LinuxNetworkLinkComponent.hostsText("127.0.0.1 localhost\n").lines().count { "localhost" in it })
    }

    private val note = "# DroidDeck: this device"

    @Test
    fun hostsGivesTheSessionsNameTheDevicesAddresses() {
        val own = LinuxNetworkLinkComponent.ownAddresses(
            properties("fe80::1/64", "2001:db8::5/64", "192.168.1.10/24"))
        assertEquals(listOf("192.168.1.10", "2001:db8::5").map(InetAddress::getByName), own.map(InetAddress::getByName))
        val text = LinuxNetworkLinkComponent.hostsText("127.0.0.1 localhost\n10.0.0.5 nas.lan\n", "DroidDeck", own)
        assertTrue(text.startsWith("127.0.0.1 localhost\n10.0.0.5 nas.lan\n192.168.1.10 DroidDeck $note\n"))
        assertEquals(text, LinuxNetworkLinkComponent.hostsText(text, "DroidDeck", own))
    }

    @Test
    fun hostsFollowsTheNetworkAndANewName() {
        val wifi = LinuxNetworkLinkComponent.hostsText(null, "DroidDeck", listOf("192.168.1.10"))
        val mobile = LinuxNetworkLinkComponent.hostsText(wifi, "Deck", listOf("10.20.30.40"))
        assertEquals(listOf("10.20.30.40 Deck $note"), mobile.lines().filter { it.endsWith(note) })
        val offline = LinuxNetworkLinkComponent.hostsText(mobile, "Deck", LinuxNetworkLinkComponent.ownAddresses(null))
        assertEquals(listOf("127.0.0.1 Deck $note"), offline.lines().filter { it.endsWith(note) })
    }

    @Test
    fun hostsLeavesANameAloneThatTheUserSet() {
        for (line in listOf("10.0.0.7 droiddeck", "10.0.0.7\tnas DroidDeck # mine")) {
            val text = LinuxNetworkLinkComponent.hostsText("127.0.0.1 localhost\n$line\n", "DroidDeck", listOf("192.168.1.10"))
            assertTrue(text.contains("$line\n"))
            assertFalse(text.contains(note))
        }
        assertFalse(LinuxNetworkLinkComponent.hostsText(null, "localhost", listOf("192.168.1.10")).contains(note))
    }

    @Test
    fun theNameServiceAnswersTheSessionsNameFromHosts() {
        val hosts = temporary.newFile("hosts")
        hosts.writeText(LinuxNetworkLinkComponent.hostsText(null, "DroidDeck", listOf("192.168.1.10")))
        val found = GuestNameService.localAddresses(hosts, "DroidDeck", 0, System.currentTimeMillis(),
            { InetAddress.getByName(it).address })
        assertEquals(listOf("192.168.1.10"), found?.map { InetAddress.getByAddress(it).hostAddress })
    }
}
