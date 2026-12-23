package com.droiddeck.launcher

import android.content.Intent
import com.droiddeck.launcher.gpu.SteamVr
import com.droiddeck.launcher.session.QuestSteamVrLaunch
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AndroidXrDefaultsTest {
    @Test fun questNativeActivityOnlyAcceptsInternalLaunches() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val component = android.content.ComponentName(app, QuestXrActivity::class.java)
        assertFalse(app.packageManager.getActivityInfo(component, 0).exported)
    }

    @Test fun xrStartKeepsItsOriginalRequestTimeAcrossDelayedActivation() {
        val intent = Intent().putExtra(SteamVr.XR_REQUEST_NS, 100L)
        assertEquals(100L, SteamVr.xrRequestTime(intent, 300L))
        assertEquals(50L, SteamVr.xrRequestTime(intent, 50L))
        assertEquals(400L, SteamVr.xrRequestTime(Intent(), 400L))
    }

    @Test fun bootChangeRetiresOnlyOrderingRecordsAndKeepsSameBootStops() {
        val dir = Files.createTempDirectory("vr-clock").toFile()
        try {
            val start = File(dir, "started-ns")
            val ordinary = File(dir, "non-quest-started-ns")
            val stop = File(dir, "stopped-ns")
            val launch = File(dir, "menu-launch-ns")
            val cancelled = File(dir, "android-xr-cancelled")
            val legacy = listOf("menu-accepted", "menu-starting", "menu-override", "menu-workers", "menu-failed").map { File(dir, it) }
            val claim = File(dir, "quest-claimed-ns")
            val mailbox = File(dir, "xr-request-ns")
            val quest = File(dir, "quest-request-ns")
            val owner = File(dir, "restore-owner").apply { writeText("owner") }
            stop.writeText("999")
            QuestSteamVrLaunch.prepareClock(dir, 11)
            assertFalse(stop.exists())
            ordinary.writeText("80")
            launch.writeText("90")
            cancelled.writeText("cancelled")
            legacy.forEach { it.writeText("[100,90,null]") }
            start.writeText("100")
            claim.writeText("150")
            mailbox.writeText("130")
            quest.writeText("130")
            stop.writeText("200")
            QuestSteamVrLaunch.prepareClock(dir, 11)
            assertEquals("100", start.readText())
            assertEquals("80", ordinary.readText())
            assertEquals("cancelled", cancelled.readText())
            assertTrue(legacy.all { it.readText() == "[100,90,null]" })
            assertEquals("150", claim.readText())
            assertEquals("200", stop.readText())
            QuestSteamVrLaunch.prepareClock(dir, 12)
            assertFalse(start.exists())
            assertFalse(ordinary.exists())
            assertFalse(cancelled.exists())
            assertFalse(launch.exists())
            assertTrue(legacy.none { it.exists() })
            assertFalse(claim.exists())
            assertFalse(mailbox.exists())
            assertFalse(quest.exists())
            assertFalse(stop.exists())
            assertEquals("owner", owner.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun legacyQuestMailboxReportsRejectionOnceWithoutInventingANewerStart() {
        val dir = Files.createTempDirectory("legacy-mailbox").toFile()
        try {
            val request = File(dir, "xr-request").apply { writeText("") }
            var rejected = 0
            repeat(2) { assertEquals(null, QuestSteamVrLaunch.claimRequest(dir) { rejected++ }) }
            assertEquals(1, rejected)
            assertFalse(request.exists())
            assertFalse(File(dir, "xr-request-ns").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun readinessRecoveryNeverReplaysARefusedClickWithoutConfirmation() {
        val dir = Files.createTempDirectory("quest-agent").toFile()
        try {
            val request = File(dir, "xr-request").apply { writeText("100") }
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, ready = { false }))
            assertFalse(request.exists())
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
            repeat(3) { assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir)) }
            QuestSteamVrLaunch.cancelRetry(99)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir))
            QuestSteamVrLaunch.cancelRetry(100)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, retry = 100))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
            request.writeText("200")
            assertEquals(200L, QuestSteamVrLaunch.claimRequest(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun recipientRefusalAllowsAnExplicitRetryWithOnlyTheOriginalClickTime() {
        val dir = Files.createTempDirectory("quest-handoff").toFile()
        try {
            File(dir, "xr-request").writeText("100")
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, now = 500))
            assertFalse(QuestSteamVrLaunch.receiverChecked(99, ready = false))
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = false))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 500))
            val retry = QuestSteamVrLaunch.pendingRetry(dir, now = 500)
            assertEquals(100L, retry)
            assertEquals(retry, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, retry, now = 500))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            assertFalse(QuestSteamVrLaunch.receiverChecked(100, ready = false))
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun destroyingAReceiverBeforeActivationReturnsItsUnansweredClaimOnlyOnce() {
        val dir = Files.createTempDirectory("quest-destroy").toFile()
        try {
            File(dir, "xr-request").writeText("100")
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, now = 500))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = false))
            assertFalse(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 500))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            assertFalse(QuestSteamVrLaunch.receiverChecked(100, ready = false))
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedRetryPersistenceWarnsButKeepsTheInSessionOffer() {
        val dir = Files.createTempDirectory("quest-retry-write-failure").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, now = 120))
            val blocked = File(dir, "xr-retry-ns.tmp")
            assertTrue(blocked.mkdir())
            File(blocked, "occupied").writeText("busy")
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = false, restartable = true))
            assertTrue(ShadowLog.getLogsForTag("DroidDeckXR").any {
                it.type == android.util.Log.WARN && it.msg.contains("lost on restart")
            })
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 150))
            assertFalse(File(dir, "xr-retry-ns").exists())
            QuestSteamVrLaunch.beginSession(dir, 9, true, 200)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 250))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun stagingRefusalSurvivesInterruptedRestartsUntilTheGuestAcceptsTheRetry() {
        val dir = Files.createTempDirectory("quest-restart").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, ready = { false }))
            QuestSteamVrLaunch.beginSession(dir, 9, true, 200)
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = false, restartable = true))
            QuestSteamVrLaunch.beginSession(dir, 9, true, 300)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir))
            QuestSteamVrLaunch.beginSession(dir, 9, true, 400)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100))
            QuestSteamVrLaunch.beginSession(dir, 9, true, 500)
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            QuestSteamVrLaunch.beginSession(dir, 9, true, 600)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            QuestSteamVrLaunch.runtimeRunning(100)
            QuestSteamVrLaunch.beginSession(dir, 9, true, 700)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun lateGuestAcknowledgementCannotEraseANewerRetryAndMenuStopCancelsIt() {
        val dir = Files.createTempDirectory("quest-guest-ack").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            for (stamp in listOf(100L, 200L)) {
                File(dir, "xr-request").writeText(stamp.toString())
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, ready = { false }))
                assertEquals(stamp, QuestSteamVrLaunch.claimRequest(dir, stamp))
                assertTrue(QuestSteamVrLaunch.receiverChecked(stamp, ready = true))
            }
            QuestSteamVrLaunch.runtimeRunning(100)
            QuestSteamVrLaunch.beginSession(dir, 9, true, 300)
            assertEquals(200L, QuestSteamVrLaunch.pendingRetry(dir))
            assertEquals(200L, QuestSteamVrLaunch.claimRequest(dir, 200))
            assertTrue(QuestSteamVrLaunch.receiverChecked(200, ready = true))
            QuestSteamVrLaunch.menuRequest(400, starting = false)
            QuestSteamVrLaunch.beginSession(dir, 9, true, 500)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun guestPreparationDoesNotSupersedeItsOwnRetainedClick() {
        val dir = Files.createTempDirectory("quest-preparing").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 150, ready = { false }))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 500))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            File(dir, "quest-request-ns").writeText("100")
            File(dir, "started-ns").writeText("100")
            QuestSteamVrLaunch.beginSession(dir, 9, true, 200)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 500))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 500))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            QuestSteamVrLaunch.beginSession(dir, 9, true, 300)
            QuestSteamVrLaunch.runtimeRunning(100)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, now = 500))
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 500))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aLibraryClickLeftUnclaimedDuringStandbyExpiresAtTheWindowBoundary() {
        val dir = Files.createTempDirectory("quest-standby").toFile()
        try {
            val request = File(dir, "xr-request")
            request.writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 300_000_000_101L))
            assertFalse(request.exists())
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 300_000_000_101L))
            request.writeText("200")
            assertEquals(200L, QuestSteamVrLaunch.claimRequest(dir, now = 300_000_000_200L))
            assertTrue(QuestSteamVrLaunch.receiverChecked(200, ready = true))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aFailedFirstLibraryLaunchWaitsForConfirmationAndHonorsLaterDecisions() {
        val dir = Files.createTempDirectory("quest-first-start").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            fun launch(stamp: Long) {
                File(dir, "xr-request").writeText(stamp.toString())
                assertEquals(stamp, QuestSteamVrLaunch.claimRequest(dir, now = stamp))
                assertTrue(QuestSteamVrLaunch.prepareGuest(stamp))
                File(dir, "quest-request-ns").writeText(stamp.toString())
                File(dir, "started-ns").writeText(stamp.toString())
                QuestSteamVrLaunch.guestResult(stamp, SteamVr.XrStart.STARTED)
                assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, stamp + 1))
            }
            launch(100)
            QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.FAILED)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 150))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 160))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 170))
            assertTrue(QuestSteamVrLaunch.prepareGuest(100))
            QuestSteamVrLaunch.runtimeRunning(100)
            QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.FAILED)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 180))
            launch(200)
            launch(300)
            QuestSteamVrLaunch.guestResult(200, SteamVr.XrStart.FAILED)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 350))
            QuestSteamVrLaunch.menuRequest(400, starting = false)
            QuestSteamVrLaunch.guestResult(300, SteamVr.XrStart.FAILED)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 450))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun leavingDuringQuestLockContentionReoffersAnInMemoryRetry() {
        val dir = Files.createTempDirectory("quest-lock-retry").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, now = 120))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = false))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 150))
            assertTrue(QuestSteamVrLaunch.prepareGuest(100))
            QuestSteamVrLaunch.dispatchGuest(100, ready = true) { SteamVr.XrStart.LOCK_TIMEOUT }
            assertFalse(QuestSteamVrLaunch.receiverChecked(100, ready = false))
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 160))
            assertEquals(SteamVr.XrStart.REJECTED, QuestSteamVrLaunch.dispatchGuest(100, ready = false) { error("closed") })
            assertFalse(File(dir, "xr-retry-ns").exists())
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 170))
            QuestSteamVrLaunch.menuRequest(180, starting = false)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 190))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun inSessionRefusalsRemainRetryableOnlyWithinTheOriginalWindow() {
        val dir = Files.createTempDirectory("quest-session-retry").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, now = 120))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = false))
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 150))
            assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
            QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.LOCK_TIMEOUT)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 200))
            QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.FAILED)
            assertFalse(File(dir, "xr-retry-ns").exists())
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 300_000_000_100L))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, 100, now = 300_000_000_101L))
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 300_000_000_102L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aReplacementClaimRevokesBothQueuedAndPreparedGuestStarts() {
        val dir = Files.createTempDirectory("quest-replaced").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            fun claim(stamp: Long) {
                File(dir, "xr-request").writeText(stamp.toString())
                assertEquals(stamp, QuestSteamVrLaunch.claimRequest(dir, now = stamp))
            }
            claim(100)
            claim(200)
            assertFalse(QuestSteamVrLaunch.prepareGuest(100))
            assertTrue(QuestSteamVrLaunch.prepareGuest(200))
            claim(300)
            assertEquals(SteamVr.XrStart.REJECTED, QuestSteamVrLaunch.dispatchGuest(200, true) { error("stale") })
            assertTrue(QuestSteamVrLaunch.prepareGuest(300))
            assertEquals(SteamVr.XrStart.STARTED, QuestSteamVrLaunch.dispatchGuest(300, true) { SteamVr.XrStart.STARTED })
            QuestSteamVrLaunch.runtimeRunning(300)
            assertFalse(QuestSteamVrLaunch.prepareGuest(200))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun stopAndNewerClaimsBlockLateReceiverAndGuestRefusals() {
        val dir = Files.createTempDirectory("quest-stop").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            fun claim(stamp: Long) {
                File(dir, "xr-request").writeText(stamp.toString())
                assertEquals(stamp, QuestSteamVrLaunch.claimRequest(dir, now = stamp))
                assertTrue(QuestSteamVrLaunch.receiverChecked(stamp, ready = false))
                assertEquals(stamp, QuestSteamVrLaunch.claimRequest(dir, stamp, now = stamp + 1))
            }
            claim(100)
            QuestSteamVrLaunch.menuRequest(150, starting = false)
            assertFalse(QuestSteamVrLaunch.receiverChecked(100, ready = false, restartable = true))
            assertFalse(File(dir, "xr-retry-ns").exists())
            claim(200)
            assertTrue(QuestSteamVrLaunch.receiverChecked(200, ready = true))
            claim(300)
            assertTrue(QuestSteamVrLaunch.receiverChecked(300, ready = true))
            QuestSteamVrLaunch.guestResult(200, SteamVr.XrStart.REJECTED)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 350))
            QuestSteamVrLaunch.menuRequest(400, starting = false)
            QuestSteamVrLaunch.guestResult(300, SteamVr.XrStart.FAILED)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 450))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun guestRefusalReturnsOnlyTheRetainedClickAndWaitsForConfirmation() {
        val dir = Files.createTempDirectory("quest-declined").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 150, ready = { false }))
            for (failure in listOf(SteamVr.XrStart.REJECTED, SteamVr.XrStart.BUSY, SteamVr.XrStart.FAILED)) {
                assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 200))
                assertTrue(QuestSteamVrLaunch.receiverChecked(100, ready = true))
                QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.LOCK_TIMEOUT)
                assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 250))
                QuestSteamVrLaunch.guestResult(100, failure)
                assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 300))
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 300))
            }
            QuestSteamVrLaunch.cancelRetry(100)
            QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.FAILED)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 400))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun refusedMenuStartRetainsTheOfferUntilAnotherLaunchSucceeds() {
        val dir = Files.createTempDirectory("quest-menu-refused").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 150, ready = { false }))
            QuestSteamVrLaunch.menuRequest(200, starting = true)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 250))
            QuestSteamVrLaunch.guestResult(200, SteamVr.XrStart.REJECTED)
            QuestSteamVrLaunch.beginSession(dir, 9, true, 300)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 350))
            QuestSteamVrLaunch.menuRequest(400, starting = true)
            QuestSteamVrLaunch.runtimeRunning(400)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 450))
            assertFalse(File(dir, "xr-retry-ns").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun replacementMenuTimeoutAndUnconfirmedStartupKeepOnlyTheOriginalOffer() {
        val dir = Files.createTempDirectory("quest-unconfirmed").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 150, ready = { false }))
            for (stamp in listOf(200L, 300L)) {
                QuestSteamVrLaunch.menuRequest(stamp, starting = true)
                assertTrue(QuestSteamVrLaunch.prepareGuest(stamp))
                File(dir, "quest-request-ns").writeText(stamp.toString())
                File(dir, "started-ns").writeText(stamp.toString())
                val result = if (stamp == 200L) SteamVr.XrStart.FAILED else SteamVr.XrStart.STARTED
                QuestSteamVrLaunch.guestResult(stamp, result)
                assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, stamp + 1))
                QuestSteamVrLaunch.beginSession(dir, 9, true, stamp + 2)
                assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, stamp + 3))
            }
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, 100, now = 400))
            assertTrue(QuestSteamVrLaunch.prepareGuest(100))
            QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.STARTED)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 410))
            QuestSteamVrLaunch.guestResult(100, SteamVr.XrStart.FAILED)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 420))
            QuestSteamVrLaunch.runtimeRunning(300)
            assertFalse(File(dir, "xr-fallback-ns").exists())
            QuestSteamVrLaunch.beginSession(dir, 9, true, 450)
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 500))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aLaterQuestMenuStartCannotReviveAnOfferSupersededByAnOrdinaryLaunch() {
        for (ordinaryFirst in listOf(true, false)) {
            val dir = Files.createTempDirectory("quest-ordinary").toFile()
            try {
                QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
                File(dir, "xr-request").writeText("100")
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 150, ready = { false }))
                assertTrue(QuestSteamVrLaunch.prepareGuest(200))
                val started = File(dir, "started-ns")
                if (!ordinaryFirst) assertTrue(QuestSteamVrLaunch.prepareGuest(400))
                started.writeText("300")
                if (ordinaryFirst) {
                    assertTrue(QuestSteamVrLaunch.prepareGuest(400))
                    assertFalse(File(dir, "xr-fallback-ns").exists())
                    assertFalse(File(dir, "xr-retry-ns").exists())
                } else {
                    File(dir, "non-quest-started-ns").writeText("300")
                }
                File(dir, "quest-request-ns").writeText("400")
                started.writeText("400")
                QuestSteamVrLaunch.beginSession(dir, 9, true, 450)
                assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 500))
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, 100, now = 510))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun incompleteFallbackFromAnInterruptedWriteIsReplacedOnTheNextMenuStart() {
        val dir = Files.createTempDirectory("quest-partial").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 150, ready = { false }))
            val marker = File(dir, "xr-fallback-ns")
            val staged = File(dir, "xr-fallback-ns.tmp")
            for (partial in listOf("", "1", "invalid")) {
                marker.writeText(partial)
                staged.writeText("10")
                QuestSteamVrLaunch.beginSession(dir, 9, true, 160)
                assertTrue(QuestSteamVrLaunch.prepareGuest(200))
                assertEquals("100", marker.readText())
                assertFalse(staged.exists())
                assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 250))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun fallbackDistinguishesARolledBackQuestStartFromALastingUnrelatedStart() {
        fun eligible(rolledBack: Long, currentQuest: Long): Boolean {
            var quest = 100L
            var started = 300L
            return QuestSteamVrLaunch.notSuperseded(100, retry = true) { name ->
                when (name) {
                    "xr-fallback-ns" -> 100L
                    "quest-request-ns" -> quest.also { quest = currentQuest }
                    "started-ns" -> started.also { started = rolledBack }
                    else -> 0L
                }
            }
        }
        assertTrue(eligible(100, 100))
        assertTrue(eligible(200, 200))
        assertTrue(eligible(300, 300))
        assertFalse(eligible(300, 100))
        assertFalse(eligible(400, 200))
    }

    @Test fun aReplacementNeverBypassesStopANewerLibraryClickOrAnUnrelatedStart() {
        for (file in listOf("stopped-ns", "xr-request", "started-ns")) {
            val dir = Files.createTempDirectory("quest-fallback").toFile()
            try {
                QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
                File(dir, "xr-request").writeText("100")
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 150, ready = { false }))
                assertTrue(QuestSteamVrLaunch.prepareGuest(200))
                File(dir, "quest-request-ns").writeText("200")
                File(dir, file).writeText("300")
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, 100, now = 400))
                assertFalse(File(dir, "xr-fallback-ns").exists())
                assertFalse(File(dir, "xr-retry-ns").exists())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun recoveredRetryExpiresEvenWhileThePromptIsVisible() {
        val dir = Files.createTempDirectory("quest-expiry").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            File(dir, "xr-request").writeText("100")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, ready = { false }))
            QuestSteamVrLaunch.beginSession(dir, 9, true, 200)
            assertEquals(100L, QuestSteamVrLaunch.pendingRetry(dir, 300_000_000_100L))
            assertEquals(null, QuestSteamVrLaunch.pendingRetry(dir, 300_000_000_101L))
            assertFalse(File(dir, "xr-retry-ns").exists())
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, 100))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun interruptedMenuStartIsReportedOnceWithoutStartingOrSurvivingANewerRequest() {
        val dir = Files.createTempDirectory("quest-interrupted").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            QuestSteamVrLaunch.menuStartInterrupted(100)
            assertTrue(QuestSteamVrLaunch.takeInterruption(dir))
            assertFalse(QuestSteamVrLaunch.takeInterruption(dir))
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
            QuestSteamVrLaunch.menuStartInterrupted(150)
            QuestSteamVrLaunch.menuRequest(200, starting = false)
            assertFalse(QuestSteamVrLaunch.takeInterruption(dir))
            QuestSteamVrLaunch.menuStartInterrupted(250)
            File(dir, "stopped-ns").writeText("300")
            assertFalse(QuestSteamVrLaunch.takeInterruption(dir))
            QuestSteamVrLaunch.menuStartInterrupted(350)
            QuestSteamVrLaunch.beginSession(dir, 9, true, 400)
            assertFalse(QuestSteamVrLaunch.takeInterruption(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun staleCancelledAndSupersededRetriesDoNotCrossSessions() {
        for (reason in listOf("cancel", "stop", "equalStop", "click", "menu", "start", "newerStart", "reboot", "unknown", "expired", "desktop")) {
            val dir = Files.createTempDirectory("quest-stale").toFile()
            try {
                QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
                File(dir, "xr-request").writeText("100")
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, ready = { false }))
                when (reason) {
                    "cancel" -> QuestSteamVrLaunch.cancelRetry(100)
                    "stop" -> File(dir, "stopped-ns").writeText("150")
                    "equalStop" -> File(dir, "stopped-ns").writeText("100")
                    "newerStart" -> File(dir, "started-ns").writeText("150")
                    "menu" -> QuestSteamVrLaunch.menuRequest(150, starting = false)
                    "start" -> File(dir, "quest-request-ns").writeText("150")
                    "click" -> File(dir, "xr-request").writeText("150")
                }
                val boot = when (reason) { "reboot" -> 10; "unknown" -> null; else -> 9 }
                QuestSteamVrLaunch.beginSession(dir, boot, reason != "desktop", if (reason == "expired") 301_000_000_000L else 200L)
                assertEquals(reason, null, QuestSteamVrLaunch.pendingRetry(dir))
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test fun aStopOrNewLibraryClickSupersedesAnOpenRetryPrompt() {
        val dir = Files.createTempDirectory("quest-retry").toFile()
        try {
            val request = File(dir, "xr-request")
            fun offer(stamp: Long): Long {
                request.writeText(stamp.toString())
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, ready = { false }))
                return requireNotNull(QuestSteamVrLaunch.pendingRetry(dir))
            }
            val stopped = offer(100)
            File(dir, "stopped-ns").writeText("150")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, stopped))
            val superseded = offer(170)
            File(dir, "started-ns").writeText("180")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, superseded))
            val replaced = offer(200)
            request.writeText("300")
            assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, replaced))
            assertEquals(300L, QuestSteamVrLaunch.claimRequest(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun claimingTheQuestMailboxDefersWhileTheGuestPublishesItsOwner() {
        val dir = Files.createTempDirectory("quest-claim-busy").toFile()
        try {
            QuestSteamVrLaunch.beginSession(dir, 9, true, 50)
            val request = File(dir, "xr-request")
            request.writeText("100")
            assertEquals(100L, QuestSteamVrLaunch.claimRequest(dir, now = 110))
            request.writeText("200")
            java.io.FileOutputStream(File(dir, "xr-claim.lock"), true).channel.use { channel ->
                channel.lock().use {
                    assertEquals(null, QuestSteamVrLaunch.claimRequest(dir, now = 210))
                    assertEquals("100", File(dir, "xr-request-ns").readText())
                    assertTrue(request.exists())
                }
            }
            assertEquals(200L, QuestSteamVrLaunch.claimRequest(dir, now = 220))
            assertFalse(QuestSteamVrLaunch.prepareGuest(100))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun claimingTheQuestMailboxKeepsTheLatestPublishedTimestamp() {
        val dir = Files.createTempDirectory("vr-mailbox").toFile()
        try {
            val request = File(dir, "xr-request")
            val claimed = File(dir, "xr-request-ns")
            for (stamp in listOf(100L, 200L)) {
                request.writeText("$stamp\n")
                assertEquals(stamp, QuestSteamVrLaunch.claimRequest(dir))
                assertFalse(request.exists())
                assertEquals(null, QuestSteamVrLaunch.claimRequest(dir))
                assertEquals(stamp, QuestSteamVrLaunch.readClock(claimed))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun clockReadsAcceptGuestTimestampsAndRejectOversizedRecords() {
        val file = Files.createTempFile("vr-clock", ".txt").toFile()
        try {
            file.writeText(Long.MAX_VALUE.toString() + "\n")
            assertEquals(Long.MAX_VALUE, QuestSteamVrLaunch.readClock(file))
            file.writeText("0".repeat(4096) + "123")
            assertEquals(null, QuestSteamVrLaunch.readClock(file))
        } finally {
            file.delete()
        }
    }

    @Test fun defaultAllowsRuntimeHandsAndControllers() {
        val intent = Intent()
        applyAndroidXrDefaults(intent)
        assertEquals("auto", intent.getStringExtra("xr_input"))
        assertFalse(intent.hasExtra("xr_render_scale"))
    }

    @Test fun explicitInputIsPreserved() {
        for (input in listOf("auto", "hands", "controllers")) {
            val intent = Intent().putExtra("xr_input", input)
            applyAndroidXrDefaults(intent)
            assertEquals(input, intent.getStringExtra("xr_input"))
        }
    }

    @Test fun explicitResolutionIsPreserved() {
        for (scale in listOf(0.75f, 1f)) {
            val intent = Intent().putExtra("xr_render_scale", scale)
            applyAndroidXrDefaults(intent)
            assertEquals(scale, intent.getFloatExtra("xr_render_scale", 0f), 0f)
        }
    }
}
