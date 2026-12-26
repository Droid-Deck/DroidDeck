package com.droiddeck.launcher.stores.xbox

import com.droiddeck.launcher.stores.StoreAccounts
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable

class XboxLaunchLeasesTest {
    private var time = 0L
    private val leases = XboxLaunchLeases { time }
    private var closed = 0
    private fun launch(account: String = "account", session: String = "session"): String {
        return leases.begin("game", account, session).also { leases.attach(it, Closeable { closed++ }) }
    }
    private fun reap(account: String? = "account", session: String? = "session", suspended: Boolean = false) {
        leases.stale(account, session, suspended).forEach { it.close() }
    }

    @Test fun steamLaunchCanCreateASessionBoundLease() {
        val token = leases.begin("game", "account", "session")
        assertTrue(leases.active("game"))
        assertFalse(leases.renew(token, "game", "account", "other"))
        assertThrows(IllegalStateException::class.java) { leases.begin("game", "account", "session") }
    }
    @Test fun releaseIsIdempotentAndCannotDecrementANewLaunch() {
        val old = launch()
        leases.release(old)?.close()
        leases.release(old)?.close()
        assertEquals(1, closed)
        assertFalse(leases.active("game"))
        val current = launch()
        leases.release(old)?.close()
        assertTrue(leases.active("game"))
        leases.release(current)?.close()
        assertEquals(2, closed)
    }
    @Test fun renewalCannotCrossAccountSessionOrGameBoundaries() {
        val token = launch()
        assertFalse(leases.renew(token, "other", "account", "session"))
        assertFalse(leases.renew(token, "game", "other", "session"))
        assertFalse(leases.renew(token, "game", "account", "other"))
        assertTrue(leases.renew(token, "game", "account", "session"))
        time = 60_000
        assertFalse(leases.renew(token, "game", "account", "session"))
        reap()
        assertEquals(1, closed)
        assertFalse(leases.active("game"))
    }
    @Test fun abandonedPreparationAndSessionEndCleanUp() {
        launch()
        time = 180_000
        reap()
        assertEquals(1, closed)
        launch()
        reap(session = null)
        assertEquals(2, closed)
    }
    @Test fun accountSwitchInvalidatesOldLaunchWithoutAffectingItsReplacement() {
        val old = launch()
        reap(account = "next")
        launch("next")
        leases.release(old)?.close()
        assertEquals(1, closed)
        assertTrue(leases.active("game"))
    }
    @Test fun stopRemovesLeaseAndRejectsLateAttachment() {
        val token = leases.begin("game", "account", "session")
        leases.clear().forEach { it.close() }
        assertFalse(leases.attach(token, Closeable { closed++ }))
        assertFalse(leases.active("game"))
        val next = leases.begin("game", "account", "new-session")
        assertTrue(leases.active("game"))
        assertFalse(leases.attach(token, Closeable { closed++ }))
        assertTrue(leases.attach(next, Closeable { closed++ }))
    }
    @Test fun suspensionKeepsLiveLeasesUntilResume() {
        val token = launch()
        time = 200_000
        reap(suspended = true)
        time += 20_000
        assertTrue(leases.renew(token, "game", "account", "session"))
        reap()
        assertEquals(0, closed)
    }
    @Test fun activityQueriesDoNotWaitForBackendClose() {
        val token = launch()
        val detached = leases.release(token)
        val gate = java.util.concurrent.CountDownLatch(1)
        val worker = Thread { gate.await(); detached?.close() }.apply { start() }
        try { assertFalse(leases.active("game")); launch("next") } finally { gate.countDown(); worker.join(1000) }
    }
    @Test fun multipleAttachedResourcesAllCloseAndValidChecksBoundaries() {
        val events = ArrayList<String>()
        val token = leases.begin("game", "account", "session")
        assertTrue(leases.attach(token, Closeable { events.add("first") }))
        assertTrue(leases.attach(token, Closeable { events.add("second"); throw IllegalStateException("boom") }))
        assertTrue(leases.valid(token, "game", "account", "session"))
        assertFalse(leases.valid(token, "other", "account", "session"))
        assertFalse(leases.valid(token, "game", "other", "session"))
        assertFalse(leases.valid(token, "game", "account", "other"))
        time = 180_000
        assertFalse(leases.valid(token, "game", "account", "session"))
        assertTrue(leases.valid(token, "game", "account", "session", suspended = true))
        val combined = leases.release(token)!!
        assertFalse(leases.valid(token, "game", "account", "session", suspended = true))
        assertThrows(IllegalStateException::class.java) { combined.close() }
        assertEquals(listOf("second", "first"), events)
    }
    @Test fun temporaryCredentialOutagePreservesBoundedRecoveryWindowUntilVerifiedOrExpired() {
        val token = launch()
        assertTrue(leases.renew(token, "game", StoreAccounts.AccountState.SignedIn("account"), "session"))

        time = 30_000
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = false).forEach { it.close() }
        assertEquals(0, closed)
        assertTrue(leases.renew(token, "game", StoreAccounts.AccountState.Unavailable, "session"))

