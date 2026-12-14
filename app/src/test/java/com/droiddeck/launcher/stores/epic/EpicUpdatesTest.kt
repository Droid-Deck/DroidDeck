package com.droiddeck.launcher.stores.epic

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows
import java.io.File

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = android.app.Application::class)
class EpicUpdatesTest {
    @After fun reset() {
        EpicUpdates.clear()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun aDifferentBuildVersionIsAnUpdate() {
        val update = EpicUpdates.evaluate("1.3.0-abcdef", "1.2.0.4-8b4d44f-win")!!
        assertEquals("1.3.0-abcdef", update.buildVersion)
    }

    @Test fun theSameBuildVersionIsCurrent() {
        assertNull(EpicUpdates.evaluate("1.2.0.4-8b4d44f-win", "1.2.0.4-8b4d44f-win"))
    }

    @Test fun anUnknownLiveBuildIsNeverAnUpdate() {
        assertNull(EpicUpdates.evaluate("", "1.2.0.4-8b4d44f-win"))
    }

    @Test fun anUnknownInstalledVersionIsNeverAnUpdate() {
        assertNull(EpicUpdates.evaluate("1.3.0-abcdef", ""))
    }

    @Test fun clearDuringAnInFlightCheckDoesNotThrottleTheNextSession() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidecar = StoreGameSidecar(
            Store.EPIC, "app1", "App", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val game = InstalledStoreGame(sidecar, File("/tmp/epic-test"))
        var calls = 0
        val stale = EpicUpdates.checkOneReserved(
            ctx, game, force = false, nowMs = 1_000_000_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { sidecar },
        ) { _, _, _, _ ->
            calls++
            EpicUpdates.clear()
            JSONObject().put("buildVersion", "2.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(stale)
        assertNull(EpicUpdates.available[game.key])

        val fresh = EpicUpdates.checkOneReserved(
            ctx, game, force = false, nowMs = 1_000_001_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { sidecar },
        ) { _, _, _, _ ->
            calls++
            JSONObject().put("buildVersion", "2.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fresh)
        assertEquals(2, calls)
        assertEquals("2.0.0", EpicUpdates.available[game.key]?.buildVersion)
    }
}
