package com.droiddeck.launcher.stores

import android.app.Application
import com.droiddeck.launcher.runtime.Nexon
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SetupDownloadSettleTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun tearDown() = StoreAccounts.clear(app, Store.NEXON)

    @Test fun successMarksStoreConnected() {
        SetupDownload.settle(app, Nexon.CLIENT, true)
        assertTrue(StoreAccounts.hasSavedLogin(app, Store.NEXON))
    }

    @Test fun failedOrCancelledSetupLeavesStoreDisconnected() {
        SetupDownload.settle(app, Nexon.CLIENT, true)
        SetupDownload.settle(app, Nexon.CLIENT, false)
        assertFalse(StoreAccounts.hasSavedLogin(app, Store.NEXON))
    }

    @Test fun unwritableMarkerIsReportedAndKeepsTheExistingOne() {
        SetupDownload.settle(app, Nexon.CLIENT, true)
        val tmp = File(StoreAccounts.credentialsFile(app, Store.NEXON).path + ".tmp")
        assertTrue(tmp.mkdir())
        ShadowLog.clear()
        try {
            SetupDownload.settle(app, Nexon.CLIENT, true)
        } finally {
            tmp.delete()
        }
        assertEquals(1, reportedFailures())
        assertTrue(StoreAccounts.hasSavedLogin(app, Store.NEXON))
    }

    @Test fun failedReplacementIsReported() {
        val replace = StoreAccounts.replace
        StoreAccounts.replace = { _, _ -> throw IOException("rename failed") }
        ShadowLog.clear()
        try {
            SetupDownload.settle(app, Nexon.CLIENT, true)
        } finally {
            StoreAccounts.replace = replace
        }
        assertEquals(1, reportedFailures())
        assertFalse(StoreAccounts.hasSavedLogin(app, Store.NEXON))
    }

    private fun reportedFailures() = ShadowLog.getLogs().count { it.msg.contains("account marker could not be saved") }
}
