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
