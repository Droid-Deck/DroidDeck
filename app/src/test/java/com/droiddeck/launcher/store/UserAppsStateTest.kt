package com.droiddeck.launcher.store

import com.droiddeck.launcher.runtime.UserApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class UserAppsStateTest {
    private fun set(name: String, type: Class<*>, value: Any?) =
        UserAppsState::class.java.getDeclaredMethod(name, type).apply { isAccessible = true }.invoke(UserAppsState, value)

    @Test fun aLaunchAskedForAgainDuringTheMigrationIsTheOneThatFollowsIt() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val app = UserApps.App("appimage:a", UserApps.Kind.APPIMAGE, "A", null, null, "/run", emptyList())
        val launched = mutableListOf<String>()
        UserAppsState.migrate(context, app) { launched += "first" }
        UserAppsState.launch(context, app) { launched += "again" }
        val until = System.currentTimeMillis() + 10_000
        while (UserAppsState.working != null && System.currentTimeMillis() < until) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(listOf("again"), launched)
    }

    @Test fun aLaunchDuringOtherWorkOnTheAppSaysWhatItWaitsFor() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val app = UserApps.App("appimage:busy", UserApps.Kind.APPIMAGE, "Busy", null, null, "/run", emptyList())
        set("setWorkingKey", String::class.java, app.key)
        try {
            var launched = false
            assertEquals(false, UserAppsState.launch(context, app) { launched = true })
            assertEquals(false, launched)
            assertEquals(context.getString(com.droiddeck.launcher.R.string.add_app_busy, "Busy"), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        } finally {
            set("setWorkingKey", String::class.java, null)
        }
    }

    @Test fun whatACheckFoundIsDroppedForThatAppOnly() {
        val other = UserApps.UpdateCheck.Current("3")
        set("setUpdates", Map::class.java, mapOf("appimage:a" to UserApps.UpdateCheck.Current("1"), "appimage:b" to other))
        set("setChecking", String::class.java, "appimage:b")
        try {
            UserAppsState.forgetCheck("appimage:a")
            assertEquals(mapOf("appimage:b" to other), UserAppsState.updates)
            assertEquals("appimage:b", UserAppsState.checking)
            UserAppsState.forgetCheck("appimage:b")
            assertNull(UserAppsState.checking)
        } finally {
            set("setUpdates", Map::class.java, emptyMap<String, UserApps.UpdateCheck>())
            set("setChecking", String::class.java, null)
        }
    }
}
