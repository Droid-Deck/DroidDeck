package com.droiddeck.launcher.runtime

import android.content.Context
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NativeGuestDefaultsTest {
    @Test fun savedRuntimeOverridesDoNotDisableNativeExecution() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .putBoolean("nativeUserland", false)
            .putBoolean("prootFastPath", false)
            .putBoolean("prootNoSeccomp", true)
            .apply()

        val root = LinuxRuntime.rootDir(context)
        val hook = NativeGuest.hook(root)
        val loader = File(root, "usr/lib/ld-linux-aarch64.so.1")
        hook.parentFile?.mkdirs()
        loader.writeText("fixture")
        try {
            assertTrue(NativeGuest.nextSession(context))
            assertFalse(NativeGuest.enabled(context))
            hook.writeText("fixture")
            assertTrue(NativeGuest.enabled(context))
            assertFalse(ProotFastPath.enabled(context, native = true))
        } finally {
            hook.delete()
            loader.delete()
        }
    }
}
