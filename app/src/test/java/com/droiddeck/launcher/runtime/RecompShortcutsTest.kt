package com.droiddeck.launcher.runtime

import android.content.Context
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.frontend.Library
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RecompShortcutsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun install(dir: String, id: String, name: String, root: String = UserApps.GUEST_DIR): File =
        File(LinuxRuntime.rootDir(ctx), root.removePrefix("/") + "/" + dir).apply {
            mkdirs()
            File(this, RecompInstaller.META_ID).writeText(id)
            File(this, "name").writeText(name)
            File(this, RecompInstaller.META_PLATFORM).writeText("linux-arm64")
        }

    @Test fun theShortcutIdIsSteamsCrcOfTheQuotedProgramAndName() {
        val crc = java.util.zip.CRC32().apply { update("\"/opt/droiddeck-apps/zelda/play\"Zelda 64".toByteArray()) }.value or 0x80000000L
        assertEquals(crc, RecompShortcuts.appId("/opt/droiddeck-apps/zelda/play", "Zelda 64"))
    }

    @Test fun eachLinuxRecompIsANativeShortcutToItsPlayScript() {
        val zelda = install("zelda-64", "zelda64recomp", "Zelda 64: Recompiled")
        install("quake", "ironwail", "Ironwail", AppImageManager.GUEST_DIR).also { File(it, "app").mkdirs(); File(it, "app/AppRun").writeText("x") }
        File(zelda, "icon.png").writeText("png")
        val listing = RecompShortcuts.listing(ctx).associateBy { it.getString("name") }
        val z = listing.getValue("Zelda 64: Recompiled")
        assertEquals("/opt/droiddeck-apps/zelda-64/play", z.getString("exe"))
        assertTrue(z.getBoolean("native"))
        assertEquals(RecompShortcuts.appId(z.getString("exe"), z.getString("name")), z.getLong("appid"))
        assertEquals(File(zelda, "icon.png").absolutePath, z.getJSONObject("art").getString("icon"))
        assertEquals("#!/bin/sh\nexec ${UserApps.SCRIPT_LAUNCHER} '/opt/droiddeck-apps/zelda-64' \"\$@\"\n", File(zelda, "play").readText())
        assertTrue(File(zelda, "play").canExecute())
        val quake = listing.getValue("Ironwail")
        assertEquals("${AppImageManager.GUEST_DIR}/quake/play", quake.getString("exe"))
        val play = File(LinuxRuntime.rootDir(ctx), AppImageManager.GUEST_DIR.removePrefix("/") + "/quake/play").readText()
        assertTrue(play.contains(AppImageManager.LAUNCHER))
    }

    @Test fun recompsJoinTheLibraryUnderTheirOwnSource() {
        install("banjo", "banjorecomp", "Banjo: Recompiled")
        val g = RecompShortcuts.library(ctx) { _, _ -> 42L }.single { it.name == "Banjo: Recompiled" }
        assertEquals(RecompShortcuts.SOURCE, g.source)
        assertEquals("script:banjo", g.storeId)
        assertEquals(42L, g.lastPlayed)
        val appId = RecompShortcuts.appId("/opt/droiddeck-apps/banjo/play", "Banjo: Recompiled")
        assertEquals((appId shl 32) or 0x02000000L, g.gameId)
    }

    @Test fun anApkWithoutCodeForTheDevicesCpuIsCaughtBeforeAndroidRefusesIt() {
        val apk = File(ctx.cacheDir, "t.apk")
        ZipOutputStream(apk.outputStream()).use { z ->
            listOf("AndroidManifest.xml", "lib/armeabi-v7a/libmain.so", "lib/x86/libmain.so").forEach { z.putNextEntry(ZipEntry(it)); z.write(1); z.closeEntry() }
        }
        assertEquals(setOf("armeabi-v7a", "x86"), RecompAndroid.apkAbis(apk))
        assertTrue(!RecompAndroid.fits(setOf("armeabi-v7a", "x86"), listOf("arm64-v8a")))
        assertTrue(RecompAndroid.fits(setOf("armeabi-v7a", "arm64-v8a"), listOf("arm64-v8a")))
        assertTrue(RecompAndroid.fits(emptySet(), listOf("arm64-v8a")))
    }

    @Test fun installFailuresSayWhatHappened() {
        assertTrue(RecompAndroid.failure(ctx, PackageInstaller.STATUS_FAILURE, "INSTALL_FAILED_NO_MATCHING_ABIS: Failed to extract native libraries").contains("processor"))
        assertTrue(RecompAndroid.failure(ctx, PackageInstaller.STATUS_FAILURE_CONFLICT, null).contains("signed by someone else"))
        assertTrue(RecompAndroid.failure(ctx, PackageInstaller.STATUS_FAILURE_STORAGE, null).contains("space"))
        assertTrue(RecompAndroid.failure(ctx, 99, "odd").contains("odd"))
    }
}