        time = 59_999
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = false).forEach { it.close() }
        assertEquals(0, closed)
        assertTrue(leases.renew(token, "game", StoreAccounts.AccountState.SignedIn("account"), "session"))

        time = 90_000
        assertTrue(leases.renew(token, "game", StoreAccounts.AccountState.Unavailable, "session"))
        time = 100_000
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        assertEquals(0, closed)
        time = 119_998
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        assertEquals(0, closed)

        time = 119_999
        assertFalse(leases.valid(token, "game", "account", "session", suspended = true))
        assertFalse(leases.renew(token, "game", StoreAccounts.AccountState.Unavailable, "session"))
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        assertEquals(1, closed)
        assertFalse(leases.active("game"))

        val suspendedToken = launch()
        time = 200_000
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        assertEquals(1, closed)
        time = 250_000
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        assertEquals(1, closed)
        time = 260_000
        assertFalse(leases.valid(suspendedToken, "game", "account", "session", suspended = true))
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        assertEquals(2, closed)
        assertFalse(leases.active("game"))

        val recovered = launch()
        time = 300_000
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        time = 350_000
        leases.stale(StoreAccounts.AccountState.SignedIn("account"), "session", suspended = true).forEach { it.close() }
        time = 450_000
        leases.stale(StoreAccounts.AccountState.SignedIn("account"), "session", suspended = true).forEach { it.close() }
        assertTrue(leases.valid(recovered, "game", "account", "session", suspended = true))
        leases.release(recovered)?.close()
        assertEquals(3, closed)

        val expiredThenSignedIn = launch()
        time = 500_000
        leases.stale(StoreAccounts.AccountState.Unavailable, "session", suspended = true).forEach { it.close() }
        time = 560_000
        assertFalse(leases.valid(expiredThenSignedIn, "game", "account", "session", suspended = true))
        leases.stale(StoreAccounts.AccountState.SignedIn("account"), "session", suspended = true).forEach { it.close() }
        assertEquals(4, closed)
        assertFalse(leases.active("game"))
        assertFalse(leases.valid(expiredThenSignedIn, "game", "account", "session", suspended = true))

        val recoveredUnsuspended = launch()
        time = 600_000
        assertTrue(leases.renew(recoveredUnsuspended, "game", StoreAccounts.AccountState.SignedIn("account"), "session"))
        time = 620_000
        assertTrue(leases.renew(recoveredUnsuspended, "game", StoreAccounts.AccountState.Unavailable, "session"))
        time = 655_000
        leases.stale(StoreAccounts.AccountState.SignedIn("account"), "session", suspended = false).forEach { it.close() }
        assertEquals(4, closed)
        time = 665_000
        assertTrue(leases.renew(recoveredUnsuspended, "game", StoreAccounts.AccountState.SignedIn("account"), "session"))
        leases.release(recoveredUnsuspended)?.close()
        assertEquals(5, closed)

        val next = launch()
        assertFalse(leases.renew(next, "game", StoreAccounts.AccountState.SignedOut, "session"))
        leases.stale(StoreAccounts.AccountState.SignedOut, "session", suspended = false).forEach { it.close() }
        assertEquals(6, closed)
    }
    @Test fun initialAdmissionRequiresVerifiedMatchingAccount() {
        val token = launch()
        assertFalse(leases.admit(token, "game", StoreAccounts.AccountState.Unavailable, "session"))
        assertFalse(leases.admit(token, "game", StoreAccounts.AccountState.SignedOut, "session"))
        assertFalse(leases.admit(token, "game", StoreAccounts.AccountState.SignedIn("other"), "session"))
        assertFalse(leases.admit(token, "other", StoreAccounts.AccountState.SignedIn("account"), "session"))
        assertFalse(leases.admit(token, "game", StoreAccounts.AccountState.SignedIn("account"), "other"))

        time = 50_000
        assertTrue(leases.admit(token, "game", StoreAccounts.AccountState.SignedIn("account"), "session"))
        time = 109_999
        assertTrue(leases.renew(token, "game", StoreAccounts.AccountState.Unavailable, "session"))
        time = 110_000
        assertFalse(leases.admit(token, "game", StoreAccounts.AccountState.SignedIn("account"), "session"))
        assertFalse(leases.renew(token, "game", StoreAccounts.AccountState.Unavailable, "session"))
    }
}
