package com.droiddeck.launcher.core

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WirelessAdbFixTest {
    @Test
    fun isPairingRejectedDetectsAdbAuthAndCertificateAlerts() {
        assertTrue(WirelessAdbFix.isPairingRejected(IOException("Adb pair unauthorized")))
        assertTrue(WirelessAdbFix.isPairingRejected(IOException("wrapped", IOException("Adb pair unauthorized"))))
        assertTrue(WirelessAdbFix.isPairingRejected(SSLProtocolException("Read error: SSLV3_ALERT_CERTIFICATE_UNKNOWN")))
        assertTrue(WirelessAdbFix.isPairingRejected(SSLHandshakeException("javax.net.ssl.SSLHandshakeException: bad_certificate")))

        assertFalse(WirelessAdbFix.isPairingRejected(ConnectException("Connection refused")))
        assertFalse(WirelessAdbFix.isPairingRejected(SocketTimeoutException("connect timed out")))
        assertFalse(WirelessAdbFix.isPairingRejected(SSLHandshakeException("Connection closed by peer")))
    }

    @Test
    fun cachedPortAuthRejectionRecoversViaDiscoveredPortWithoutClearing() {
        var discoveredExclude: Int? = null
        var cleared = false
        var usedPort: Int? = null

        WirelessAdbFix.runWithSavedPairing(
            host = WirelessAdbFix.LOOPBACK,
            cachedPort = 35555,
            discover = { exclude -> discoveredExclude = exclude; 36666 },
            noPortError = { error("no port") },
            onPairingRejected = { cleared = true },
            action = { _, port ->
                if (port == 35555) throw SSLProtocolException("SSLV3_ALERT_CERTIFICATE_UNKNOWN")
                usedPort = port
            },
        )

        assertEquals(35555, discoveredExclude)
        assertEquals(36666, usedPort)
        assertFalse(cleared)
    }

    @Test
    fun cachedPortAuthRejectionClearsPairingWhenDiscoveredPortAlsoRejects() {
        var discoveredExclude: Int? = null
        var cleared = false
        val cachedError = SSLProtocolException("SSLV3_ALERT_CERTIFICATE_UNKNOWN")
        val retryError = IOException("Adb pair unauthorized")

        val thrown = runCatching {
            WirelessAdbFix.runWithSavedPairing(
                host = WirelessAdbFix.LOOPBACK,
                cachedPort = 35555,
                discover = { exclude -> discoveredExclude = exclude; 36666 },
                noPortError = { error("no port") },
                onPairingRejected = { cleared = true },
                action = { _, port ->
                    if (port == 35555) throw cachedError
                    throw retryError
                },
            )
        }.exceptionOrNull()

        assertEquals(35555, discoveredExclude)
        assertSame(retryError, thrown)
        assertTrue(cleared)
    }

    @Test
    fun cachedPortAuthRejectionClearsPairingWhenNoOtherPortDiscovered() {
        var discoveredExclude: Int? = null
        var cleared = false
        val authError = IOException("Adb pair unauthorized")

        val thrown = runCatching {
            WirelessAdbFix.runWithSavedPairing(
                host = WirelessAdbFix.LOOPBACK,
                cachedPort = 35555,
                discover = { exclude -> discoveredExclude = exclude; null },
                noPortError = { error("no port") },
                onPairingRejected = { cleared = true },
                action = { _, _ -> throw authError },
            )
        }.exceptionOrNull()

        assertEquals(35555, discoveredExclude)
        assertSame(authError, thrown)
        assertTrue(cleared)
    }

    @Test
    fun cachedPortAuthRejectionKeepsPairingWhenDiscoveredPortFailsTransiently() {
        var discoveredExclude: Int? = null
        var cleared = false
        val retryError = ConnectException("refused")

        val thrown = runCatching {
            WirelessAdbFix.runWithSavedPairing(
                host = WirelessAdbFix.LOOPBACK,
                cachedPort = 35555,
                discover = { exclude -> discoveredExclude = exclude; 36666 },
                noPortError = { error("no port") },
                onPairingRejected = { cleared = true },
                action = { _, port ->
                    if (port == 35555) throw SSLProtocolException("SSLV3_ALERT_CERTIFICATE_UNKNOWN")
                    throw retryError
                },
            )
        }.exceptionOrNull()

        assertEquals(35555, discoveredExclude)
        assertSame(retryError, thrown)
        assertFalse(cleared)
    }

    @Test
    fun rotatedPortAuthRejectionClearsPairing() {
        var discoveredExclude: Int? = null
        var cleared = false
        val authError = IOException("Adb pair unauthorized")

        val thrown = runCatching {
            WirelessAdbFix.runWithSavedPairing(
                host = WirelessAdbFix.LOOPBACK,
                cachedPort = 35555,
                discover = { exclude -> discoveredExclude = exclude; 36666 },
                noPortError = { error("no port") },
                onPairingRejected = { cleared = true },
                action = { _, port ->
                    if (port == 35555) throw ConnectException("refused")
                    throw authError
                },
            )
        }.exceptionOrNull()

        assertEquals(35555, discoveredExclude)
        assertSame(authError, thrown)
        assertTrue(cleared)
    }

    @Test
    fun rotatedPortRecoveryDoesNotClearPairing() {
        var cleared = false
        var usedPort: Int? = null

        WirelessAdbFix.runWithSavedPairing(
            host = WirelessAdbFix.LOOPBACK,
            cachedPort = 35555,
            discover = { 36666 },
            noPortError = { error("no port") },
            onPairingRejected = { cleared = true },
            action = { _, port ->
                if (port == 35555) throw ConnectException("refused")
                usedPort = port
            },
        )

        assertEquals(36666, usedPort)
        assertFalse(cleared)
    }

    @Test
    fun uncachedPortAuthRejectionClearsPairing() {
        var cleared = false
        val authError = SSLProtocolException("SSLV3_ALERT_CERTIFICATE_UNKNOWN")

        val thrown = runCatching {
            WirelessAdbFix.runWithSavedPairing(
                host = WirelessAdbFix.LOOPBACK,
                cachedPort = null,
                discover = { 37777 },
                noPortError = { error("no port") },
                onPairingRejected = { cleared = true },
                action = { _, _ -> throw authError },
            )
        }.exceptionOrNull()

        assertSame(authError, thrown)
        assertTrue(cleared)
    }

    @Test
    fun clearSavedPairingDropsEndpointButKeepsKeyPairAndNotifies() {
        val app = RuntimeEnvironment.getApplication()
        val dir = app.noBackupFilesDir
        val cert = File(dir, "wireless-adb-cert.pem").apply { writeText("cert") }
        val key = File(dir, "wireless-adb-key.pem").apply { writeText("key") }
        val host = File(dir, "wireless-adb-host.txt").apply { writeText("127.0.0.1") }
        val conn = File(dir, "wireless-adb-connection.txt").apply { writeText("127.0.0.1\n41234") }

        assertTrue(WirelessAdbFix.hasSavedPairing(app))
        val versionBefore = WirelessAdbFix.pairingStateVersion.value

        WirelessAdbFix.clearSavedPairing(app)

        assertFalse(WirelessAdbFix.hasSavedPairing(app))
        assertNull(WirelessAdbFix.savedConnectionAddress(app))
        assertFalse(host.exists())
        assertFalse(conn.exists())
        assertTrue(cert.isFile)
        assertTrue(key.isFile)
        assertEquals(versionBefore + 1, WirelessAdbFix.pairingStateVersion.value)

        WirelessAdbFix.clearSavedPairing(app)
        assertEquals(versionBefore + 1, WirelessAdbFix.pairingStateVersion.value)
    }

    @Test
    fun stalePairingVersionDoesNotClearNewerPairing() {
        val app = RuntimeEnvironment.getApplication()
        val dir = app.noBackupFilesDir
        File(dir, "wireless-adb-cert.pem").writeText("cert")
        File(dir, "wireless-adb-key.pem").writeText("key")

        WirelessAdbFix.savePairing(app, WirelessAdbFix.LOOPBACK)
        val staleVersion = WirelessAdbFix.pairingStateVersion.value

        WirelessAdbFix.savePairing(app, WirelessAdbFix.LOOPBACK)
        val currentVersion = WirelessAdbFix.pairingStateVersion.value
        assertEquals(staleVersion + 1, currentVersion)

        assertFalse(WirelessAdbFix.clearSavedPairingIfUnchanged(app, staleVersion))
        assertTrue(WirelessAdbFix.hasSavedPairing(app))
        assertEquals(currentVersion, WirelessAdbFix.pairingStateVersion.value)

        assertTrue(WirelessAdbFix.clearSavedPairingIfUnchanged(app, currentVersion))
        assertFalse(WirelessAdbFix.hasSavedPairing(app))
        assertEquals(currentVersion + 1, WirelessAdbFix.pairingStateVersion.value)
    }

    @Test
    fun savePairingStillBumpsVersionWhenConnectionWriteFails() {
        val app = RuntimeEnvironment.getApplication()
        val dir = app.noBackupFilesDir
        val blocker = File(dir, "wireless-adb-connection.txt").apply {
            deleteRecursively()
            mkdirs()
            File(this, "keep").writeText("non-empty")
        }
        val before = WirelessAdbFix.pairingStateVersion.value
        try {
            val thrown = runCatching { WirelessAdbFix.savePairing(app, WirelessAdbFix.LOOPBACK) }.exceptionOrNull()
            assertTrue("connection file rename onto non-empty directory must fail", thrown != null)
            assertEquals(before + 1, WirelessAdbFix.pairingStateVersion.value)
        } finally {
            blocker.deleteRecursively()
            File(dir, "wireless-adb-host.txt").delete()
            File(dir, "wireless-adb-connection.txt.tmp").delete()
        }
    }

    @Test
    fun pollLivePortStopsImmediatelyOnRejectionButRetriesWhileMissing() {
        var now = 0L
        var rejectedAttempts = 0
        val rejectedPort = WirelessAdbFix.pollLivePort(
            waitFirst = true,
            sleep = { now += 2_000L },
            now = { now },
            deadline = 30_000L,
            probe = {
                rejectedAttempts++
                WirelessAdbFix.LoopbackLookup(null, rejected = true)
            },
        )
        assertNull(rejectedPort)
        assertEquals(1, rejectedAttempts)

        now = 0L
        var missingAttempts = 0
        val foundPort = WirelessAdbFix.pollLivePort(
            waitFirst = true,
            sleep = { now += 2_000L },
            now = { now },
            deadline = 30_000L,
            probe = {
                missingAttempts++
                if (missingAttempts < 3) WirelessAdbFix.LoopbackLookup(null)
                else WirelessAdbFix.LoopbackLookup(41234)
            },
        )
        assertEquals(41234, foundPort)
        assertEquals(3, missingAttempts)
    }

    @Test
    fun selectLoopbackPortTriesRemainingPortsBeforeClearingPairing() {
        var cleared = false
        val accepted = WirelessAdbFix.selectLoopbackPort(
            ports = listOf(35000, 36000, 37000),
            probe = { port ->
                when (port) {
                    35000 -> WirelessAdbFix.KeyProbe.REJECTED
                    36000 -> WirelessAdbFix.KeyProbe.UNREACHABLE
                    else -> WirelessAdbFix.KeyProbe.ACCEPTED
                }
            },
            onRejected = { cleared = true },
        )
        assertEquals(WirelessAdbFix.LoopbackLookup(37000, rejected = false), accepted)
        assertFalse(cleared)

        val rejected = WirelessAdbFix.selectLoopbackPort(
            ports = listOf(35000, 36000),
            probe = { port ->
                if (port == 35000) WirelessAdbFix.KeyProbe.REJECTED
                else WirelessAdbFix.KeyProbe.UNREACHABLE
            },
            onRejected = { cleared = true },
        )
        assertEquals(WirelessAdbFix.LoopbackLookup(null, rejected = true), rejected)
        assertTrue(cleared)
    }
}
