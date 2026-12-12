package com.droiddeck.launcher.stores.humble

import android.app.Application
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.CredentialCipher
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreAccounts
import com.droiddeck.launcher.stores.StoreLibraryCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = Application::class)
class HumbleLibrarySessionTest {
    private val app: Application = org.robolectric.RuntimeEnvironment.getApplication()
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
    private fun cached() = mutableMapOf("item" to HumbleLibrary.Cached(1L, emptyList(), "", ""))

    @Before fun setUp() {
        StoreAccounts.keys = CredentialCipher.KeyProvider { key }
        StoreAccounts.keystoreFailed = false
    }

    @After fun tearDown() {
        HumbleLibrary.beforeWrite = null
        HumbleLibrary.beforeForget = null
        HumbleAuth.clear(app)
        HumbleLibrary.clear(app)
        StoreLibraryCache.clear(app, Store.HUMBLE)
        StoreAccounts.keys = CredentialCipher.Keystore
        StoreAccounts.keystoreFailed = false
    }

    @Test fun aWriteFromAnEarlierSessionLandsNowhere() {
        val old = HumbleAuth.generation
        HumbleAuth.clear(app)
        HumbleLibrary.saveDetails(app, cached(), old)
        assertTrue(HumbleLibrary.loadDetails(app).isEmpty())
        HumbleLibrary.saveDetails(app, cached(), HumbleAuth.generation)
        assertEquals(setOf("item"), HumbleLibrary.loadDetails(app).keys)
    }

    @Test fun anotherAccountsSignInDuringAWriteLeavesNoneOfTheOldLibrary() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        val session = HumbleAuth.generation
        StoreLibraryCache.save(app, Store.HUMBLE, listOf(CatalogItem(Store.HUMBLE, "g", "Game", null, owned = true))) { true }
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val forgetting = CountDownLatch(1)
        HumbleLibrary.beforeWrite = { writing.countDown(); release.await(10, TimeUnit.SECONDS) }
        HumbleLibrary.beforeForget = { forgetting.countDown() }
        val oldWrite = Thread { HumbleLibrary.saveDetails(app, cached(), session) }
        val signIn = Thread { HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua") }
        try {
            oldWrite.start()
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            HumbleLibrary.beforeWrite = null
            signIn.start()
            assertTrue(forgetting.await(5, TimeUnit.SECONDS))
            val deadline = System.currentTimeMillis() + 5000
            while (signIn.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertEquals(Thread.State.BLOCKED, signIn.state)
        } finally {
            release.countDown()
            oldWrite.join(5000)
            signIn.join(5000)
        }
        assertFalse(oldWrite.isAlive)
        assertFalse(signIn.isAlive)
        assertTrue(HumbleLibrary.loadDetails(app).isEmpty())
        assertNull(StoreLibraryCache.load(app, Store.HUMBLE))
        HumbleLibrary.saveDetails(app, cached(), session)
        StoreLibraryCache.save(app, Store.HUMBLE, listOf(CatalogItem(Store.HUMBLE, "g", "Game", null))) { session == HumbleAuth.generation }
        assertTrue(HumbleLibrary.loadDetails(app).isEmpty())
        assertNull(StoreLibraryCache.load(app, Store.HUMBLE))
        assertEquals("b@example.com", HumbleAuth.email(app))
    }

    @Test fun aSyncMergeKeepsANewerRefresh() {
        val session = HumbleAuth.generation
        HumbleLibrary.saveDetails(app, mapOf("x" to HumbleLibrary.Cached(200L, emptyList(), "", "https://poster")), session)
        val merged = HumbleLibrary.mergeDetails(app, mapOf("x" to HumbleLibrary.Cached(100L, emptyList(), "", ""), "y" to HumbleLibrary.Cached(150L, emptyList(), "", "")), session)
        assertEquals(200L, merged.getValue("x").at)
        assertEquals("https://poster", HumbleLibrary.loadDetails(app).getValue("x").poster)
        assertEquals(setOf("x", "y"), HumbleLibrary.loadDetails(app).keys)
    }

    @Test fun onATimestampTieTheCachedRefreshIsKept() {
        val session = HumbleAuth.generation
        val linux = HumbleVariant("v", "k", "linux", listOf(HumbleFile("Download", 1, "new", "a.tar.gz")))
        HumbleLibrary.saveDetails(app, mapOf("x" to HumbleLibrary.Cached(100L, listOf(linux), "", "")), session)
        HumbleLibrary.mergeDetails(app, mapOf("x" to HumbleLibrary.Cached(100L, emptyList(), "", "")), session)
        assertEquals("new", HumbleLibrary.loadDetails(app).getValue("x").variants.single().files.single().md5)
    }

    @Test fun anUnreadableCacheFallsBackToTheSyncsSnapshot() {
        val session = HumbleAuth.generation
        HumbleLibrary.saveDetails(app, cached(), session)
        java.io.File(app.filesDir, "store-library/humble-details.json").writeText("{not json")
        val merged = HumbleLibrary.mergeDetails(app, mapOf("y" to HumbleLibrary.Cached(5L, emptyList(), "", "")), session, cached())
        assertEquals(setOf("item", "y"), merged.keys)
    }

    @Test fun anotherAccountClearsItsUpdateOffers() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        HumblePrefs.get(app).edit().putString("updates_found", "{\"humble:g\":{\"buildId\":\"b\"}}").commit()
        HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertNull(HumblePrefs.get(app).getString("updates_found", null))
    }

