package com.droiddeck.launcher

import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.core.SteamIntegration
import com.droiddeck.launcher.frontend.GameRequest
import com.droiddeck.launcher.session.LaunchCoordinator
import com.droiddeck.launcher.session.LaunchTicket
import com.droiddeck.launcher.session.QueuedLaunch
import com.droiddeck.launcher.session.SessionService
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * A replacement activity intent invalidates everything this activity has not dispatched yet: a
 * resolved but unhandled game link, and an accepted launch that is still waiting for its session.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class FrontEndIntentSupersedeTest {
    private lateinit var activity: FrontEndActivity
    private lateinit var coordinator: LaunchCoordinator<Intent, GameRequest>

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        coordinator = ReflectionHelpers.getField(activity, "launchCoordinator")
    }

    @Test
    fun aReplacementIntentDropsAResolvedPendingLink() {
        val owner = Intent(activity, FrontEndActivity::class.java)
        val ticket = coordinator.beginLink(owner)
        assertTrue(coordinator.resolve(ticket, GameRequest(id = "app")))

        supersede()

        assertFalse(coordinator.hasPending())
        assertNull(coordinator.pendingLink())
    }

    @Test
    fun aReplacementIntentInvalidatesAnAcceptedLaunch() {
        val ticket = coordinator.beginLaunch()
        assertTrue(coordinator.isCurrent(ticket))

        supersede()

        assertFalse(coordinator.isCurrent(ticket))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun anActionSetupIntentSupersedesTheGameLinkItReplaced() {
        val owner = Intent(activity, FrontEndActivity::class.java)
        val ticket = coordinator.beginLink(owner)
        assertTrue(coordinator.resolve(ticket, GameRequest(id = "app")))

        deliver(Intent(activity, FrontEndActivity::class.java).setAction(SteamIntegration.ACTION_SETUP))

        assertFalse(coordinator.hasPending())
        assertFalse(coordinator.isCurrent(ticket))
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aReplacementSetupIntentCancelsADeferredCompatLaunch() {
        val protons = ReflectionHelpers.getField<ProtonMenu>(activity, "protons")
        ReflectionHelpers.setField(activity, "compatLaunchVisible", true)
        protons.protonBusyId = "droiddeck"
        protons.protonStage = "Downloading Proton"
        try {
            activity.startActivity(
                Intent(activity, SessionActivity::class.java)
                    .putExtra(SessionService.EXTRA_STEAM_URL, "steam://rungameid/42"),
            )
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(ReflectionHelpers.callInstanceMethod<Any?>(activity, "getCompatLaunch") != null)

            deliver(Intent(activity, FrontEndActivity::class.java).setAction(SteamIntegration.ACTION_SETUP))

            assertNull(ReflectionHelpers.callInstanceMethod<Any?>(activity, "getCompatLaunch"))
            assertNull(ReflectionHelpers.getField<Any?>(activity, "compatLaunchPoll"))

            protons.protonBusyId = null
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            ReflectionHelpers.callInstanceMethod<Void>(activity, "cancelCompatLaunch")
            protons.protonBusyId = null
            protons.protonStage = null
        }
    }

    @Test
    fun startingDesktopSupersedesAPreparingGameTicket() {
        val gameTicket = coordinator.beginLaunch()
        assertTrue(coordinator.isCurrent(gameTicket))

        ReflectionHelpers.callInstanceMethod<Boolean>(activity, "startDesktopSession")

        assertFalse(coordinator.isCurrent(gameTicket))
        val launched = shadowOf(activity).nextStartedActivity
        assertEquals(SessionService.MODE_DESKTOP, launched?.getStringExtra(SessionService.EXTRA_MODE))
    }

    @Test
    fun launchingAProgramSupersedesAPreparingGameTicket() {
        val gameTicket = coordinator.beginLaunch()
        assertTrue(coordinator.isCurrent(gameTicket))

        ReflectionHelpers.callInstanceMethod<Void>(
            activity,
            "launchProgram",
            ReflectionHelpers.ClassParameter.from(String::class.java, "/usr/bin/app"),
            ReflectionHelpers.ClassParameter.from(Array<String>::class.java, arrayOf("--flag")),
        )

        assertFalse(coordinator.isCurrent(gameTicket))
        val launched = shadowOf(activity).nextStartedActivity
        assertEquals(SessionService.MODE_RUN, launched?.getStringExtra(SessionService.EXTRA_MODE))
        assertEquals("/usr/bin/app", launched?.getStringExtra(SessionService.EXTRA_PROGRAM))
    }

    @Test
    fun staleThawTicketDoesNotRestoreSnapshot() {
        val thawTicket = coordinator.beginLaunch()
        coordinator.beginLaunch()
        assertFalse(coordinator.isCurrent(thawTicket))

        val started = ReflectionHelpers.callInstanceMethod<Boolean>(
            activity,
            "thawSession",
            ReflectionHelpers.ClassParameter.from(String::class.java, "slot-1"),
            ReflectionHelpers.ClassParameter.from(
                com.droiddeck.launcher.session.LaunchTicket::class.java,
                thawTicket,
            ),
        )

        assertFalse(started)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aQueuedGateLaunchSurvivesAnIntentWithNoAction() {
        val queued = ReflectionHelpers.getField<QueuedLaunch<Intent>>(activity, "queuedLaunch")
        val next = Intent(activity, SessionActivity::class.java)
        queued.queue(next, System.currentTimeMillis())
        activity.intent = Intent(activity, FrontEndActivity::class.java)

        supersede()

        assertSame(next, queued.launch)
    }

    @Test
    fun aConfirmedSwitchSurvivesAnIntentWithNoAction() {
        val next = Intent(activity, SessionActivity::class.java)
        ReflectionHelpers.callInstanceMethod<Void>(
            activity,
            "awaitSessionEnd",
            ReflectionHelpers.ClassParameter.from(Intent::class.java, next),
            ReflectionHelpers.ClassParameter.from(Long::class.java, Long.MAX_VALUE),
        )
        val poll = ReflectionHelpers.getField<Runnable>(activity, "switchPoll")
        activity.intent = Intent(activity, FrontEndActivity::class.java)
        try {
            supersede()

            assertSame(next, ReflectionHelpers.getField<Intent>(activity, "switchingTo"))
            assertSame(poll, ReflectionHelpers.getField<Runnable>(activity, "switchPoll"))
        } finally {
            ReflectionHelpers.getField<Handler>(activity, "ui").removeCallbacks(poll)
        }
    }

    /** The system hands the same intent back when it rebuilds the activity, for example on rotation. */
    @Test
    fun aHandledSettingsLinkIsNotReadAsAGameLinkWhenTheActivityIsRebuilt() {
        val link = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("droiddeck://settings/launcher"))

        read(link)
        assertEquals(Intent.ACTION_MAIN, link.action)
        read(link, fresh = false)

        assertFalse(ReflectionHelpers.getField(activity, "gameLinkReading"))
    }

    @Test
    fun aHandledSettingsLinkDoesNotStartTheStartupSession() = assertNoStartupSessionAfter("droiddeck://settings/launcher")

    @Test
    fun aHandledUpdateLinkDoesNotStartTheStartupSession() = assertNoStartupSessionAfter("droiddeck://update/pr-1")

    @Test
    fun aNexusSignInLinkDoesNotStartTheStartupSession() =
        assertNoStartupSessionAfter(com.droiddeck.launcher.nexus.NexusOAuth.REDIRECT + "?code=c&state=s")

    @Test
    fun aNexusModLinkDoesNotStartTheStartupSession() {
        try {
            assertNoStartupSessionAfter("nxm://skyrimspecialedition/mods/1/files/2?key=k&expires=3&user_id=4")
        } finally {
            com.droiddeck.launcher.nexus.NexusInstaller.incoming = null
        }
    }

    /** Marked as coming from Recents, so the sign-in and update links are handled without going online. */
    private fun assertNoStartupSessionAfter(url: String) {
        com.droiddeck.launcher.session.SessionPrefs.setStartupSession(activity, com.droiddeck.launcher.session.SessionPrefs.STARTUP_STEAM)
        try {
            val link = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            activity.intent = link

            read(link)
            assertEquals(Intent.ACTION_MAIN, link.action)
            ReflectionHelpers.callInstanceMethod<Void>(activity, "startSteamAtStartupIfEnabled",
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))

            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(ReflectionHelpers.getField(activity, "shortcutLaunch"))
        } finally {
            com.droiddeck.launcher.session.SessionPrefs.setStartupSession(activity, com.droiddeck.launcher.session.SessionPrefs.STARTUP_OFF)
        }
    }

    private fun read(intent: Intent, fresh: Boolean = true) {
        ReflectionHelpers.callInstanceMethod<Void>(activity, "readGameIntent",
            ReflectionHelpers.ClassParameter.from(Intent::class.java, intent),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, fresh))
    }

    @Test
    fun aSupersededPreparationKeepsTheMarkerOfTheNewerOne() {
        val older = coordinator.beginLaunch()
        val newer = coordinator.beginLaunch()
        ReflectionHelpers.callInstanceMethod<Void>(activity, "setPreparingLaunches",
            ReflectionHelpers.ClassParameter.from(Map::class.java, mapOf("game" to newer)))

        finishPreparing(older)
        assertEquals(mapOf("game" to newer), preparing())
        finishPreparing(newer)
        assertTrue(preparing().isEmpty())
    }

    private fun preparing(): Map<String, LaunchTicket> =
        ReflectionHelpers.callInstanceMethod(activity, "getPreparingLaunches")

    private fun finishPreparing(ticket: LaunchTicket) {
        ReflectionHelpers.callInstanceMethod<Void>(activity, "finishPreparing",
            ReflectionHelpers.ClassParameter.from(String::class.java, "game"),
            ReflectionHelpers.ClassParameter.from(LaunchTicket::class.java, ticket))
    }

    private fun supersede() {
        ReflectionHelpers.callInstanceMethod<Void>(activity, "supersedeUncommittedLaunch")
    }

    /** onNewIntent() is protected, which is exactly how the platform delivers a replacement intent. */
    private fun deliver(intent: Intent) {
        val method = FrontEndActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
        method.isAccessible = true
        try {
            method.invoke(activity, intent)
        } finally {
            method.isAccessible = false
        }
    }
}
