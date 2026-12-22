package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.stores.Store
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.CRC32
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

@OptIn(ExperimentalPathApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class WindowsClientTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        LinuxRuntime.rootDir(context).toPath().deleteRecursively()
    }

    @Test fun eachClientHasItsOwnShortcutIdPrefixAndDownload() {
        assertEquals(CRC32().apply { update("Nexon Launcher".toByteArray()) }.value or 0x80000000L, Nexon.APP_ID)
        val clients = WindowsClient.all
        assertEquals(clients.size, clients.map { it.appId }.toSet().size)
        assertEquals(clients.size, clients.map { it.prefix(context) }.toSet().size)
        assertEquals(clients.size, clients.map { it.downloadKey }.toSet().size)
        assertEquals(clients.size, clients.map { it.library }.toSet().size)
        assertNotEquals(BattleNet.CLIENT.setup(context), Nexon.CLIENT.setup(context))
    }

    @Test fun clientsAreFoundByLibraryAndStoreOnly() {
        assertSame(Nexon.CLIENT, WindowsClient.byLibrary(Library.NEXON_LAUNCHER))
        assertSame(BattleNet.CLIENT, WindowsClient.byLibrary(Library.BATTLENET_LAUNCHER))
        assertSame(Nexon.CLIENT, WindowsClient.byStore(Store.NEXON))
        assertNull(WindowsClient.byLibrary(Library.ADDED))
        assertNull(WindowsClient.byStore(Store.GOG))
        assertNull(WindowsClient.byStore(null))
    }

    @Test fun aSetupIsReadyOnlyWhenItIsAWholeWindowsProgram() {
        val file = File(context.cacheDir, "setup.exe")
        assertFalse(WindowsClient.setupReady(file))
        file.writeBytes(byteArrayOf('M'.code.toByte(), 'Z'.code.toByte()))
        assertFalse(WindowsClient.setupReady(file))
        file.writeBytes(ByteArray(WindowsClient.MIN_SETUP.toInt()).also { it[0] = 'M'.code.toByte(); it[1] = 'Z'.code.toByte() })
        assertTrue(WindowsClient.setupReady(file))
        file.writeBytes(ByteArray(WindowsClient.MIN_SETUP.toInt()))
        assertFalse(WindowsClient.setupReady(file))
        file.delete()
    }

    @Test fun nexonRunsItsSetupFirstThenItsLauncherInItsOwnPrefix() {
        assertNull(Nexon.entry(context))
        Nexon.CLIENT.setup(context).apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(WindowsClient.MIN_SETUP.toInt()).also { it[0] = 'M'.code.toByte(); it[1] = 'Z'.code.toByte() })
        }
        val setup = NoSteamLaunch.command(Nexon.entry(context)!!, null)!!
        assertEquals(NoSteamLaunch.PROTON_RUN, setup.program)
        assertEquals(
            listOf("--app", Nexon.APP_ID.toString(), "--dir", "/root/.cache/droiddeck/nexon", "--", "/root/.cache/droiddeck/nexon/NexonLauncherSetup.exe"),
            setup.args,
        )
        assertFalse(Nexon.CLIENT.installed(context))
        Nexon.CLIENT.launcher(context).apply { parentFile!!.mkdirs(); writeText("MZ") }
        assertTrue(Nexon.CLIENT.installed(context))
        val launcher = Nexon.entry(context)!!
        val run = NoSteamLaunch.command(launcher, null)!!
        val exe = "/root/.local/share/Steam/steamapps/compatdata/${Nexon.APP_ID}/pfx/drive_c/Program Files (x86)/Nexon/Nexon Launcher/nexon_launcher.exe"
        assertEquals(listOf("--app", Nexon.APP_ID.toString(), "--dir", exe.substringBeforeLast('/'), "--", exe), run.args)
        assertEquals(Nexon.APP_ID.toString(), NoSteamLaunch.scope(launcher))
        assertEquals(Nexon.APP_ID.toString(), NoSteamLaunch.scopeOf(run.program, run.args))
    }

    @Test fun theEnvironmentEditorNamesEachClientOnceItIsInstalled() {
        assertNull(Nexon.CLIENT.profile(context))
        Nexon.CLIENT.launcher(context).apply { parentFile!!.mkdirs(); writeText("MZ") }
        assertEquals(Nexon.APP_ID.toString() to "Nexon Launcher", Nexon.CLIENT.profile(context))
        assertNull(BattleNet.CLIENT.profile(context))
    }

    @Test fun everyClientEntryUsesItsLaunchScopeAsProfileKey() {
        Nexon.CLIENT.launcher(context).apply { parentFile!!.mkdirs(); writeText("MZ") }
        val setup = Nexon.entry(context)!!
        assertEquals(Nexon.APP_ID.toString(), setup.profileKey)
        assertEquals(NoSteamLaunch.scope(setup), setup.profileKey)
        assertEquals(BattleNet.APP_ID.toString(), BattleNet.CLIENT.launcherEntry(true)!!.profileKey)
    }

    @Test fun anOpenRequestWithoutAFrontEndWaitsForTheNextOpener() {
        val opened = mutableListOf<List<String>>()
        Nexon.CLIENT.opener = null
        Nexon.CLIENT.open(listOf("a"))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        Nexon.CLIENT.opener = { opened.add(it) }
        Nexon.CLIENT.opener = { opened.add(it) }
        assertEquals(listOf(listOf("a")), opened)
        Nexon.CLIENT.opener = null
    }
}
