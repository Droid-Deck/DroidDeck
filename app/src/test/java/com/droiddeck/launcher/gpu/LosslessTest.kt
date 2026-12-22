package com.droiddeck.launcher.gpu

import android.content.Context
import android.os.Looper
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
import org.robolectric.Shadows.shadowOf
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

    @Test fun watchCacheReportsOnlyANewOrRebuiltCacheUntilStopped() {
        val prefs = context.getSharedPreferences("lossless", Context.MODE_PRIVATE)
        var changes = 0
        val stop = Lossless.watchCache(context) { changes++ }
        prefs.edit().putBoolean("owned", true).commit()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, changes)
        prefs.edit().putString("id", "new").commit()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, changes)
        prefs.edit().putInt("cacheBuilds", 1).commit()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, changes)
        stop()
        prefs.edit().putString("id", "newer").commit()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, changes)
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
        File(library, "steamapps/appmanifest_993090.acf").writeText(manifest(4))
        assertEquals(dll, Lossless.installedSteamDll(listOf(library)))
    }

    @Test fun aCopyStillBeingDownloadedIsNotTaken() {
        val library = File(context.cacheDir, "library")
        val dll = File(library, "steamapps/common/Lossless Scaling/Lossless.dll")
        dll.parentFile!!.mkdirs()
        dll.writeText("half written")
        val acf = File(library, "steamapps/appmanifest_993090.acf")

        acf.writeText(manifest(1026))
        assertNull(Lossless.installedSteamDll(listOf(library)))
        acf.writeText(manifest(6))
        assertEquals(dll, Lossless.installedSteamDll(listOf(library)))
    }

    @Test fun anUnfinishedSteamInstallIsPendingUntilSteamMarksItInstalled() {
        assertFalse(Lossless.steamInstallPending(context))
        val acf = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/appmanifest_993090.acf")
        acf.parentFile!!.mkdirs()
        acf.writeText(manifest(1026))
        assertTrue(Lossless.steamInstallPending(context))
        acf.writeText(manifest(4))
        assertFalse(Lossless.steamInstallPending(context))
    }

    private fun manifest(flags: Int) = "\"AppState\"\n{\n\t\"appid\"\t\t\"993090\"\n\t\"StateFlags\"\t\t\"$flags\"\n}\n"

    @Test fun aCopyInALibraryAddedFromSteamsStorageSettingsIsFound() {
        val library = File(android.os.Environment.getExternalStorageDirectory(), "SteamLibrary")
        val dll = File(library, "steamapps/common/Lossless Scaling/Lossless.dll")
        dll.parentFile!!.mkdirs()
        dll.writeText("fixture")
        File(library, "steamapps/appmanifest_993090.acf").writeText(manifest(4))
        val folders = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/libraryfolders.vdf")
        folders.parentFile!!.mkdirs()
        folders.writeText(
            """
            "libraryfolders"
            {
                "0" { "path" "/root/.local/share/Steam" }
                "1" { "path" "/root/Storage/SteamLibrary" }
            }
            """.trimIndent(),
        )

        assertFalse(Lossless.owned(context))
        Lossless.sync(context)
        assertTrue(Lossless.owned(context))
    }

    @Test fun theClientsAnswerDecidesWhatTheInstallDoes() {
        fun answer(value: Any?) = org.json.JSONObject().put("ok", true).put("value", value)
        assertEquals(LosslessInstall.Answer.ASKED, LosslessInstall.parse(answer("asked")))
        assertEquals(LosslessInstall.Answer.INSTALLED, LosslessInstall.parse(answer("installed")))
        assertEquals(LosslessInstall.Answer.NOT_OWNED, LosslessInstall.parse(answer("not_owned")))
        assertEquals(LosslessInstall.Answer.UNKNOWN, LosslessInstall.parse(answer("unknown")))
        assertEquals(LosslessInstall.Answer.UNKNOWN, LosslessInstall.parse(org.json.JSONObject().put("ok", false).put("value", "asked")))
    }

    @Test fun theClientIsAskedForLosslessScalingOnly() {
        val owned = LosslessInstall.script(owned = true)
        assertTrue(owned.contains("const id = 993090;"))
        assertTrue(owned.contains("if (!app && !true) return 'not_owned';"))
        assertTrue(LosslessInstall.script(owned = false).contains("if (!app && !false) return 'not_owned';"))
        assertFalse(owned.contains("app?.installed"))
        assertTrue(owned.contains("if (app?.local_per_client_data?.installed === true) return 'installed';"))
    }

    @Test fun nothingInstallsWithoutASessionOrAKnownOwnership() {
        assertFalse(LosslessInstall.request(context))
        assertFalse(Lossless.state(context).installing)
    }

    @Test fun anInstallTheUserCancelledIsNotStartedAgainByItself() {
        flag.parentFile!!.mkdirs()
        flag.writeText("")
        assertTrue(Lossless.owned(context))
        context.getSharedPreferences("lossless_install", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("declined", true).commit()

        assertFalse(LosslessInstall.request(context))
        assertNull(com.droiddeck.launcher.stores.download.DownloadQueue.entry(com.droiddeck.launcher.stores.steam.SteamStore.key(LosslessInstall.APP_ID)))
    }

    @Test fun pickingLsfgTriesAgainAfterTheUserCancelled() {
        val prefs = context.getSharedPreferences("lossless_install", android.content.Context.MODE_PRIVATE)
        prefs.edit().putBoolean("declined", true).commit()

        LosslessInstall.request(context, userAsked = true)

        assertFalse(prefs.getBoolean("declined", true))
    }
}
