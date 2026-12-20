package com.droiddeck.launcher.stores

import android.app.Application
import com.droiddeck.launcher.runtime.Nexon
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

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
}