    @Test fun anEarlierAccountsCheckCannotThrottleTheNextOne() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val started = HumbleUpdates.currentGeneration
        val account = HumbleAuth.generation
        HumbleUpdates.markChecked(app, started, account)
        HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(0L, HumblePrefs.get(app).getLong("updates_checked_at", 0L))
        HumbleUpdates.markChecked(app, HumbleUpdates.currentGeneration, HumbleAuth.generation)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertTrue(HumblePrefs.get(app).getLong("updates_checked_at", 0L) > 0L)
    }

    @Test fun cookieLifetimesAreReadAsNumbers() {
        assertFalse(HumbleAuth.removes("s=v; Max-Age=0003600; Path=/"))
        assertTrue(HumbleAuth.removes("s=; Max-Age=0; Path=/"))
        assertTrue(HumbleAuth.removes("s=v; max-age=-1"))
        assertTrue(HumbleAuth.removes("s=v; Expires=Thu, 01 Jan 1970 00:00:00 GMT"))
        assertFalse(HumbleAuth.removes("s=v; Expires=Fri, 01 Jan 2027 00:00:00 GMT"))
    }

    @Test fun aCredentialFileThatCannotBeReplacedKeepsTheOldOne() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        val file = StoreAccounts.credentialsFile(app, Store.HUMBLE)
        val before = file.readBytes()
        val saved = StoreAccounts.replace
        StoreAccounts.replace = { _, _ -> throw java.io.IOException("rename failed") }
        val failed = try {
            runCatching { HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua") }.isFailure
        } finally {
            StoreAccounts.replace = saved
        }
        assertTrue(failed)
        assertTrue(before.contentEquals(file.readBytes()))
        assertFalse(java.io.File(file.path + ".tmp").exists())
        assertEquals("a@example.com", HumbleAuth.email(app))
    }

    @Test fun signInsLandInClaimOrderAndASignOutOvertakesOlderClaims() {
        val base = com.droiddeck.launcher.stores.StoreLoginActivity.claims.addAndGet(10)
        assertTrue(HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua", claim = base)!!.replaced)
        assertNull(HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua", claim = base - 1))
        assertEquals("b@example.com", HumbleAuth.email(app))
        val pending = com.droiddeck.launcher.stores.StoreLoginActivity.claims.incrementAndGet()
        HumbleAuth.clear(app)
        assertNull(HumbleAuth.save(app, mapOf("ory_session_c" to "c"), "c@example.com", "ua", claim = pending))
        assertFalse(HumbleAuth.signedIn(app))
        val next = com.droiddeck.launcher.stores.StoreLoginActivity.claims.incrementAndGet()
        assertTrue(HumbleAuth.save(app, mapOf("ory_session_d" to "d"), "d@example.com", "ua", claim = next) != null)
        assertEquals("d@example.com", HumbleAuth.email(app))
    }

    @Test fun aPausedOlderSignInIsRefusedAfterANewerOneStores() {
        val claimA = com.droiddeck.launcher.stores.StoreLoginActivity.claims.incrementAndGet()
        val claimB = com.droiddeck.launcher.stores.StoreLoginActivity.claims.incrementAndGet()
        val claimed = CountDownLatch(1)
        val resume = CountDownLatch(1)
        var outcome: HumbleAuth.Saved? = HumbleAuth.Saved(false, -1)
        val a = Thread {
            claimed.countDown()
            resume.await(5, TimeUnit.SECONDS)
            outcome = HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua", claim = claimA)
        }
        try {
            a.start()
            assertTrue(claimed.await(5, TimeUnit.SECONDS))
            assertTrue(HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua", claim = claimB) != null)
        } finally {
            resume.countDown()
            a.join(5000)
        }
        assertFalse(a.isAlive)
        assertNull(outcome)
        assertEquals("b@example.com", HumbleAuth.email(app))
    }

    @Test fun aDelayedCleanupLeavesANewerAccountAlone() {
        HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua", forgetOld = false)
        val sessionB = HumbleAuth.generation
        HumbleAuth.save(app, mapOf("ory_session_c" to "c"), "c@example.com", "ua", forgetOld = false)
        HumbleLibrary.saveDetails(app, cached(), HumbleAuth.generation)
        StoreLibraryCache.save(app, Store.HUMBLE, listOf(CatalogItem(Store.HUMBLE, "g", "Game", null, owned = true))) { true }
        HumbleLibrary.forgetAccount(app, sessionB)
        assertEquals(setOf("item"), HumbleLibrary.loadDetails(app).keys)
        assertTrue(StoreLibraryCache.load(app, Store.HUMBLE) != null)
    }

    @Test fun aSameAccountSignInCarriesAPendingCleanup() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        HumbleLibrary.saveDetails(app, cached(), HumbleAuth.generation)
        val first = HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua", forgetOld = false)!!
        val second = HumbleAuth.save(app, mapOf("ory_session_b" to "b2"), "b@example.com", "ua", forgetOld = false)!!
        assertTrue(first.replaced)
        assertTrue(second.replaced)
        HumbleLibrary.forgetAccount(app, first.session)
        assertEquals(setOf("item"), HumbleLibrary.loadDetails(app).keys)
        HumbleLibrary.forgetAccount(app, second.session)
        assertTrue(HumbleLibrary.loadDetails(app).isEmpty())
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val third = HumbleAuth.save(app, mapOf("ory_session_b" to "b3"), "b@example.com", "ua", forgetOld = false)!!
        assertFalse(third.replaced)
    }

    @Test fun aCleanupStaysPendingUntilItsMainThreadStepsRan() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val first = HumbleAuth.save(app, mapOf("ory_session_b" to "b"), "b@example.com", "ua", forgetOld = false)!!
        HumbleLibrary.forgetAccount(app, first.session)
        val second = HumbleAuth.save(app, mapOf("ory_session_b" to "b2"), "b@example.com", "ua", forgetOld = false)!!
        assertTrue(second.replaced)
        HumbleLibrary.forgetAccount(app, second.session)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertFalse(HumbleAuth.save(app, mapOf("ory_session_b" to "b3"), "b@example.com", "ua", forgetOld = false)!!.replaced)
    }

    @Test fun aDelayedOfferClearForAnOlderSessionKeepsTheNewerOffers() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        val old = HumbleAuth.generation
        HumbleAuth.save(app, mapOf("ory_session_a" to "a2"), "a@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        HumblePrefs.get(app).edit().putString("updates_found", "{\"humble:g\":{\"buildId\":\"b\"}}").commit()
        HumbleUpdates.clear(app, old)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertTrue(HumblePrefs.get(app).getString("updates_found", null) != null)
        HumbleUpdates.clear(app, HumbleAuth.generation)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertNull(HumblePrefs.get(app).getString("updates_found", null))
    }

    @Test fun signingInAgainAsTheSameAccountKeepsItsLibrary() {
        HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        HumbleLibrary.saveDetails(app, cached(), HumbleAuth.generation)
        HumbleAuth.save(app, mapOf("ory_session_a" to "a2"), "A@example.com", "ua")
        assertEquals(setOf("item"), HumbleLibrary.loadDetails(app).keys)
    }

    @Test fun withoutTheKeystoreNothingIsKept() {
        StoreAccounts.keys = CredentialCipher.KeyProvider { throw java.security.KeyStoreException("no keystore") }
        val failed = runCatching { HumbleAuth.save(app, mapOf("ory_session_a" to "a"), "a@example.com", "ua") }.isFailure
        assertTrue(failed)
        assertFalse(HumbleAuth.signedIn(app))
        assertFalse(StoreAccounts.credentialsFile(app, Store.HUMBLE).exists())
    }
}
