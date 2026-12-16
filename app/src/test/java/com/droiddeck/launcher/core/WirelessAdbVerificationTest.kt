package com.droiddeck.launcher.core

import android.app.Application
import android.content.Context
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import com.droiddeck.launcher.FrontEndActivity
import com.droiddeck.launcher.runtime.GuestWorkers
import com.flyfishxu.kadb.cert.KadbCert
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, shadows = [DeniedActivityManagerConfig::class])
class WirelessAdbVerificationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pairingFiles = listOf("wireless-adb-cert.pem", "wireless-adb-key.pem", "wireless-adb-host.txt", "wireless-adb-connection.txt")

    @Before
    fun setUp() {
        val provider = VerificationSettingsProvider()
        provider.attachInfo(context, ProviderInfo().apply { authority = "settings" })
        ShadowContentResolver.registerProviderInternal("settings", provider)
        GuestWorkers.sessionRootUncounted = false
        Settings.Global.putString(context.contentResolver, "adb_wifi_enabled", "0")
        Settings.Global.putString(context.contentResolver, "settings_enable_monitor_phantom_procs", "true")
        rememberUnlimitedCount()
        assertEquals(PhantomProcessStatus.DISABLED, PhantomProcessLimit.read(context))
        val directory = context.noBackupFilesDir
        File(directory, pairingFiles[0]).writeText("invalid certificate")
        File(directory, pairingFiles[1]).writeText("invalid key")
        File(directory, pairingFiles[2]).writeText("203.0.113.10")
        File(directory, pairingFiles[3]).writeText("203.0.113.10\n5555")
    }

    @After
    fun tearDown() {
        GuestWorkers.sessionRootUncounted = null
        Settings.Global.putString(context.contentResolver, "adb_wifi_enabled", null)
        PhantomProcessLimit.clearVerification()
        pairingFiles.forEach { File(context.noBackupFilesDir, it).delete() }
    }

    @Test
    fun guestWorkersStillHandleTheLimitWhenVerificationIsUnavailable() {
        PhantomProcessLimit.clearVerification()
        GuestWorkers.sessionRootUncounted = true

        assertEquals(PhantomProcessStatus.UNCOUNTED, PhantomProcessLimit.read(context))
        assertFalse(PhantomProcessLimit.blocksSteam(PhantomProcessLimit.read(context)))
    }

    @Test
    fun explicitDisabledSettingStillTakesPrecedenceOverGuestWorkers() {
        GuestWorkers.sessionRootUncounted = true

        assertEquals(PhantomProcessStatus.DISABLED, PhantomProcessLimit.read(context))
    }

    @Test
    fun oldAndroid12AcknowledgementAloneDoesNotApproveCountedProcesses() {
        PhantomProcessLimit.clearVerification()
        context.getSharedPreferences("phantom-process-limit", Context.MODE_PRIVATE)
            .edit().putBoolean("android12-off", true).commit()

        assertEquals(PhantomProcessStatus.UNREADABLE, PhantomProcessLimit.read(context, 31))
    }

    private fun rememberUnlimitedCount() {
        PhantomProcessLimit.rememberVerification(context, "true", "2147483647", true, true)
    }

    @Test
    fun ordinaryLocalAddressValidationPreservesVerifiedCount() {
        assertEquals("127.0.0.1", WirelessAdbFix.usingLocalHost("127.0.0.1", { "Local device required" }) { it })

        assertEquals(PhantomProcessStatus.DISABLED, PhantomProcessLimit.read(context))
    }

    @Test
    fun unrelatedShellRejectionPreservesVerifiedCount() {
        assertThrows(IllegalArgumentException::class.java) {
            WirelessAdbFix.shell(context, BackgroundAppLimit.readCommand())
        }

        assertEquals(PhantomProcessStatus.DISABLED, PhantomProcessLimit.read(context))
    }

    @Test
    fun directLimitWriteAttemptClearsVerifiedCountBeforeConnection() {
        assertThrows(IllegalArgumentException::class.java) {
            WirelessAdbFix.setChildProcessLimit(context, "203.0.113.10", 5555, false)
        }

        assertEquals(PhantomProcessStatus.UNREADABLE, PhantomProcessLimit.read(context))
    }

    @Test
    fun savedLimitWriteAttemptClearsVerifiedCountBeforeConnection() {
        assertThrows(IllegalArgumentException::class.java) {
            WirelessAdbFix.setUsingSavedPairing(context, false)
        }

        assertEquals(PhantomProcessStatus.UNREADABLE, PhantomProcessLimit.read(context))
    }

    @Test
    fun skippedRefreshWithWirelessDebuggingOffPreservesARecentVerification() {
        assertFalse(WirelessAdbFix.refreshUsingSavedPairing(context))

        assertEquals(PhantomProcessStatus.DISABLED, PhantomProcessLimit.read(context))
    }

    @Test
    fun failedAutomaticCheckReleasesTheFrontendForAnotherProbe() {
        PhantomProcessLimit.clearVerification()
        Settings.Global.putString(context.contentResolver, "adb_wifi_enabled", "1")
        val activity = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        val main = shadowOf(Looper.getMainLooper())
        fun checking() = ReflectionHelpers.getField<Boolean>(activity, "phantomStatusChecking")
        fun refresh() {
            ReflectionHelpers.callInstanceMethod<Void>(
                activity, "refreshPhantomStatus", ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true),
            )
        }

        repeat(2) {
            refresh()
            assertTrue(checking())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (checking() && System.nanoTime() < deadline) {
                Thread.sleep(10)
                main.idle()
            }
            assertFalse(checking())
            refresh()
            assertFalse(checking())
            main.idleFor(30, TimeUnit.SECONDS)
        }
    }

    @Test
    fun silentSavedPortReleasesTheProbe() = checkSilentPort(upgradeToTls = false)

    @Test
    fun silentTlsHandshakeReleasesTheProbe() = checkSilentPort(upgradeToTls = true)

    private fun checkSilentPort(upgradeToTls: Boolean) {
        assumeTrue("Kadb ships Java 21 bytecode", System.getProperty("java.specification.version").toInt() >= 21)
        val directory = context.noBackupFilesDir
        val (cert, key) = KadbCert.get()
        File(directory, pairingFiles[0]).writeBytes(cert)
        File(directory, pairingFiles[1]).writeBytes(key)
        File(directory, pairingFiles[2]).writeText(WirelessAdbFix.LOOPBACK)
        Settings.Global.putString(context.contentResolver, "adb_wifi_enabled", "1")
        val probe = FutureTask { WirelessAdbFix.refreshUsingSavedPairing(context) }
        ServerSocket(0, 1, InetAddress.getByName(WirelessAdbFix.LOOPBACK)).use { server ->
            File(directory, pairingFiles[3]).writeText("${WirelessAdbFix.LOOPBACK}\n${server.localPort}")
            server.soTimeout = 10_000
            thread(isDaemon = true) { probe.run() }
            server.accept().use { peer ->
                server.close() // Refuse subsequent Kadb retries.
                peer.soTimeout = 5_000
                val input = DataInputStream(peer.getInputStream())
                val header = ByteBuffer.wrap(ByteArray(24)).order(ByteOrder.LITTLE_ENDIAN)
                input.readFully(header.array())
                assertEquals(0x4e584e43, header.getInt(0)) // CNXN
                input.readFully(ByteArray(header.getInt(12)))
                if (upgradeToTls) {
                    val stls = 0x534c5453
                    header.putInt(stls).putInt(0x01000000).putInt(0).putInt(0).putInt(0).putInt(stls.inv())
                    peer.getOutputStream().write(header.array())
                    input.readFully(header.array())
                    assertEquals(stls, header.getInt(0))
                    assertEquals(0x16, input.read()) // TLS handshake
                }
                input.readBytes()
            }
        }
        assertFalse(probe.get(12, TimeUnit.SECONDS))
        assertEquals(PhantomProcessStatus.UNREADABLE, PhantomProcessLimit.read(context))
        Settings.Global.putString(context.contentResolver, "adb_wifi_enabled", "0")
        assertFalse(WirelessAdbFix.refreshUsingSavedPairing(context))
    }

    @Test
    fun failedRefreshDoesNotRetainEarlierVerification() {
        Settings.Global.putString(context.contentResolver, "adb_wifi_enabled", "1")
        assertTrue(GlobalSettings.wirelessDebuggingOn(context))
        assertFalse(WirelessAdbFix.refreshUsingSavedPairing(context))

        assertEquals(PhantomProcessStatus.UNREADABLE, PhantomProcessLimit.read(context))
    }
}

@Implements(className = "android.provider.DeviceConfig", isInAndroidSdk = false)
class DeniedActivityManagerConfig {
    companion object {
        @JvmStatic
        @Implementation
        fun getProperty(namespace: String, name: String): String? {
            if (namespace == "activity_manager") throw SecurityException("DeviceConfig read denied")
            return null
        }
    }
}

class VerificationSettingsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        MatrixCursor(arrayOf("value")).apply {
            addRow(arrayOf(Settings.Global.getString(context!!.contentResolver, uri.lastPathSegment)))
        }
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
