package com.droiddeck.launcher.stores

import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StoreInstallRootTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun resetStoragePreferences() {
        SessionPrefs.setDefaultStorageFolder(app, "", "")
        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_ASK)
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
    }

    @Test fun theDefaultRootIsInternalWhateverTheSteamLibrarySettingSays() {
        val card = File(app.filesDir, "fake-card/steam").apply { mkdirs() }
        SessionPrefs.setGameStorage(app, card.path, "Card")
        assertEquals(File(LinuxRuntime.rootDir(app), "root/Games/Stores").absolutePath, StoreInstallRoot.installRoot(app).absolutePath)
        assertTrue(StoreInstallRoot.roots(app).any { it.absolutePath == File(card, "Games").absolutePath })
        assertFalse(StoreInstallRoot.targets(app).first().removable)
    }

    @Test fun defaultStoragePicksTheInternalOrTheConfiguredExternalTarget() {
        val library = File(app.filesDir, "default-card/steam").apply { mkdirs() }
        SessionPrefs.setGameStorage(app, library.path, "Card")
        val external = File(library, "Games")

        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_INTERNAL)
        assertEquals(StoreInstallRoot.internalRoot(app).absolutePath, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)

        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_EXTERNAL)
        assertEquals(external.absolutePath, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)

        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_ASK)
        assertNull(StoreInstallRoot.defaultTarget(app))

        SessionPrefs.setDefaultStorage(app, "bogus")
        assertEquals(SessionPrefs.DEFAULT_STORAGE_ASK, SessionPrefs.defaultStorage(app))
    }

    @Test fun defaultExternalStorageFallsBackToInternalWhenNoCardIsPresent() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_EXTERNAL)
        assertEquals(StoreInstallRoot.internalRoot(app).absolutePath, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)
    }

    @Test fun aChosenFolderIsUsedForDefaultExternalStorage() {
        val folder = File(app.filesDir, "usb/SSD").apply { mkdirs() }
        assertNull(StoreInstallRoot.prepareDefaultFolder(app, folder))
        val root = File(folder, "Games")
        assertTrue(root.isDirectory)
        SessionPrefs.setDefaultStorageFolder(app, folder.path, "SSD")
        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_EXTERNAL)

        assertEquals(root.absolutePath, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)
        assertTrue(StoreInstallRoot.targets(app).any { it.root.absolutePath == root.absolutePath && it.folder })
        assertTrue(StoreInstallRoot.roots(app).any { it.absolutePath == root.absolutePath })
        assertTrue(StoreInstallRoot.externalRoots(app).any { it.first.absolutePath == root.absolutePath })
        assertFalse(File(root, ".droiddeck-write-probe").exists())
    }

    @Test fun aDisconnectedChosenFolderFallsBackToInternalUntilItIsBack() {
        val card = File(app.filesDir, "card/steam").apply { mkdirs() }
        SessionPrefs.setGameStorage(app, card.path, "Card")
        val folder = File(app.filesDir, "usb/SSD").apply { mkdirs() }
        SessionPrefs.setDefaultStorageFolder(app, folder.path, "SSD")
        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_EXTERNAL)
        assertNotNull(StoreInstallRoot.defaultTarget(app))

        assertTrue(folder.delete())
        assertEquals(StoreInstallRoot.internalRoot(app).absolutePath, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)
        assertEquals(File(card, "Games").absolutePath, StoreInstallRoot.detectedExternalTarget(app)?.root?.absolutePath)

        assertTrue(folder.mkdirs())
        assertEquals(File(folder, "Games").absolutePath, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)
    }

    @Test fun filesOnAChosenFolderAreMappedIntoTheGuest() {
        val folder = File(app.filesDir, "usb/SSD").apply { mkdirs() }
        SessionPrefs.setDefaultStorageFolder(app, folder.path, "SSD")
        val game = File(folder, "Games/GOG/Test/game.exe").apply {
            parentFile?.mkdirs()
            writeText("MZ")
        }

        val guest = StoreInstallRoot.externalGuestPath(app, game)
        assertNotNull(guest)
        assertTrue(guest!!.startsWith(StoreInstallRoot.GUEST_EXTERNAL + "/"))
        assertTrue(guest.endsWith("/GOG/Test/game.exe"))
    }

    @Test fun theSteamLibraryFolderIsOfferedAsAnInstallTarget() {
        val library = File(app.filesDir, "Documents/Games").apply { mkdirs() }
        SessionPrefs.setGameStorage(app, library.path, "Games")
        val targets = StoreInstallRoot.targets(app)
        assertEquals(2, targets.size)
        assertEquals(File(library, "Games").absolutePath, targets.last().root.absolutePath)
        assertTrue(targets.last().folder)
        assertTrue(targets.last().label.startsWith("Games"))
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        assertEquals(1, StoreInstallRoot.targets(app).size)
    }

    @Test fun externalStoreInstallPathsMapIntoTheirGuestMountWithoutPrefixCollisions() {
        val cardRoot = File(app.filesDir, "card/Games").apply { mkdirs() }
        val guestRoot = "/mnt/droiddeck-stores/card"
        val roots = listOf(cardRoot to guestRoot)

        assertEquals("$guestRoot/Stores/Xbox/Doom", StoreInstallRoot.externalGuestPath(
            File(cardRoot, "Stores/Xbox/Doom"), roots))
        assertEquals(null, StoreInstallRoot.externalGuestPath(
            File(cardRoot.parentFile, "Games-old/Stores/Xbox/Doom"), roots))
    }

    @Test fun xodusMapsTheSelectedSteamLibraryOnAnExternalVolume() {
        val library = File(app.filesDir, "card/steam").apply { mkdirs() }
        val storeRoot = File(library, "Games").apply { mkdirs() }
        SessionPrefs.setGameStorage(app, library.path, "Card")

        val xodusRoot = StoreInstallRoot.externalRootsForXodus(app).single { it.first.absolutePath == storeRoot.absolutePath }
        val gameFolder = File(storeRoot, "Xbox/Doom")
        assertEquals("${xodusRoot.second}/Xbox/Doom", StoreInstallRoot.guestPathForXodus(app, gameFolder))

        val bindSpecs = StoreInstallRoot.externalBindSpecsForXodus(app)
        assertTrue(bindSpecs.contains("${storeRoot.path}:${xodusRoot.second}"))
        assertTrue(File(LinuxRuntime.rootDir(app), xodusRoot.second.removePrefix("/")).isDirectory)
    }

    @Test fun xodusRootsKeepEveryOtherStoreRootAtTheSameGuestPath() {
        val card = File(app.filesDir, "card2").apply { mkdirs() }
        val library = File(app.filesDir, "card/steam").apply { mkdirs() }
        File(library, "Games").mkdirs()
        SessionPrefs.setDefaultStorageFolder(app, card.path, "Card 2")
        SessionPrefs.setGameStorage(app, library.path, "Card")

        val xodus = StoreInstallRoot.externalRootsForXodus(app)
        assertTrue(xodus.containsAll(StoreInstallRoot.externalRoots(app)))
        assertTrue(xodus.any { it.first.absolutePath == File(library, "Games").absolutePath })
    }

    @Test fun theSteamLibraryGetsItsOwnGuestPathWhenItSharesACardWithAnotherStoreRoot() {
        val card = File(app.filesDir, "same-card/Games")
        val library = File(app.filesDir, "same-card/steam/Games")
        val base = "/mnt/droiddeck-stores/ABCD-1234"

        val roots = StoreInstallRoot.withSelectedLibrary(listOf(card to base), library, base)
        assertEquals(2, roots.map { it.second }.distinct().size)
        assertEquals(base, roots.single { it.first == card }.second)
        assertTrue(roots.single { it.first == library }.second.startsWith("$base-"))
        assertEquals("${roots.single { it.first == library }.second}/Xbox/Doom",
            StoreInstallRoot.externalGuestPath(File(library, "Xbox/Doom"), roots))
        assertEquals(roots, StoreInstallRoot.withSelectedLibrary(roots, library, base))
    }

    @Test fun theSessionMountsOnlyTheXboxFolderOfTheSteamLibraryASecondTime() {
        val other = File(app.filesDir, "other-card/Games")
        val library = File(app.filesDir, "library/steam/Games").apply { mkdirs() }
        val own = listOf(other to "/mnt/droiddeck-stores/OTHER")
        val all = StoreInstallRoot.withSelectedLibrary(own, library, "/mnt/droiddeck-stores/ABCD-1234")

        val mounted = StoreInstallRoot.sessionRoots(own, all)

        assertEquals(own + (File(library, "Xbox") to "/mnt/droiddeck-stores/ABCD-1234/Xbox"), mounted)
        assertTrue(File(library, "Xbox").isDirectory)
        assertEquals(null, StoreInstallRoot.externalGuestPath(File(library, "Epic/Game/game.exe"), mounted))
        assertEquals(StoreInstallRoot.externalGuestPath(File(library, "Xbox/Doom"), all),
            StoreInstallRoot.externalGuestPath(File(library, "Xbox/Doom"), mounted))
    }

    @Test fun externalStoreBindsCreateGuestTargetsAndSkipUnavailableVolumes() {
        val host = File(app.filesDir, "card/Games").apply { mkdirs() }
        val guestRoot = "/mnt/droiddeck-stores/card"
        val guestFs = File(app.filesDir, "linuxfs").apply { mkdirs() }
        val missing = File(app.filesDir, "missing/Games")

        assertEquals(listOf("${host.path}:$guestRoot"), StoreInstallRoot.externalBindSpecs(
            listOf(host to guestRoot, missing to "/mnt/droiddeck-stores/missing"), guestFs))
        assertTrue(File(guestFs, "mnt/droiddeck-stores/card").isDirectory)
        assertFalse(File(guestFs, "mnt/droiddeck-stores/missing").exists())
    }

    @Test fun anExistingInstallWinsOverAFreshFolderUnderTheChosenRoot() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val existing = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.GOG), "Old Name").apply { mkdirs() }
        StoreGameSidecar(Store.GOG, "42", "New Name", "game.exe").write(existing)
        val other = File(app.filesDir, "elsewhere/Games")
        assertEquals(existing.absolutePath, StoreInstallRoot.folderFor(app, Store.GOG, "42", "New Name", other).absolutePath)
        assertEquals(File(StoreInstallRoot.storeDir(other, Store.GOG), "Fresh").absolutePath, StoreInstallRoot.folderFor(app, Store.GOG, "7", "Fresh", other).absolutePath)
    }

    @Test fun aFolderLeftWithoutASidecarIsAnUnfinishedInstallAndIsResumedInPlace() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val epic = StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), Store.EPIC)
        val half = File(epic, StoreInstallRoot.folderName("Metalstorm", "abc")).apply { mkdirs() }
        File(half, ".chunks").mkdirs()
        File(half, "Metalstorm.exe").writeText("MZ")
        assertFalse(StoreInstallRoot.isFinished(half))
        assertTrue(StoreInstallRoot.unfinished(app).any { it.store == Store.EPIC && it.id == null && it.folder.absolutePath == half.absolutePath })
        assertEquals(half.absolutePath, StoreInstallRoot.folderFor(app, Store.EPIC, "abc", "Metalstorm", File(app.filesDir, "card/Games")).absolutePath)
        StoreInstalls.begin(half, Store.EPIC, "abc", "Metalstorm", null, null)
        assertTrue(StoreInstallRoot.unfinished(app).any { it.id == "abc" })
        StoreGameSidecar(Store.EPIC, "abc", "Metalstorm", "Metalstorm.exe").write(half)
        assertTrue(StoreInstallRoot.isFinished(half))
        assertTrue(StoreInstallRoot.unfinished(app).none { it.folder.absolutePath == half.absolutePath })
    }

    @Test fun twoGamesWithOneTitleNeverShareAFolder() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val root = StoreInstallRoot.internalRoot(app)
        for (state in listOf(StoreGameSidecar.STATE_INSTALLED, StoreGameSidecar.STATE_UPDATING)) {
            val first = File(StoreInstallRoot.storeDir(root, Store.UBISOFT), "Twin")
            StoreGameSidecar(Store.UBISOFT, "1", "Twin", "twin.exe", state = state).write(first)
            assertEquals(first.absolutePath, StoreInstallRoot.folderFor(app, Store.UBISOFT, "1", "Twin", root).absolutePath)
            val second = StoreInstallRoot.folderFor(app, Store.UBISOFT, "2", "Twin", root)
            assertEquals(File(first.parentFile, "Twin 2").absolutePath, second.absolutePath)
            StoreInstalls.begin(second, Store.UBISOFT, "2", "Twin", null, null)
            assertEquals(second.absolutePath, StoreInstallRoot.folderFor(app, Store.UBISOFT, "2", "Twin", root).absolutePath)
            assertEquals("1", StoreGameSidecar.read(first)!!.id)
        }
    }

    @Test fun aFolderNamedAfterAnotherGameIsNeverReused() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val root = StoreInstallRoot.internalRoot(app)
        val dir = StoreInstallRoot.storeDir(root, Store.ROCKSTAR)
        StoreGameSidecar(Store.ROCKSTAR, "1", "Pair", "pair.exe").write(File(dir, "Pair"))
        StoreInstalls.begin(File(dir, "Pair 2"), Store.ROCKSTAR, "3", "Pair 2", null, null)
        assertEquals(File(dir, "Pair 2 (2)").absolutePath, StoreInstallRoot.folderFor(app, Store.ROCKSTAR, "2", "Pair", root).absolutePath)
        assertEquals(File(dir, "Pair 2").absolutePath, StoreInstallRoot.folderFor(app, Store.ROCKSTAR, "3", "Pair 2", root).absolutePath)
    }

    @Test fun aJobNeverTakesOverTheRecordOfAnotherGame() {
        val folder = File(app.filesDir, "taken").apply { mkdirs() }
        for (state in listOf(StoreGameSidecar.STATE_INSTALLED, StoreGameSidecar.STATE_UPDATING, StoreGameSidecar.STATE_INSTALLING)) {
            StoreGameSidecar(Store.UBISOFT, "1", "Twin", "twin.exe", state = state).write(folder)
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { StoreInstalls.beginOwn(folder, Store.UBISOFT, "2", "Twin", null, null) }
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { StoreInstalls.markOwnUpdating(folder, Store.UBISOFT, "2") }
            assertFalse(StoreInstalls.isOwn(folder, Store.UBISOFT, "2"))
            assertEquals("1", StoreGameSidecar.read(folder)!!.id)
            assertEquals(state, StoreGameSidecar.read(folder)!!.state)
        }
        StoreInstalls.beginOwn(folder, Store.UBISOFT, "1", "Twin", null, null)
        StoreInstalls.markOwnUpdating(folder, Store.UBISOFT, "1")
        assertTrue(StoreInstalls.isOwn(folder, Store.UBISOFT, "1"))
    }

    @Test fun twoJobsWithOneTitleClaimTheirOwnFoldersAndDiscardOnlyThose() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val root = StoreInstallRoot.internalRoot(app)
        val dir = StoreInstallRoot.storeDir(root, Store.UBISOFT)
        fun job(id: String) = StoreJobFolder(app, CatalogItem(Store.UBISOFT, id, "Double", imageUrl = null), root)
        fun discarded(job: StoreJobFolder) = StoreInstalls.collectingDiscards { job.discard() }.onEach { it.join() }.size
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val jobs = listOf(job("1"), job("2"))
        val folders = try {
            jobs.map { pool.submit<File?> { it.claim { false } } }.map { it.get()!! }
        } finally {
            pool.shutdown()
        }
        assertEquals(2, folders.map { it.absolutePath }.toSet().size)
        assertEquals(listOf("1", "2"), folders.map { StoreGameSidecar.read(it)!!.id })

        val stranger = File(dir, "Double 3").apply { mkdirs() }
        assertEquals(null, job("3").claim { true })
        assertEquals(0, discarded(job("3")))
        assertTrue(stranger.isDirectory)

        assertEquals(1, discarded(job("1")))
        assertFalse(folders[0].exists())
        assertTrue(folders[1].isDirectory)
        assertEquals(1, discarded(jobs[1]))
        assertFalse(folders[1].exists())
    }

    @Test fun aCancelledJobIsCleanedUpOnceItsWritersAreDoneAndItsFolderStaysTakenUntilThen() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val root = StoreInstallRoot.internalRoot(app)
        fun job(id: String) = StoreJobFolder(app, CatalogItem(Store.ROCKSTAR, id, "Busy", imageUrl = null), root)
        val first = job("1")
        lateinit var folder: File
        lateinit var cleanup: List<Thread>
        first.whileWriting {
            folder = first.claim { false }!!
            cleanup = StoreInstalls.collectingDiscards { first.discard() }
            cleanup.single().join(200)
            assertTrue(cleanup.single().isAlive)
            assertTrue(folder.isDirectory)
            assertTrue(StoreGameSidecar.file(folder).delete())
            assertEquals("Busy 2", job("2").claim { false }!!.name)
            StoreInstalls.beginOwn(folder, Store.ROCKSTAR, "1", "Busy", null, null)
            File(folder, "late").writeText("x")
        }
        cleanup.single().join()
        assertFalse(folder.exists())
    }

    @Test fun aJobFindsItsFolderUnderTheRootItWasGiven() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val earlier = File(app.filesDir, "earlier-root")
        val folder = File(StoreInstallRoot.storeDir(earlier, Store.UBISOFT), "Moved").apply { mkdirs() }
        StoreInstalls.beginOwn(folder, Store.UBISOFT, "9", "Moved", null, null)
        val job = StoreJobFolder(app, CatalogItem(Store.UBISOFT, "9", "Moved", imageUrl = null), earlier)
        StoreInstalls.collectingDiscards { job.discard() }.single().join()
        assertFalse(folder.exists())
    }

    @Test fun clearingAJobLeavesAnotherCopyOfItsGameAlone() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val item = CatalogItem(Store.ROCKSTAR, "7", "Copied", imageUrl = null)
        val chosen = File(app.filesDir, "chosen-root")
        fun copy(root: File) = File(StoreInstallRoot.storeDir(root, Store.ROCKSTAR), "Copied").apply { mkdirs(); StoreInstalls.beginOwn(this, item.store, item.id, item.title, null, null) }
        fun clear(place: StoreJobFolder) = StoreInstalls.collectingDiscards {
            com.droiddeck.launcher.stores.rockstar.RockstarInstaller(app, item, place).cancel(deleteFiles = true)
        }.single().join()

        val place = StoreJobFolder(app, item, chosen)
        val claimed = place.claim { false }!!
        val other = copy(if (claimed.startsWith(chosen)) StoreInstallRoot.internalRoot(app) else chosen)
        clear(place)
        assertFalse(claimed.exists())
        assertTrue(other.isDirectory)

        val (own, elsewhere) = copy(chosen) to copy(StoreInstallRoot.internalRoot(app))
        clear(StoreJobFolder(app, item, chosen))
        assertFalse(own.exists())
        assertTrue(elsewhere.isDirectory)
    }

    @Test fun aFolderWithAnUnreadableRecordIsLeftAlone() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val root = StoreInstallRoot.internalRoot(app)
        val folder = File(StoreInstallRoot.storeDir(root, Store.UBISOFT), "Torn").apply { mkdirs() }
        val record = StoreGameSidecar.file(folder).apply { writeText("{") }
        assertFalse(StoreInstalls.isOwn(folder, Store.UBISOFT, "1"))
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { StoreInstalls.beginOwn(folder, Store.UBISOFT, "1", "Torn", null, null) }
        val job = StoreJobFolder(app, CatalogItem(Store.UBISOFT, "1", "Torn", imageUrl = null), root)
        assertEquals(File(folder.parentFile, "Torn 1").absolutePath, job.claim { false }!!.absolutePath)
        assertEquals("{", record.readText())
    }

    @Test fun anUpdateStopsWhenTheInstallRecordCannotBeRead() {
        val folder = File(app.filesDir, "unreadable").apply { mkdirs() }
        StoreInstalls.markUpdating(folder)
        assertFalse(StoreGameSidecar.file(folder).exists())
        StoreGameSidecar.file(folder).writeText("{")
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { StoreInstalls.markUpdating(folder) }
        assertEquals("{", StoreGameSidecar.file(folder).readText())
    }

    @Test fun aGameBeingUpdatedIsNotAnUnfinishedInstallForAnyStore() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        for (store in listOf(Store.EPIC, Store.ITCH, Store.XBOX, Store.AMAZON)) {
            val folder = File(StoreInstallRoot.storeDir(StoreInstallRoot.internalRoot(app), store), StoreInstallRoot.folderName("Updating", "u1")).apply { mkdirs() }
            StoreGameSidecar(store, "u1", "Updating", "Updating.exe", state = StoreGameSidecar.STATE_UPDATING).write(folder)
            assertTrue(StoreInstallRoot.unfinished(app).none { it.folder.absolutePath == folder.absolutePath })
        }
    }

    @Test fun theScratchCacheIsPrivateAndNamedSafely() {
        val dir = StoreInstallRoot.scratchDir(app, Store.EPIC, "a/b:c")
        assertTrue(dir.absolutePath.startsWith(app.cacheDir.absolutePath))
        assertEquals("a_b_c", dir.name)
    }

    @Test fun estimatedBytesNeededUsesKnownInstallSizeForAllStores() {
        val item = CatalogItem(Store.EPIC, "game1", "Game 1", imageUrl = null, owned = true, sizeBytes = 10_000_000L)
        assertEquals(10_000_000L, StoreInstallRoot.estimatedBytesNeeded(item))

        val gogItem = CatalogItem(Store.GOG, "game2", "Game 2", imageUrl = null, owned = true, sizeBytes = 10_000_000L)
        assertEquals(10_000_000L, StoreInstallRoot.estimatedBytesNeeded(gogItem))
    }

    @Test fun checkStorageReportsEnoughWhenSpaceIsUnknownOrAvailable() {
        val zeroItem = CatalogItem(Store.EPIC, "game1", "Game 1", imageUrl = null, owned = true, sizeBytes = 0L)
        val check = StoreInstallRoot.checkStorage(app, zeroItem, StoreInstallRoot.internalRoot(app))
        assertTrue(check.enough)
    }

    @Test fun availableBytesUsesNearestExistingAncestorWithoutCreatingDirectories() {
        val existing = File(app.filesDir, "storage-probe").apply { mkdirs() }
        val missing = File(existing, "not-created/another-level/game")
        ShadowStatFs.registerStats(existing.path, 1024, 100, 100)

        assertTrue(StoreInstallRoot.availableBytes(missing) > 0L)
        assertFalse(File(existing, "not-created").exists())
    }

    @Test fun epicDefersFullSizeChecksToItsManifestDeltaForResume() {
        val item = CatalogItem(Store.EPIC, "large", "Large", imageUrl = null, owned = true, sizeBytes = Long.MAX_VALUE)
        val check = StoreInstallRoot.checkStorage(app, item, StoreInstallRoot.internalRoot(app))
        assertTrue(check.enough)
        assertEquals(Long.MAX_VALUE, check.requiredBytes)
    }

    @Test fun gogAndAmazonResumeChecksUseTheExistingVolumeAndDeferRemainingWork() {
        val card = File(app.filesDir, "resume-card").apply { mkdirs() }
        SessionPrefs.setGameStorage(app, card.path, "Card")
        for (store in listOf(Store.GOG, Store.AMAZON)) {
            val item = CatalogItem(store, "resume-${store.id}", "Partial ${store.id}", imageUrl = null, sizeBytes = Long.MAX_VALUE)
            val folder = File(StoreInstallRoot.storeDir(File(card, "Games"), store), StoreInstallRoot.folderName(item.title, item.id)).apply { mkdirs() }
            StoreInstalls.begin(folder, store, item.id, item.title, null, null)
            val check = StoreInstallRoot.checkStorage(app, item, StoreInstallRoot.internalRoot(app))
            assertTrue(check.enough)
            assertEquals(StoreInstallRoot.availableBytes(folder), check.availableBytes)
            assertEquals(folder, StoreInstallRoot.folderFor(app, store, item.id, item.title))
        }
    }

    @Test fun freshGogAndAmazonStillRejectInsufficientCatalogSpace() {
        StoreInstallRoot.internalRoot(app).mkdirs()
        ShadowStatFs.registerStats(StoreInstallRoot.internalRoot(app).path, 1024, 100, 100)
        for (store in listOf(Store.GOG, Store.AMAZON)) {
            val item = CatalogItem(store, "too-large-${store.id}", "Too large ${store.id}", imageUrl = null, sizeBytes = Long.MAX_VALUE)
            assertFalse(StoreInstallRoot.checkStorage(app, item, StoreInstallRoot.internalRoot(app)).enough)
        }
    }

    @Test fun measuredZeroRejectsFreshGogAndAmazonRatherThanBeingUnknown() {
        val root = File(app.filesDir, "zero-space").apply { mkdirs() }
        ShadowStatFs.registerStats(root.path, 1024, 0, 0)
        val missing = File(root, "not-created/game")
        assertEquals(0L, StoreInstallRoot.availableBytes(missing))
        assertFalse(File(root, "not-created").exists())
        for (store in listOf(Store.GOG, Store.AMAZON)) {
            val item = CatalogItem(store, "zero-${store.id}", "Zero ${store.id}", imageUrl = null, sizeBytes = 1L)
            val check = StoreInstallRoot.checkStorage(app, item, missing)
            assertFalse(check.enough)
            assertEquals(0L, check.availableBytes)
        }
    }

    @Test fun failedProbesAreUnknownAndDoNotCreateOrWriteToTargets() {
        val root = File(app.filesDir, "read-only-probe").apply { mkdirs() }
        val missing = File(root, "not-created/game")
        val fail: (File) -> Long = { throw java.io.IOException("unavailable") }
        assertEquals(-1L, StoreInstallRoot.probeAvailableBytes(missing, fail, fail))
        assertEquals(-1L, StoreInstallRoot.probeAvailableBytes(missing, fail, { 0L }))
        assertEquals(42L, StoreInstallRoot.probeAvailableBytes(missing, fail, { 42L }))
        assertEquals(0L, StoreInstallRoot.probeAvailableBytes(missing, { 0L }, fail))
        assertFalse(File(root, "not-created").exists())
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertFalse(StoreInstallRoot.insufficientSpace(1L, -1L))
        assertTrue(StoreInstallRoot.insufficientSpace(1L, 0L))
        assertFalse(StoreInstallRoot.insufficientSpace(1L, 1L))
        assertFalse(StoreInstallRoot.insufficientSpace(0L, 0L))
    }

    @Test fun itchKeepsTheFolderItsGamesWereInstalledInWhateverItsDisplayName() {
        assertEquals("itch", StoreInstallRoot.storeDir(File("/games"), Store.ITCH).name)
        assertEquals("Game Jolt", StoreInstallRoot.storeDir(File("/games"), Store.GAMEJOLT).name)
    }

    @Test fun anUnpluggedLibraryDriveSendsInstallsToInternalUntilItIsBack() {
        val files = File(app.filesDir, "usb-drive/files")
        val library = File(files, "steam")
        SessionPrefs.setGameStorage(app, library.path, "USB drive")
        SessionPrefs.setDefaultStorage(app, SessionPrefs.DEFAULT_STORAGE_EXTERNAL)
        val internal = StoreInstallRoot.internalRoot(app).absolutePath

        assertEquals(internal, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)
        assertEquals(listOf(internal), StoreInstallRoot.targets(app).map { it.root.absolutePath })
        assertNull(StoreInstallRoot.libraryRoot(app))

        library.mkdirs()
        assertEquals(File(library, "Games").absolutePath, StoreInstallRoot.defaultTarget(app)?.root?.absolutePath)
        assertEquals(File(library, "Games").absolutePath, StoreInstallRoot.libraryRoot(app)?.absolutePath)
    }
}
