package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WirelessAdbReconnectTest {
    private val local = WirelessAdbFix.LOOPBACK
    private val old = 35555
    private val current = 36666

    @Test
    fun localPortRotationWithoutMdnsUsesPairedKeyFallback() {
        var scanned = false
        val result = WirelessAdbFix.chooseConnectPort(
            local, old, property = { old }, advertised = { accept ->
                check(!accept(old))
                null
            }, answers = { it == old }, authenticatedLocal = {
                scanned = true
                current
            },
        )
        assertEquals(current, result)
        check(scanned)
    }

    @Test
    fun localPortFromPropertyAvoidsDiscoveryAndScan() {
        val result = WirelessAdbFix.chooseConnectPort(
            local, old, property = { current }, advertised = { error("unexpected NSD") },
            answers = { it == current }, authenticatedLocal = { error("unexpected scan") },
        )
        assertEquals(current, result)
    }

    @Test
    fun staleLocalAdvertisementDoesNotBlockNextValidPort() {
        val result = WirelessAdbFix.chooseConnectPort(
            local, old, property = { null },
            advertised = { accept -> listOf(old, 35000, current).firstOrNull(accept) },
            answers = { it == current }, authenticatedLocal = { error("unexpected scan") },
        )
        assertEquals(current, result)
    }

    @Test
    fun remoteSavedConnectNeverUsesLocalPropertyOrScan() {
        val result = WirelessAdbFix.chooseConnectPort(
            "203.0.113.10", old, property = { error("unexpected local property") },
            advertised = { accept -> listOf(old).firstOrNull(accept) },
            answers = { error("unexpected local reachability check") },
            authenticatedLocal = { error("unexpected loopback scan") },
        )
        assertNull(result)
    }
}
