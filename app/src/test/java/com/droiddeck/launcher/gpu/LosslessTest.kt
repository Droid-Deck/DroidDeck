package com.droiddeck.launcher.gpu

import android.content.Context
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LosslessTest {
    private lateinit var context: Context
    private lateinit var flag: File

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("lossless", Context.MODE_PRIVATE).edit().clear().commit()
        flag = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck/lossless-owned")
        flag.delete()
    }

    @Test fun nothingIsOwnedOrReadyUntilTheSessionSaysSo() {
        assertEquals(Lossless.State.NONE, Lossless.state(context))
        assertNull(Lossless.cacheFile(context))
    }

    @Test fun theSessionsOwnershipFlagIsRememberedForGood() {
        flag.parentFile!!.mkdirs()
        flag.writeText("")
        assertTrue(Lossless.owned(context))
        flag.delete()
        assertTrue(Lossless.owned(context))
    }

    @Test fun anOldManualImportCannotBeUsedOrRebuiltEvenWhenOwned() {
        val prefs = context.getSharedPreferences("lossless", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("owned", true).putString("source", "IMPORT").putString("id", "legacy")
            .putString("steamStamp", "old stamp").commit()
        val dir = File(context.filesDir, "lsfg").apply { mkdirs() }
        File(dir, "Lossless.dll").writeText("legacy DLL")
        File(dir, "shaders-legacy.cache").writeText("legacy cache")

        assertFalse(Lossless.state(context).ready)
        assertNull(Lossless.cacheFile(context))
        assertEquals(LsfgNative.STATUS_NOT_INSTALLED, Lossless.sync(context))
        assertFalse(prefs.contains("steamStamp"))
        assertTrue(Lossless.owned(context))
    }

    @Test fun aPreviouslyPreparedSteamCacheRemainsAvailable() {
        val prefs = context.getSharedPreferences("lossless", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("owned", true).putString("source", "STEAM").putString("id", "steam").commit()
        val cache = File(File(context.filesDir, "lsfg").apply { mkdirs() }, "shaders-steam.cache")
        cache.writeText("cache")

        assertEquals(cache, Lossless.cacheFile(context))
        assertTrue(Lossless.state(context).ready)
    }

    @Test fun looseDllWithoutAnInstallManifestDoesNotCountAsASteamInstall() {
        val library = File(context.cacheDir, "library")
        val dll = File(library, "steamapps/common/Lossless Scaling/Lossless.dll")
        dll.parentFile!!.mkdirs()
        dll.writeText("fixture")

        assertNull(Lossless.installedSteamDll(listOf(library)))
        File(library, "steamapps/appmanifest_993090.acf").writeText("fixture")
        assertEquals(dll, Lossless.installedSteamDll(listOf(library)))
    }
}
