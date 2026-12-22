package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.LaunchCoordinator
import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.stores.SetupDownload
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
        writeSetup(Nexon.CLIENT)
        val setup = Nexon.entry(context)!!
        assertEquals(Nexon.SETUP, setup.storeId)
        assertEquals(Nexon.APP_ID.toString(), setup.profileKey)
        assertEquals(NoSteamLaunch.scope(setup), setup.profileKey)
        Nexon.CLIENT.launcher(context).apply { parentFile!!.mkdirs(); writeText("MZ") }
        val installed = Nexon.entry(context)!!
        assertNotEquals(Nexon.SETUP, installed.storeId)
        assertEquals(Nexon.APP_ID.toString(), installed.profileKey)
        assertEquals(NoSteamLaunch.scope(installed), installed.profileKey)
        assertEquals(BattleNet.APP_ID.toString(), BattleNet.CLIENT.launcherEntry(true)!!.profileKey)
    }

    @Test fun anUndisturbedDownloadOpensItsClient() = eachClient { client, opened ->
        client.requestFetch(LaunchCoordinator.mark())
        client.openFetched()
        idle()
        assertEquals(1, opened.size)
    }

    @Test fun aLaunchStartedDuringADownloadIsKept() = eachClient { client, opened ->
        client.requestFetch(LaunchCoordinator.mark())
        LaunchCoordinator<String, String>().beginLaunch()
        client.openFetched()
        idle()
        assertEquals(0, opened.size)
        client.open()
        idle()
        assertEquals(1, opened.size)
    }

    @Test fun aConsumedGameLinkStillBeingPreparedIsKept() = eachClient { client, opened ->
        client.requestFetch(LaunchCoordinator.mark())
        val coordinator = LaunchCoordinator<String, String>()
        val ticket = coordinator.beginLink("link")
        assertTrue(coordinator.consume(ticket))
        client.openFetched()
        idle()
        assertEquals(0, opened.size)
    }

    @Test fun aReadyInstallerDoesNotOpenOverANewerLaunch() = eachClient { client, opened ->
        writeSetup(client)
        val since = LaunchCoordinator.mark()
        LaunchCoordinator<String, String>().beginLaunch()
        SetupDownload.openOrFetch(context, client, since)
        idle()
        assertEquals(0, opened.size)
        SetupDownload.openOrFetch(context, client, LaunchCoordinator.mark())
        idle()
        assertEquals(1, opened.size)
    }

    @Test fun aHeldAutomaticOpenIsDroppedByALaterLaunch() {
        val opened = mutableListOf<List<String>>()
        Nexon.CLIENT.opener = null
        Nexon.CLIENT.requestFetch(LaunchCoordinator.mark())
        Nexon.CLIENT.openFetched()
        idle()
        LaunchCoordinator<String, String>().beginLaunch()
        Nexon.CLIENT.opener = { opened.add(it) }
        assertEquals(0, opened.size)
        Nexon.CLIENT.opener = null
        Nexon.CLIENT.requestFetch(LaunchCoordinator.mark())
        Nexon.CLIENT.openFetched()
        idle()
        Nexon.CLIENT.opener = { opened.add(it) }
        assertEquals(1, opened.size)
        Nexon.CLIENT.opener = null
    }

    private fun eachClient(block: (WindowsClient, List<List<String>>) -> Unit) = WindowsClient.all.forEach { client ->
        val opened = mutableListOf<List<String>>()
        client.opener = null
        client.opener = { opened.add(it) }
        try {
            block(client, opened)
        } finally {
            client.opener = null
        }
    }

    private fun writeSetup(client: WindowsClient) = client.setup(context).apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(WindowsClient.MIN_SETUP.toInt()).also { it[0] = 'M'.code.toByte(); it[1] = 'Z'.code.toByte() })
    }

    private fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()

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
