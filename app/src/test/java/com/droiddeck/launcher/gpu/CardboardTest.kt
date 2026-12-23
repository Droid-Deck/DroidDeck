package com.droiddeck.launcher.gpu

import com.droiddeck.launcher.agent.AgentException
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.session.SessionState
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CardboardTest {
    @Test fun immersiveStartRequiresLiveAgentOwnershipSupport() {
        assertFalse(SteamVr.supportsOwnedXr(null))
        assertFalse(SteamVr.supportsOwnedXr(JSONObject().put("pid", 42)))
        assertTrue(SteamVr.supportsOwnedXr(JSONObject().put("ownedXr", true)))
        val previous = JSONObject().put("orderedVrMenu", true)
        assertTrue(SteamVr.supportsOwnedXr(previous))
        assertFalse(SteamVr.supportsOwnedXr(previous.put("ownedXr", false)))
    }

    @Test fun questPreflightRequiresTheSelectedHelperToConfirmOwnedLaunches() {
        val reply = JSONObject().put("ok", true).put("compatible", true)
        assertEquals(SteamVr.QuestHelper.UNAVAILABLE, SteamVr.questHelperResult(reply))
        reply.put("action", "check-quest").put("override", true)
        assertEquals(SteamVr.QuestHelper.INCOMPATIBLE_OVERRIDE, SteamVr.questHelperResult(reply))
        assertEquals(SteamVr.QuestHelper.INCOMPATIBLE_OVERRIDE, SteamVr.questHelperResult(reply.put("lifecycle", "ordered-v2")))
        assertEquals(SteamVr.QuestHelper.READY, SteamVr.questHelperResult(reply.put("lifecycle", "ordered-v3")))
        assertEquals(SteamVr.QuestHelper.INCOMPATIBLE_OVERRIDE, SteamVr.questHelperResult(reply.put("compatible", false)))
        assertEquals(SteamVr.QuestHelper.UNAVAILABLE, SteamVr.questHelperResult(reply.put("override", false)))
        assertEquals(SteamVr.QuestHelper.UNAVAILABLE, SteamVr.questHelperResult(reply.put("ok", false).put("compatible", true)))
    }

    private val eps = 1e-4f

    private fun assertVec(expected: FloatArray, actual: FloatArray) = assertArrayEquals(expected, actual, eps)

    private fun quat(ax: Float, ay: Float, az: Float, deg: Double): FloatArray {
        val h = deg * PI / 360.0
        val s = sin(h).toFloat()
        return floatArrayOf(ax * s, ay * s, az * s, cos(h).toFloat())
    }

    private fun matrix(q: FloatArray) = HeadPose.fromQuaternion(q[0], q[1], q[2], q[3])

    @Test fun settingsRoundTripAndClamp() {
        val c = Cardboard(enabled = true, source = Cardboard.SOURCE_SBS, viewer = "none", ipdMm = 70,
            screenWidthDm = 55, screenDistanceDm = 25, headTracking = false)
        assertEquals(c, Cardboard.decode(c.encode()))
        val flat = c.copy(source = Cardboard.SOURCE_FLAT)
        assertEquals(flat, Cardboard.decode(flat.encode()))
        val wild = Cardboard.decode(JSONObject().put("ipdMm", 500).put("screenWidthDm", -3).put("viewer", "nope").put("source", 7))
        assertEquals(80, wild.ipdMm)
        assertEquals(5, wild.screenWidthDm)
        assertEquals(Cardboard.Viewer.CARDBOARD_V2.id, wild.viewer)
        assertEquals(Cardboard.SOURCE_SCREEN, wild.source)
        assertEquals(Cardboard.OFF, Cardboard.decode(JSONObject()))
    }

    @Test fun lensInsetLinesTheEyesUpWithTheLenses() {
        assertEquals(0f, Cardboard.lensInset(128f, 64f), eps)
        assertEquals(5.5f / 75f, Cardboard.lensInset(150f, 64f), eps)
        assertEquals(true, Cardboard.lensInset(110f, 64f) < 0f)
        assertEquals(0f, Cardboard.lensInset(0f, 64f), eps)
        assertEquals(0f, Cardboard.lensInset(150f, 0f), eps)
    }

    @Test fun steamVrStatusFollowsTheAgentAnswer() {
        fun answer(vararg pairs: Pair<String, Boolean>) = JSONObject().apply { pairs.forEach { put(it.first, it.second) } }
        assertEquals(SteamVr.Status.UNAVAILABLE, SteamVr.parse(answer("ok" to false, "installed" to true, "driver" to true)))
        assertEquals(SteamVr.Status.UNAVAILABLE, SteamVr.parse(answer("ok" to true, "installed" to true, "driver" to false)))
        assertEquals(SteamVr.Status.NOT_INSTALLED, SteamVr.parse(answer("ok" to true, "driver" to true)))
        assertEquals(SteamVr.Status.INSTALLING, SteamVr.parse(answer("ok" to true, "installing" to true)))
        assertEquals(SteamVr.Status.READY, SteamVr.parse(answer("ok" to true, "installed" to true, "driver" to true)))
        assertEquals(SteamVr.Status.RUNNING,
            SteamVr.parse(answer("ok" to true, "installed" to true, "driver" to true, "running" to true)))
        assertEquals(SteamVr.Status.UNAVAILABLE,
            SteamVr.parse(answer("ok" to true, "installed" to true, "driver" to true).put("exitCode", 1)))
    }

    @Test fun onlyDefinitiveRefusalAllowsANewerXrLaunchToRetry() {
        for (result in SteamVr.XrStart.entries) {
            assertFalse(result.canRetryNewerStart(100, 100))
            assertFalse(result.canRetryNewerStart(100, 50))
            assertEquals(!result.needsCleanup, result.canRetryNewerStart(100, 200))
        }
    }

    @Test fun xrCleanupRemainsScopedToStartedOrPossiblyStartedLaunches() {
        assertFalse(SteamVr.XrStart.BUSY.needsCleanup)
        assertFalse(SteamVr.XrStart.REJECTED.needsCleanup)
        assertTrue(SteamVr.XrStart.STARTED.needsCleanup)
        assertTrue(SteamVr.XrStart.FAILED.needsCleanup)
    }

    @Test fun onlyOwnerScopedStopsCanReachTheGuestAfterSessionEnd() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val owner = java.util.UUID.randomUUID().toString()
        val running = SessionState.running
        try {
            SessionState.running = false
            val normal = runCatching { AgentGuest.call(context, JSONObject().put("kind", "vr"), 0) }.exceptionOrNull()
            assertEquals("NO_ACTIVE_SESSION", (normal as AgentException).code)
            for (action in listOf("stop-quest", "stop-android-xr")) {
                val stopped = runCatching { AgentGuest.stopOwnedXr(context, action, owner, 0) }.exceptionOrNull()
                assertEquals("AGENT_UNAVAILABLE", (stopped as AgentException).code)
            }
            assertTrue(runCatching { AgentGuest.stopOwnedXr(context, "stop", owner, 0) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { AgentGuest.stopOwnedXr(context, "stop-quest", "", 0) }.exceptionOrNull() is IllegalArgumentException)
        } finally {
            SessionState.running = running
        }
    }

    @Test fun androidXrPersistsOwnershipBeforeDispatchAndRecoversOnlyAbandonedLaunches() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("android_xr_cleanup", android.content.Context.MODE_PRIVATE)
        for (result in SteamVr.XrStart.values()) {
            val owner = java.util.UUID.randomUUID().toString()
            var recorded = false
            assertEquals(result, SteamVr.launchAndroidXr(context, owner) {
                recorded = !prefs.getString(owner, null).isNullOrBlank()
                result
            })
            assertTrue(recorded)
            assertEquals(result.needsCleanup, prefs.contains(owner))
            SteamVr.recoverAndroidXrStops(context) { error("live or unclaimed launch") }
            if (result.needsCleanup) {
                prefs.edit().putString(owner, "previous-process").commit()
                val stopped = mutableListOf<String>()
                SteamVr.recoverAndroidXrStops(context) { stopped.add(it) }
                assertEquals(listOf(owner), stopped)
                assertFalse(prefs.contains(owner))
            }
        }
    }

    @Test fun androidXrReentryRetriesOnlyPendingOwnersAndKeepsUnconfirmedStops() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val original = java.util.UUID.randomUUID().toString()
        val next = java.util.UUID.randomUUID().toString()
        SteamVr.recoverAndroidXrStops(context) { error("no shutdown requested") }
        SteamVr.rememberAndroidXrStop(context, original)
        val attempts = mutableListOf<String>()
        SteamVr.recoverAndroidXrStops(context) {
            attempts.add(it)
            false
        }
        SteamVr.recoverAndroidXrStops(context) {
            attempts.add(it)
            SteamVr.rememberAndroidXrStop(context, next)
            true
        }
        SteamVr.recoverAndroidXrStops(context) { attempts.add(it) }
        SteamVr.recoverAndroidXrStops(context) { error("already confirmed") }
        assertEquals(listOf(original, original, next), attempts)
    }

    @Test fun xrCleanupRetriesOnlyForTheOriginalSessionAndStopsAtTheLimit() {
        var calls = 0
        assertTrue(SteamVr.retryXrCleanup({ true }, {}) { ++calls == 2 })
        assertEquals(2, calls)
        assertFalse(SteamVr.retryXrCleanup({ false }, {}) { error("session changed") })
        var current = true
        assertFalse(SteamVr.retryXrCleanup({ current }, {}) {
            check(current)
            current = false
            false
        })
        assertFalse(SteamVr.retryXrCleanup({ true }, {}) { calls++; false })
        assertEquals(4, calls)
    }

    private fun inSession(check: () -> Unit) {
        val previous = SessionState.sessionId
        SessionState.sessionId = "original"
        try {
            check()
        } finally {
            SessionState.sessionId = previous
        }
    }

    @Test fun bothMenuActionsKeepTheirTimestampEvenWithAnOlderAgent() {
        for ((action, command) in listOf("start" to "start", "stop" to "stop-before")) {
            val current = SteamVr.menuRequest(action, 123L, JSONObject().put("orderedVrMenu", true)) {
                error("unexpected fallback")
            }
            assertEquals("vr", current.getString("kind"))
            assertEquals(command, current.getString("action"))
            assertEquals(123L, current.getLong("requestedAtNs"))
            val fallback = SteamVr.menuRequest(action, 123L, JSONObject()) { "bundled agent" }
            assertEquals("exec", fallback.getString("kind"))
            val argv = fallback.getJSONArray("argv")
            assertEquals("bundled agent", fallback.getString("stdin"))
            assertEquals(listOf("python3", "-I", "-", "--steamvr-$command", "123"),
                (0 until argv.length()).map { argv.getString(it) })
        }
        assertEquals("install", SteamVr.menuRequest("install", 0L, null) { error("fallback") }.getString("action"))
    }

    @Test fun onlyRetryExplicitStopContention() {
        val answer = JSONObject().put("ok", true).put("exitCode", 76)
        assertEquals(SteamVr.MenuResult.FAILED, SteamVr.menuResult("stop", false, answer))
        assertEquals(SteamVr.MenuResult.LOCK_TIMEOUT, SteamVr.menuResult("stop", true, answer))
        answer.put("lockTimedOut", true)
        assertEquals(SteamVr.MenuResult.LOCK_TIMEOUT, SteamVr.menuResult("stop", false, answer))
        assertEquals(SteamVr.MenuResult.FAILED, SteamVr.menuResult("start", true, answer))
        answer.put("exitCode", 75)
        assertEquals(SteamVr.MenuResult.STOP_REFUSED, SteamVr.menuResult("stop", true, answer))
    }

    @Test fun refusedStopOffersRetryOnlyWhenTheMenuStillShowsStop() {
        val answer = JSONObject().put("ok", true).put("exitCode", 75)
        for (bundled in listOf(false, true)) {
            assertEquals(SteamVr.MenuResult.STOP_REFUSED, SteamVr.menuResult("stop", bundled, answer))
            assertEquals(SteamVr.MenuResult.FAILED, SteamVr.menuResult("start", bundled, answer))
        }
        for (status in SteamVr.Status.entries) {
            val message = if (status == SteamVr.Status.RUNNING) com.droiddeck.launcher.R.string.steamvr_retry_stop
                else com.droiddeck.launcher.R.string.steamvr_cleanup_unconfirmed
            assertEquals(message, SteamVr.menuFailureMessage("stop", status, SteamVr.MenuResult.FAILED))
            val refused = if (status == SteamVr.Status.RUNNING) message else com.droiddeck.launcher.R.string.steamvr_stop_after_start
            assertEquals(refused, SteamVr.menuFailureMessage("stop", status, SteamVr.MenuResult.STOP_REFUSED))
            assertEquals(com.droiddeck.launcher.R.string.cardboard_steamvr_failed, SteamVr.menuFailureMessage("start", status, SteamVr.MenuResult.FAILED))
            assertEquals(com.droiddeck.launcher.R.string.cardboard_steamvr_failed, SteamVr.menuFailureMessage("install", status, SteamVr.MenuResult.FAILED))
        }
    }

    @Test fun menuStopYieldsTheWorkerAndAnnouncesContentionOnlyOnce() = inSession {
        val queue = ArrayDeque<Runnable>()
        val events = mutableListOf<String>()
        var calls = 0
        SteamVr.runMenu("original", { 0L }, {
            if (++calls <= 2) SteamVr.MenuResult.LOCK_TIMEOUT else SteamVr.MenuResult.DONE
        }, { events += "pending" }, { queue.addLast(it) }) { events += "done $it" }
        assertEquals(1, calls)
        events += "new action"
        queue.removeFirst().run()
        queue.removeFirst().run()
        assertTrue(queue.isEmpty())
        assertEquals(listOf("pending", "new action", "done DONE"), events)
    }

    @Test fun menuStopHasADeadlineAndCannotEscapeItsSession() = inSession {
        var now = 0L
        var calls = 0
        val queue = ArrayDeque<Runnable>()
        val finished = mutableListOf<SteamVr.MenuResult>()
        fun stop() = SteamVr.runMenu("original", { now }, {
            calls++
            SteamVr.MenuResult.LOCK_TIMEOUT
        }, {}, { queue.addLast(it) }) { finished += it }
        stop()
        now += 60_000L
        queue.removeFirst().run()
        assertEquals(listOf(SteamVr.MenuResult.FAILED), finished)
        stop()
        SessionState.sessionId = "replacement"
        queue.removeFirst().run()
        stop()
        assertEquals(2, calls)
        assertEquals(listOf(SteamVr.MenuResult.FAILED), finished)
        assertTrue(queue.isEmpty())
    }

    @Test fun steamVrReportsDownloadPercentOnlyWhileInstalling() {
        fun answer(installing: Boolean, downloaded: Long?, size: Long?) = JSONObject().apply {
            put("ok", true)
            put("installing", installing)
            put("driver", true)
            downloaded?.let { put("downloaded", it) }
            size?.let { put("size", it) }
        }
        assertEquals(SteamVr.Report(SteamVr.Status.INSTALLING, 0), SteamVr.report(answer(true, 0, 571_309_057)))
        assertEquals(SteamVr.Report(SteamVr.Status.INSTALLING, 49), SteamVr.report(answer(true, 285_654_528, 571_309_057)))
        assertEquals(SteamVr.Report(SteamVr.Status.INSTALLING, 99), SteamVr.report(answer(true, 571_309_056, 571_309_057)))
        assertEquals(SteamVr.Report(SteamVr.Status.INSTALLING, null), SteamVr.report(answer(true, 571_309_057, 571_309_057)))
        assertEquals(SteamVr.Report(SteamVr.Status.INSTALLING, null), SteamVr.report(answer(true, null, null)))
        assertEquals(SteamVr.Report(SteamVr.Status.NOT_INSTALLED, null), SteamVr.report(answer(false, 1_000, 571_309_057)))
    }

    @Test fun steamVrActionsSucceedOnlyWhenTheHelperDid() {
        fun answer(ok: Boolean, exitCode: Int? = null, started: Boolean? = null) = JSONObject().apply {
            put("ok", ok)
            exitCode?.let { put("exitCode", it) }
            started?.let { put("started", it) }
        }
        assertEquals(SteamVr.XrStart.REJECTED, SteamVr.xrStartResult(answer(false)))
        assertEquals(SteamVr.XrStart.BUSY, SteamVr.xrStartResult(answer(true, exitCode = 75)))
        assertEquals(SteamVr.XrStart.LOCK_TIMEOUT, SteamVr.xrStartResult(answer(true, exitCode = 76)))
        assertEquals(SteamVr.XrStart.FAILED, SteamVr.xrStartResult(answer(true, exitCode = 1)))
        assertEquals(SteamVr.XrStart.STARTED, SteamVr.xrStartResult(answer(true, exitCode = 0)))
        assertTrue(SteamVr.succeeded("start", answer(true, exitCode = 0)))
        assertTrue(SteamVr.succeeded("stop", answer(true, exitCode = 0)))
        assertFalse(SteamVr.succeeded("start", answer(true, exitCode = 1)))
        assertFalse(SteamVr.succeeded("stop", answer(true, exitCode = 2)))
        assertFalse(SteamVr.succeeded("start", answer(true)))
        assertFalse(SteamVr.succeeded("start", answer(false, exitCode = 0)))
        assertTrue(SteamVr.succeeded("install", answer(true, started = true)))
        assertFalse(SteamVr.succeeded("install", answer(true)))
        assertFalse(SteamVr.succeeded("install", answer(false, started = true)))
    }

    @Test fun quaternionMatchesKnownRotations() {
        val m = matrix(quat(0f, 0f, 1f, 90.0))
        assertVec(floatArrayOf(0f, 1f, 0f), HeadPose.apply(m, floatArrayOf(1f, 0f, 0f)))
        val q = HeadPose.quaternionFromRotationVector(floatArrayOf(0f, 0f, sin(PI / 4).toFloat()))
        assertEquals(cos(PI / 4).toFloat(), q[3], eps)
    }

    @Test fun recenterMakesTheCurrentViewStraightAhead() {
        for (heading in listOf(0.0, 37.0, 140.0, -100.0)) {
            val upright = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
            val yaw = matrix(quat(0f, 0f, 1f, heading))
            val screenToWorld = HeadPose.multiply(yaw, upright)
            assertVec(HeadPose.IDENTITY, HeadPose.relative(HeadPose.recenter(screenToWorld), screenToWorld))
        }
    }

    @Test fun recenterKeepsPitchButDropsHeading() {
        val upright = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        val pitched = HeadPose.multiply(upright, matrix(quat(1f, 0f, 0f, -30.0)))
        val turned = HeadPose.multiply(matrix(quat(0f, 0f, 1f, 50.0)), pitched)
        val pose = HeadPose.relative(HeadPose.recenter(turned), turned)
        val forward = HeadPose.apply(pose, floatArrayOf(0f, 0f, -1f))
        assertEquals(0f, forward[0], eps)
        assertEquals(-sin(PI / 6).toFloat(), forward[1], eps)
        assertEquals(-cos(PI / 6).toFloat(), forward[2], eps)
    }

    @Test fun virtualScreenRecenterUsesTheCurrentHeightAndDirection() {
        for (pitch in listOf(-30.0, -10.0, 15.0, 35.0)) {
            val yaw = matrix(quat(0f, 0f, 1f, 50.0))
            val tilt = HeadPose.multiply(matrix(quat(1f, 0f, 0f, pitch)), matrix(quat(0f, 0f, 1f, 12.0)))
            val screen = HeadPose.multiply(HeadPose.multiply(yaw, HeadPose.fromGlasses(0f, 0f, 0f, 1f)), tilt)
            val ref = HeadPose.recenter(screen, centerView = true)
            assertVec(HeadPose.IDENTITY, HeadPose.relative(ref, screen))
            val lookUp = matrix(quat(1f, 0f, 0f, 20.0))
            assertVec(lookUp, HeadPose.relative(ref, HeadPose.multiply(screen, lookUp)))
        }
    }

    @Test fun turningTheHeadTurnsTheView() {
        val upright = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        val ref = HeadPose.recenter(upright)
        val turned = HeadPose.multiply(matrix(quat(0f, 0f, 1f, 90.0)), upright)
        val forward = HeadPose.apply(HeadPose.relative(ref, turned), floatArrayOf(0f, 0f, -1f))
        assertVec(floatArrayOf(-1f, 0f, 0f), forward)
    }

    @Test fun heldFlatTheViewStartsStraightAhead() {
        for (m in listOf(HeadPose.IDENTITY, HeadPose.multiply(matrix(quat(0f, 0f, 1f, 30.0)), matrix(quat(1f, 0f, 0f, 20.0))))) {
            assertVec(HeadPose.IDENTITY, HeadPose.relative(HeadPose.recenter(m), m))
        }
    }

    @Test fun heldFlatTurningAtTheHipsPans() {
        val flat = HeadPose.IDENTITY
        val ref = HeadPose.recenter(flat)
        val turned = HeadPose.multiply(matrix(quat(0f, 0f, 1f, 40.0)), flat)
        val pose = HeadPose.relative(ref, turned)
        val forward = HeadPose.apply(pose, floatArrayOf(0f, 0f, -1f))
        val up = HeadPose.apply(pose, floatArrayOf(0f, 1f, 0f))
        assertVec(floatArrayOf(-sin(PI * 40 / 180).toFloat(), 0f, -cos(PI * 40 / 180).toFloat()), forward)
        assertVec(floatArrayOf(0f, 1f, 0f), up)
        val tipped = HeadPose.multiply(flat, matrix(quat(1f, 0f, 0f, -20.0)))
        val down = HeadPose.apply(HeadPose.relative(ref, tipped), floatArrayOf(0f, 0f, -1f))
        assertEquals(-sin(PI / 9).toFloat(), down[1], eps)
    }

    @Test fun fieldOfViewComesFromThePanelSeenThroughTheLens() {
        val v2 = Cardboard.Viewer.CARDBOARD_V2
        assertEquals(87.07f, Cardboard.fovDeg(v2, 74.7f), 0.05f)
        assertEquals(v2.fallbackFovDeg, Cardboard.fovDeg(v2, 0f), eps)
        assertEquals(Cardboard.Viewer.NONE.fallbackFovDeg, Cardboard.fovDeg(Cardboard.Viewer.NONE, 74.7f), eps)
    }

    @Test fun displayRotationRemapsTheScreenAxes() {
        val r = matrix(quat(0.3f, -0.5f, 0.2f, 70.0).let { q ->
            val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]); floatArrayOf(q[0] / n, q[1] / n, q[2] / n, q[3] / n)
        })
        assertVec(r, HeadPose.toScreen(r, 0))
        val s90 = HeadPose.toScreen(r, 1)
        assertVec(HeadPose.apply(r, floatArrayOf(0f, -1f, 0f)), HeadPose.apply(s90, floatArrayOf(1f, 0f, 0f)))
        assertVec(HeadPose.apply(r, floatArrayOf(1f, 0f, 0f)), HeadPose.apply(s90, floatArrayOf(0f, 1f, 0f)))
        val s270 = HeadPose.toScreen(r, 3)
        assertVec(HeadPose.apply(r, floatArrayOf(0f, 1f, 0f)), HeadPose.apply(s270, floatArrayOf(1f, 0f, 0f)))
        assertVec(r, HeadPose.toScreen(HeadPose.toScreen(HeadPose.toScreen(HeadPose.toScreen(r, 1), 1), 1), 1))
    }

    @Test fun glassesLevelAndAheadIsStraightAhead() {
        val s2w = HeadPose.fromGlasses(0f, 0f, 0f, 1f)
        assertVec(floatArrayOf(1f, 0f, 0f), HeadPose.apply(s2w, floatArrayOf(0f, 0f, -1f)))
        assertVec(floatArrayOf(0f, 0f, 1f), HeadPose.apply(s2w, floatArrayOf(0f, 1f, 0f)))
        assertVec(HeadPose.IDENTITY, HeadPose.relative(HeadPose.recenter(s2w), s2w))
    }

    @Test fun glassesTurnedLeftLookLeft() {
        val ref = HeadPose.recenter(HeadPose.fromGlasses(0f, 0f, 0f, 1f))
        val q = quat(0f, 0f, 1f, 30.0)
        val view = HeadPose.relative(ref, HeadPose.fromGlasses(q[0], q[1], q[2], q[3]))
        val s = sin(PI / 6).toFloat(); val c = cos(PI / 6).toFloat()
        assertVec(floatArrayOf(-s, 0f, -c), HeadPose.apply(view, floatArrayOf(0f, 0f, -1f)))
        assertVec(floatArrayOf(0f, 1f, 0f), HeadPose.apply(view, floatArrayOf(0f, 1f, 0f)))
    }

    @Test fun glassesRecenterKeepsTheHorizon() {
        val q = quat(0f, 0f, 1f, 75.0)
        val ref = HeadPose.recenter(HeadPose.fromGlasses(q[0], q[1], q[2], q[3]))
        assertVec(HeadPose.IDENTITY, HeadPose.relative(ref, HeadPose.fromGlasses(q[0], q[1], q[2], q[3])))
        val tilt = quat(0f, 1f, 0f, 20.0)
        val both = HeadPose.multiply(HeadPose.fromQuaternion(q[0], q[1], q[2], q[3]), HeadPose.fromQuaternion(tilt[0], tilt[1], tilt[2], tilt[3]))
        val view = HeadPose.multiply(HeadPose.transpose(ref.basis), HeadPose.multiply(both, floatArrayOf(0f, 0f, -1f, -1f, 0f, 0f, 0f, 1f, 0f)))
        val ahead = HeadPose.apply(view, floatArrayOf(0f, 0f, -1f))
        assertEquals(0f, ahead[0], eps)
        assertEquals(-sin(PI / 9).toFloat(), ahead[1], eps)
    }

    @Test fun monoIsNotPartOfTheSavedSettings() {
        val c = Cardboard(enabled = true, mono = true)
        assertEquals(false, Cardboard.decode(c.encode()).mono)
    }
}
