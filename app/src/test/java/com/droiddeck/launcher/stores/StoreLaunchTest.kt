package com.droiddeck.launcher.stores

import android.app.Application
import android.content.Context
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class StoreLaunchTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun install(state: String = StoreGameSidecar.STATE_INSTALLED): File {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.XBOX), "Deep Rock Galactic")
        File(folder, "FSD/Binaries/WinGDK/FSD.exe").apply { parentFile!!.mkdirs(); writeText("licensed image") }
        StoreGameSidecar(Store.XBOX, "9NHFVWX1V7QJ", "Deep Rock Galactic", "FSD/Binaries/WinGDK/FSD.exe", state = state).write(folder)
        return folder
    }

    @Test fun aCompletedInstallCanLaunchBeforeTheFrontendLibraryRefreshes() {
        val folder = install()
        val game = StoreLaunch.installedGame(app, Store.XBOX, "9NHFVWX1V7QJ")!!
        val added = AddedGames.single(app, folder.path)!!
        assertEquals("xbox", game.source)
        assertEquals("9NHFVWX1V7QJ", game.storeId)
        assertEquals(folder, game.gameFiles)
        assertEquals(added.gameId, game.gameId)
        assertTrue(added.guestExe.endsWith("/FSD/Binaries/WinGDK/FSD.exe"))
    }

    @Test fun unfinishedPackagesCannotBecomePlayableThroughTheFallback() {
        for (state in listOf(StoreGameSidecar.STATE_INSTALLING, StoreGameSidecar.STATE_UPDATING)) {
            install(state)
            assertNull(StoreLaunch.installedGame(app, Store.XBOX, "9NHFVWX1V7QJ"))
        }
    }

    @Test fun anotherStoreOrProductCannotUseTheXboxInstall() {
        install()
        assertNull(StoreLaunch.installedGame(app, Store.GOG, "9NHFVWX1V7QJ"))
        assertNull(StoreLaunch.installedGame(app, Store.XBOX, "OTHERPRODUCT"))
    }

    private class FakeEpic(val requires: Boolean?, val code: String? = "code", val arguments: List<String>? = null, val held: java.util.concurrent.CountDownLatch? = null) : StoreBackend, EpicLaunchSupport {
        val asked = mutableListOf<String>()
        override val store = Store.EPIC
        override fun signIn(context: Context) {}
        override fun signOut(context: Context) {}
        override fun syncLibrary(context: Context, force: Boolean) {}
        override fun loadShelves(context: Context, force: Boolean) {}
        override fun install(context: Context, item: CatalogItem, root: File) {}
        override fun uninstall(context: Context, game: InstalledStoreGame) {}
        override fun exchangeCode(context: Context): String? = code
        override fun signInExpired(context: Context): Boolean = false
        override fun requiresOwnershipToken(context: Context, namespace: String, catalogItemId: String): Boolean? {
            asked += "requires $namespace:$catalogItemId"
            return requires
        }
        override fun ownershipToken(context: Context, namespace: String, catalogItemId: String): ByteArray? {
            asked += "token $namespace:$catalogItemId"
            return "ovt-$catalogItemId".toByteArray()
        }
        @Volatile var argumentRequests = 0
        val argumentsAsked = java.util.concurrent.CountDownLatch(1)
        override fun launchArgsKnown(sidecar: StoreGameSidecar): Boolean = "read" in sidecar.extra
        override fun launchArgs(context: Context, folder: File, sidecar: StoreGameSidecar): StoreGameSidecar? {
            argumentRequests++
            argumentsAsked.countDown()
            held?.await()
            val args = arguments ?: return null
            return StoreGameSidecar.update(folder) { it.copy(args = it.args + args, extra = it.extra + ("read" to "1")) }
        }
    }

    private fun epicInstall(id: String, extra: Map<String, String> = mapOf("namespace" to "ns", "catalogItemId" to "item")): File {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.installRoot(app), Store.EPIC), id)
        File(folder, "Game.exe").apply { parentFile!!.mkdirs(); writeText("image") }
        StoreGameSidecar(Store.EPIC, id, "Epic $id", "Game.exe", extra = extra).write(folder)
        return folder
    }

    private fun ownershipTemps(folder: File): List<String> =
        folder.list().orEmpty().filter { it.startsWith(StoreLaunch.EPIC_OWNERSHIP) && it != StoreLaunch.EPIC_OWNERSHIP }.sorted()

    private fun <T> withEpic(backend: FakeEpic, block: () -> T): T {
        val previous = StoresState.backend(Store.EPIC)
        StoresState.register(backend)
        try {
            return block()
        } finally {
            if (previous != null) StoresState.register(previous)
        }
    }

    @Test fun anEpicGameThatNeedsAnOwnershipTokenGetsOneWithEveryCode() {
        val folder = epicInstall("OwnedTitle")
        val backend = FakeEpic(requires = true)
        withEpic(backend) {
            val first = StoreLaunch.epicCode(app, "OwnedTitle")
            assertTrue(first.written && first.ownership)
            assertEquals("code", File(folder, StoreLaunch.EPIC_CODE).readText())
            assertEquals("ovt-item", File(folder, StoreLaunch.EPIC_OWNERSHIP).readText())
            assertEquals(emptyList<String>(), ownershipTemps(folder))
            assertEquals("true", StoreGameSidecar.read(folder)!!.extra[StoreLaunch.EPIC_OWNERSHIP_REQUIRED])
            assertEquals("ns", StoreGameSidecar.read(folder)!!.extra["namespace"])
            StoreLaunch.epicCode(app, "OwnedTitle")
        }
        assertEquals(listOf("requires ns:item", "token ns:item", "token ns:item"), backend.asked)
    }

    @Test fun otherEpicGamesGetNoOwnershipTokenAndLoseAStaleOne() {
        val folder = epicInstall("PlainTitle")
        File(folder, StoreLaunch.EPIC_OWNERSHIP).writeText("stale")
        val backend = FakeEpic(requires = false)
        withEpic(backend) {
            repeat(2) {
                val result = StoreLaunch.epicCode(app, "PlainTitle")
                assertTrue(result.written)
                assertFalse(result.ownership)
            }
        }
        assertFalse(File(folder, StoreLaunch.EPIC_OWNERSHIP).exists())
        assertEquals("code", File(folder, StoreLaunch.EPIC_CODE).readText())
        assertEquals("false", StoreGameSidecar.read(folder)!!.extra[StoreLaunch.EPIC_OWNERSHIP_REQUIRED])
        assertEquals(listOf("requires ns:item"), backend.asked)
    }

    @Test fun anUnansweredOwnershipCheckIsAskedAgainAndNeverBlocksTheCode() {
        val folder = epicInstall("UnknownTitle")
        val backend = FakeEpic(requires = null)
        withEpic(backend) {
            assertTrue(StoreLaunch.epicCode(app, "UnknownTitle").written)
            assertTrue(StoreLaunch.epicCode(app, "UnknownTitle").written)
        }
        assertNull(StoreGameSidecar.read(folder)!!.extra[StoreLaunch.EPIC_OWNERSHIP_REQUIRED])
        assertFalse(File(folder, StoreLaunch.EPIC_OWNERSHIP).exists())
        assertEquals(listOf("requires ns:item", "requires ns:item"), backend.asked)
    }

    @Test fun anInstallWithoutItsManifestArgumentsGetsThemBeforeItStarts() {
        val folder = epicInstall("LateArguments")
        StoreGameSidecar.update(folder) { it.copy(launcher = StoreLaunch.LAUNCHER) }
        val backend = FakeEpic(requires = false, arguments = listOf("-store=here"))
        withEpic(backend) {
            assertTrue(StoreLaunch.epicCode(app, "LateArguments").written)
            assertTrue("-store=here" in File(folder, StoreLaunch.LAUNCHER).readText())
            assertTrue(StoreLaunch.epicCode(app, "LateArguments").written)
        }
        assertEquals(1, backend.argumentRequests)
        assertEquals(listOf("-store=here"), StoreGameSidecar.read(folder)!!.args)
    }

    @Test fun unreadManifestArgumentsAreAskedAgainAndNeverBlockTheCode() {
        epicInstall("NoAnswer")
        val backend = FakeEpic(requires = false)
        withEpic(backend) { repeat(2) { assertTrue(StoreLaunch.epicCode(app, "NoAnswer").written) } }
        assertEquals(2, backend.argumentRequests)
    }

    @Test fun aSlowManifestNeverHoldsTheCodeBack() {
        val folder = epicInstall("SlowManifest")
        StoreGameSidecar.update(folder) { it.copy(launcher = StoreLaunch.LAUNCHER) }
        val held = java.util.concurrent.CountDownLatch(1)
        val backend = FakeEpic(requires = false, arguments = listOf("-store=here"), held = held)
        try {
            withEpic(backend) { assertTrue(StoreLaunch.epicCode(app, "SlowManifest", argumentsWaitMs = 50L).written) }
            assertTrue(backend.argumentsAsked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, backend.argumentRequests)
            val launcher = File(folder, StoreLaunch.LAUNCHER)
            assertFalse("-store=here" in launcher.readText())
            held.countDown()
            val until = System.nanoTime() + 5_000_000_000L
            while ("-store=here" !in launcher.readText() && System.nanoTime() < until) Thread.sleep(10)
            assertTrue("-store=here" in launcher.readText())
        } finally {
            held.countDown()
        }
    }

    @Test fun aRefreshFromAnOlderSidecarKeepsTheArgumentsSavedSince() {
        val folder = epicInstall("OlderSidecar")
        StoreGameSidecar.update(folder) { it.copy(launcher = StoreLaunch.LAUNCHER) }
        val older = StoreGameSidecar.read(folder)!!
        StoreGameSidecar.update(folder) { it.copy(args = listOf("-store=here")) }
        StoreLaunch.refreshSaved(folder, older)
        assertTrue("-store=here" in File(folder, StoreLaunch.LAUNCHER).readText())
    }

    @Test fun epicArgumentsKeepBatchCharactersInOneArgument() {
        fun text(vararg args: String) = StoreLaunch.launcherText(StoreGameSidecar(Store.EPIC, "Fig", "Fig Game", exe = "Fig.exe", args = args.toList()))
        assertTrue("^\"-tag=a^&b^\"" in text("-tag=a&b"))
        assertTrue("^\"-rate=50%%^\"" in text("-rate=50%"))
        assertTrue("^\"-dir=C:\\a b\\\\^\"" in text("-dir=C:\\a b\\"))
        assertTrue(" -plain \"-log=a b.txt\" -own=\"a&b\" %*" in text("-plain", "-log=a b.txt", "-own=\"a&b\""))
    }

    @Test fun aQuoteFromTheManifestStaysInItsArgument() {
        val saved = StoreGameSidecar(Store.EPIC, "Fig", "Fig Game", exe = "Fig.exe", args = listOf("-own=\"a b\"", "-name=a\" b&c"),
            extra = mapOf("launchArgs" to "-name=a\" b&c"))
        assertTrue(" -own=\"a b\" ^\"-name=a\\^\" b^&c^\" %*" in StoreLaunch.launcherText(saved))
    }

    @Test fun manifestArgumentsAreNotFetchedOfflineOrForALaunchThatStoppedWaiting() {
        val folder = epicInstall("Late")
        val backend = FakeEpic(requires = false, arguments = listOf("-store=here"))
        withEpic(backend) {
            assertTrue(StoreLaunch.epicCode(app, "Late") { false }.written)
            StoreGameSidecar.updateEpic(folder) { it.copy(offline = true) }
            assertFalse(StoreLaunch.epicCode(app, "Late").written)
        }
        assertEquals(0, backend.argumentRequests)
    }

    @Test fun aLaunchThatStoppedWaitingKeepsItsCodeAndSkipsTheOwnershipToken() {
        val folder = epicInstall("MovedOn")
        val backend = FakeEpic(requires = true)
        val result = withEpic(backend) { StoreLaunch.epicCode(app, "MovedOn") { false } }
        assertTrue(result.written)
        assertFalse(result.ownership)
        assertEquals("code", File(folder, StoreLaunch.EPIC_CODE).readText())
        assertFalse(File(folder, StoreLaunch.EPIC_OWNERSHIP).exists())
        assertTrue(backend.asked.isEmpty())
    }

    @Test fun anOwnershipTokenThatCannotBePublishedLeavesNoPartialFileAndKeepsTheCode() {
        val folder = epicInstall("Blocked")
        val blocker = File(folder, StoreLaunch.EPIC_OWNERSHIP).apply { mkdirs() }
        File(blocker, "keep").writeText("x")
        val result = withEpic(FakeEpic(requires = true)) { StoreLaunch.epicCode(app, "Blocked") }
        assertTrue(result.written)
        assertFalse(result.ownership)
        assertEquals("code", File(folder, StoreLaunch.EPIC_CODE).readText())
        assertTrue(blocker.isDirectory)
        assertEquals(emptyList<String>(), ownershipTemps(folder))
    }

    @Test fun anotherPublishersTemporaryOwnershipFileIsLeftAlone() {
        val folder = epicInstall("Overlap")
        val inFlight = File(folder, StoreLaunch.EPIC_OWNERSHIP + ".tmp").apply { writeText("other") }
        val result = withEpic(FakeEpic(requires = true)) { StoreLaunch.epicCode(app, "Overlap") }
        assertTrue(result.ownership)
        assertEquals("ovt-item", File(folder, StoreLaunch.EPIC_OWNERSHIP).readText())
        assertEquals("other", inFlight.readText())
        assertEquals(listOf(inFlight.name), ownershipTemps(folder))
    }

    @Test fun noOwnershipTokenWithoutACodeOrCatalogIds() {
        val failed = epicInstall("NoCode")
        val noCode = FakeEpic(requires = true, code = null)
        withEpic(noCode) { assertFalse(StoreLaunch.epicCode(app, "NoCode").written) }
        assertFalse(File(failed, StoreLaunch.EPIC_OWNERSHIP).exists())
        assertTrue(noCode.asked.isEmpty())

        val bare = epicInstall("NoIds", extra = emptyMap())
        val backend = FakeEpic(requires = true)
        withEpic(backend) { assertTrue(StoreLaunch.epicCode(app, "NoIds").written) }
        assertFalse(File(bare, StoreLaunch.EPIC_OWNERSHIP).exists())
        assertTrue(backend.asked.isEmpty())
    }

    @Test fun aMissingExecutableDoesNotBecomeALaunchTarget() {
        val folder = install()
        File(folder, "FSD/Binaries/WinGDK/FSD.exe").delete()
        assertNull(StoreLaunch.installedGame(app, Store.XBOX, "9NHFVWX1V7QJ"))
    }
}
