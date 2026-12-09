package com.droiddeck.launcher.core

import android.app.Application
import android.content.Context
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.Settings
import com.droiddeck.launcher.runtime.GuestWorkers
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File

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
