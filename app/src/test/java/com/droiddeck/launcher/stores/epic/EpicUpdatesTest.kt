package com.droiddeck.launcher.stores.epic

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows
import java.io.File

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = android.app.Application::class)
class EpicUpdatesTest {
    @After fun reset() {
        EpicUpdates.clear()
        EpicLibrary.forget(ApplicationProvider.getApplicationContext())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun aDifferentBuildVersionIsAnUpdate() {
        val update = EpicUpdates.evaluate("1.3.0-abcdef", "1.2.0.4-8b4d44f-win")!!
        assertEquals("1.3.0-abcdef", update.buildVersion)
    }

    @Test fun theSameBuildVersionIsCurrent() {
        assertNull(EpicUpdates.evaluate("1.2.0.4-8b4d44f-win", "1.2.0.4-8b4d44f-win"))
    }

    @Test fun anUnknownLiveBuildIsNeverAnUpdate() {
        assertNull(EpicUpdates.evaluate("", "1.2.0.4-8b4d44f-win"))
    }

    @Test fun anUnknownInstalledVersionIsNeverAnUpdate() {
        assertNull(EpicUpdates.evaluate("1.3.0-abcdef", ""))
    }

    @Test fun clearDuringAnInFlightCheckDoesNotThrottleTheNextSession() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidecar = StoreGameSidecar(
            Store.EPIC, "app1", "App", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val game = InstalledStoreGame(sidecar, File("/tmp/epic-test"))
        var calls = 0
        val stale = EpicUpdates.checkOneReserved(
            ctx, game, force = false, nowMs = 1_000_000_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { sidecar },
        ) { _, _, _, _ ->
            calls++
            EpicUpdates.clear()
            JSONObject().put("buildVersion", "2.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(stale)
        assertNull(EpicUpdates.available[game.key])

        val fresh = EpicUpdates.checkOneReserved(
            ctx, game, force = false, nowMs = 1_000_001_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { sidecar },
        ) { _, _, _, _ ->
            calls++
            JSONObject().put("buildVersion", "2.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fresh)
        assertEquals(2, calls)
        assertEquals("2.0.0", EpicUpdates.available[game.key]?.buildVersion)
    }

    @Test fun aCompletedUpdateIsNotMarkedInterrupted() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val stale = StoreGameSidecar(
            Store.EPIC, "app2", "App2", "app.exe",
            installVersion = "1.0.0",
            state = StoreGameSidecar.STATE_UPDATING,
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val completed = StoreGameSidecar(
            Store.EPIC, "app2", "App2", "app.exe",
            installVersion = "2.0.0",
            state = StoreGameSidecar.STATE_INSTALLED,
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val game = InstalledStoreGame(stale, File("/tmp/epic-test-2"))
        EpicUpdates.checkOneReserved(
            ctx, game, force = false, nowMs = 1_000_000_000L,
            isLoggedIn = { true },
            currentSidecar = { completed },
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(EpicUpdates.available[game.key])
    }

    @Test fun checkOneContainsExceptionsAndReleasesInFlight() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidecar = StoreGameSidecar(
            Store.EPIC, "app3", "App3", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val game = InstalledStoreGame(sidecar, File("/tmp/epic-test-3"))
        assertFalse(EpicUpdates.checkOne(ctx, game, false) { _, _, _ -> throw java.io.IOException("disk full") })
        assertTrue(EpicUpdates.checkOne(ctx, game, false) { _, _, _ -> true })
    }

    @Test fun bulkCheckCoalescesRequestsThatArriveDuringARun() {
        assertTrue(EpicUpdates.tryStartOrQueueBulk(false))
        val passes = mutableListOf<Boolean>()
        EpicUpdates.runBulkLoop(false) { force ->
            passes.add(force)
            if (passes.size == 1) {
                assertFalse(EpicUpdates.tryStartOrQueueBulk(false))
                assertFalse(EpicUpdates.tryStartOrQueueBulk(true))
            }
        }
        assertEquals(listOf(false, true), passes)
        assertTrue(EpicUpdates.tryStartOrQueueBulk(false))
        EpicUpdates.runBulkLoop(false) {}
    }

    @Test fun aStaleInstalledVersionResultDoesNotThrottleTheUpdatedVersion() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val v1 = StoreGameSidecar(
            Store.EPIC, "app4", "App4", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val v2 = v1.copy(installVersion = "2.0.0")
        val oldGame = InstalledStoreGame(v1, File("/tmp/epic-test-4"))
        val newGame = InstalledStoreGame(v2, File("/tmp/epic-test-4"))
        var current = v1
        var calls = 0

        val stale = EpicUpdates.checkOneReserved(
            ctx, oldGame, force = false, nowMs = 1_000_000_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { current },
        ) { _, _, _, _ ->
            calls++
            current = v2
            JSONObject().put("buildVersion", "2.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(EpicUpdates.available[oldGame.key])
        // `stale` returns whether the old snapshot was behind `2.0.0`, without throttling `2.0.0`.
        assertTrue(stale)

        val fresh = EpicUpdates.checkOneReserved(
            ctx, newGame, force = false, nowMs = 1_000_001_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { current },
        ) { _, _, _, _ ->
            calls++
            JSONObject().put("buildVersion", "3.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fresh)
        assertEquals(2, calls)
        assertEquals("3.0.0", EpicUpdates.available[newGame.key]?.buildVersion)
    }

    @Test fun signingOutDuringTheGapSendsNoManifestRequest() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidecar = StoreGameSidecar(
            Store.EPIC, "app5", "App5", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        var calls = 0

        val result = EpicUpdates.checkOneReserved(
            ctx, InstalledStoreGame(sidecar, File("/tmp/epic-test-5")), force = false,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { sidecar },
            beforeFetch = { EpicUpdates.clear() },
        ) { _, _, _, _ ->
            calls++
            JSONObject().put("buildVersion", "2.0.0")
        }

        assertFalse(result)
        assertEquals(0, calls)
    }

    @Test fun checkGamesSleepsOnlyBetweenActualManifestFetches() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val cached = InstalledStoreGame(
            StoreGameSidecar(
                Store.EPIC, "cached", "Cached", "app.exe",
                installVersion = "1.0.0",
                extra = mapOf("namespace" to "ns", "catalogItemId" to "cat1"),
            ),
            File("/tmp/epic-cached"),
        )
        val uncached1 = InstalledStoreGame(
            StoreGameSidecar(
                Store.EPIC, "uncached1", "Uncached1", "app.exe",
                installVersion = "1.0.0",
                extra = mapOf("namespace" to "ns", "catalogItemId" to "cat2"),
            ),
            File("/tmp/epic-uncached1"),
        )
        val uncached2 = InstalledStoreGame(
            StoreGameSidecar(
                Store.EPIC, "uncached2", "Uncached2", "app.exe",
                installVersion = "1.0.0",
                extra = mapOf("namespace" to "ns", "catalogItemId" to "cat3"),
            ),
            File("/tmp/epic-uncached2"),
        )

        var sleeps = 0
        var fetches = 0
        val found = EpicUpdates.checkGames(ctx, listOf(cached, uncached1, cached, uncached2), false, sleepGap = { sleeps++ }) { game, beforeFetch ->
            if (game.sidecar.id == "cached") return@checkGames false
            beforeFetch()
            fetches++
            true
        }
        assertEquals(2, found)
        assertEquals(2, fetches)
        assertEquals(1, sleeps)
    }

    @Test fun itemForStartFallsBackToSidecarWhenCachedIdentifiersAreIncomplete() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidecar = StoreGameSidecar(
            Store.EPIC, "app5", "App5", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "side-ns", "catalogItemId" to "side-cat"),
        )
        EpicPrefs.get(ctx).edit().putString(
            EpicLibrary.KEY_CACHE,
            EpicLibrary.toCacheJson(listOf(EpicGame("app5", "", "cached-cat", "Cached Title"))),
        ).commit()

        val fallback = EpicUpdates.itemForStart(ctx, sidecar)
        assertEquals("side-ns", fallback.extra["namespace"])
        assertEquals("side-cat", fallback.extra["catalogItemId"])

        EpicPrefs.get(ctx).edit().putString(
            EpicLibrary.KEY_CACHE,
            EpicLibrary.toCacheJson(listOf(EpicGame("app5", "cached-ns", "cached-cat", "Cached Title"))),
        ).commit()

        val fromCache = EpicUpdates.itemForStart(ctx, sidecar)
        assertEquals("cached-ns", fromCache.extra["namespace"])
        assertEquals("cached-cat", fromCache.extra["catalogItemId"])
    }

    @Test fun checkOneQueuesAndRunsPendingRecheckAfterInFlightFinishes() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidecar = StoreGameSidecar(
            Store.EPIC, "app6", "App6", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val game = InstalledStoreGame(sidecar, File("/tmp/epic-test-6"))
        val enteredFirst = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        val seen = mutableListOf<Boolean>()

        val first = Thread {
            EpicUpdates.checkOne(ctx, game, false) { _, _, force ->
                seen.add(force)
                if (seen.size == 1) {
                    enteredFirst.countDown()
                    assertTrue(releaseFirst.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                true
            }
        }
        first.start()
        assertTrue(enteredFirst.await(5, java.util.concurrent.TimeUnit.SECONDS))

        assertFalse(EpicUpdates.checkOne(ctx, game, false) { _, _, _ -> true })
        assertFalse(EpicUpdates.checkOne(ctx, game, true) { _, _, _ -> true })
        releaseFirst.countDown()
        first.join(5_000)

        assertEquals(listOf(false, true), seen)
    }

    @Test fun invalidateDuringInFlightCheckDiscardsAvailableAndThrottle() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val sidecar = StoreGameSidecar(
            Store.EPIC, "app7", "App7", "app.exe",
            installVersion = "1.0.0",
            extra = mapOf("namespace" to "ns", "catalogItemId" to "cat"),
        )
        val game = InstalledStoreGame(sidecar, File("/tmp/epic-test-7"))
        var calls = 0

        val stale = EpicUpdates.checkOneReserved(
            ctx, game, force = false, nowMs = 1_000_000_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { sidecar },
        ) { _, _, _, _ ->
            calls++
            EpicUpdates.invalidate(game.key)
            JSONObject().put("buildVersion", "2.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(stale)
        assertNull(EpicUpdates.available[game.key])

        val fresh = EpicUpdates.checkOneReserved(
            ctx, game, force = false, nowMs = 1_000_001_000L,
            isLoggedIn = { true },
            accessToken = { "tok" },
            currentSidecar = { sidecar },
        ) { _, _, _, _ ->
            calls++
            JSONObject().put("buildVersion", "2.0.0")
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fresh)
        assertEquals(2, calls)
        assertEquals("2.0.0", EpicUpdates.available[game.key]?.buildVersion)
    }
}
