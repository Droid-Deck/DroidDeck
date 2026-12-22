package com.droiddeck.launcher

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.core.SteamIntegration
import com.droiddeck.launcher.frontend.GameRequest
import com.droiddeck.launcher.runtime.FileLock
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.LaunchCoordinator
import com.droiddeck.launcher.session.LaunchTicket
import com.droiddeck.launcher.session.QueuedLaunch
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.store.UserAppsState
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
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

    @Test
    fun aSetupIntentTakesAwayTheQuestionOfTheLaunchItReplaces() = withMigratableApp("setup") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }

        deliver(Intent(activity, FrontEndActivity::class.java).setAction(SteamIntegration.ACTION_SETUP))

        assertNull(UserAppsState.migrationAsk)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun anAppFoundLateDoesNotReplaceANewerLaunch() = withMigratableApp("late") { key ->
        open(activity, key)
        ReflectionHelpers.callInstanceMethod<Boolean>(activity, "startDesktopSession")
        assertEquals(SessionService.MODE_DESKTOP, shadowOf(activity).nextStartedActivity?.getStringExtra(SessionService.EXTRA_MODE))

        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-app-link" } }

        assertNull(UserAppsState.migrationAsk)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun theLaunchBehindTheQuestionIsTakenOverByTheRecreatedLauncher() = withMigratableApp("again") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }
        val state = Bundle()
        ReflectionHelpers.callInstanceMethod<Void>(activity, "saveLauncherState", ReflectionHelpers.ClassParameter.from(Bundle::class.java, state))
        ReflectionHelpers.callInstanceMethod<Void>(activity, "onDestroy")
        assertNull(UserAppsState.migrationAsk)
        val next = Robolectric.buildActivity(FrontEndActivity::class.java).get()

        ReflectionHelpers.callInstanceMethod<Void>(next, "restoreUserAppLaunch", ReflectionHelpers.ClassParameter.from(Bundle::class.java, state))
        waitFor { UserAppsState.migrationAsk != null }
        UserAppsState.answerMigration(next, false)

        assertEquals(SessionService.MODE_RUN, shadowOf(next).nextStartedActivity?.getStringExtra(SessionService.EXTRA_MODE))
        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-apps-asked" } }
    }

    @Test
    fun aLaunchThatWentAheadIsNotRestoredFromAnEarlierState() = withMigratableApp("once") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }
        val state = Bundle()
        ReflectionHelpers.callInstanceMethod<Void>(activity, "saveLauncherState", ReflectionHelpers.ClassParameter.from(Bundle::class.java, state))
        UserAppsState.answerMigration(activity, false)
        assertEquals(SessionService.MODE_RUN, shadowOf(activity).nextStartedActivity?.getStringExtra(SessionService.EXTRA_MODE))
        val next = Robolectric.buildActivity(FrontEndActivity::class.java).get()

        ReflectionHelpers.callInstanceMethod<Void>(next, "restoreUserAppLaunch", ReflectionHelpers.ClassParameter.from(Bundle::class.java, state))

        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-app-link" || it.name == "user-apps-asked" } }
        assertNull(UserAppsState.migrationAsk)
        assertNull(shadowOf(next).nextStartedActivity)
    }

    @Test
    fun aLaunchThatWaitedWhenTheProcessEndedIsAskedAboutAgain() = withMigratableApp("ended") { key ->
        for ((age, asked) in listOf(0L to true, 16 * 60_000L to false)) {
            open(activity, key)
            waitFor { UserAppsState.migrationAsk != null }
            val state = Bundle()
            ReflectionHelpers.callInstanceMethod<Void>(activity, "saveLauncherState", ReflectionHelpers.ClassParameter.from(Bundle::class.java, state))
            UserAppsState.dropMigrationAsk(activity)
            state.putString("process", "another")
            state.putLong("user_app_launch_at", state.getLong("user_app_launch_at") - age)
            val next = Robolectric.buildActivity(FrontEndActivity::class.java).get()

            ReflectionHelpers.callInstanceMethod<Void>(next, "restoreUserAppLaunch", ReflectionHelpers.ClassParameter.from(Bundle::class.java, state))
            waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-app-link" } }

            assertEquals(asked, UserAppsState.migrationAsk != null)
            UserAppsState.dropMigrationAsk(next)
        }
    }

    private fun saved(on: FrontEndActivity) = Bundle().also {
        ReflectionHelpers.callInstanceMethod<Void>(on, "saveLauncherState", ReflectionHelpers.ClassParameter.from(Bundle::class.java, it))
        UserAppsState.dropMigrationAsk(on)
    }

    private fun restored(state: Bundle): FrontEndActivity = Robolectric.buildActivity(FrontEndActivity::class.java).get().also {
        ReflectionHelpers.callInstanceMethod<Void>(it, "restoreUserAppLaunch", ReflectionHelpers.ClassParameter.from(Bundle::class.java, state))
        waitFor { Thread.getAllStackTraces().keys.none { t -> t.name == "user-app-link" } }
    }

    @Test
    fun aRestoredLaunchStaysSavedUntilItGoesAhead() = withMigratableApp("twice") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }
        val state = saved(activity)
        UserAppsState.dropMigrationAsk(restored(state))

        val next = restored(state)
        assertTrue(UserAppsState.migrationAsk != null)
        UserAppsState.answerMigration(next, false)
        assertEquals(SessionService.MODE_RUN, shadowOf(next).nextStartedActivity?.getStringExtra(SessionService.EXTRA_MODE))
        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-apps-asked" } }

        assertNull(shadowOf(restored(state)).nextStartedActivity)
    }

    @Test
    fun aLaunchSavedBeforeItsAppIsFoundIsNotForALaterImport() = withMigratableApp("reused") { key ->
        open(activity, key)
        val state = saved(activity)
        File(LinuxRuntime.rootDir(activity), "opt/appimages/user/reused/.instance").writeText("later")
        activity.finish()
        val next = restored(state)
        assertNull(UserAppsState.migrationAsk)
        assertNull(shadowOf(next).nextStartedActivity)
    }

    @Test
    fun aLaunchOfAnImportWithoutAnInstanceIsSavedForThatImport() = withMigratableApp("untold") { key ->
        val instance = File(LinuxRuntime.rootDir(activity), "opt/appimages/user/untold/.instance")
        instance.delete()
        open(activity, key)
        val state = saved(activity)
        activity.finish()
        val next = restored(state)
        assertTrue(UserAppsState.migrationAsk != null)
        UserAppsState.dropMigrationAsk(next)
        instance.writeText("later")
        assertNull(shadowOf(restored(state)).nextStartedActivity)
        assertNull(UserAppsState.migrationAsk)
    }

    @Test
    fun aLinkToWhatIsNoImportWritesNothing() = withMigratableApp("some") { _ ->
        val imports = File(LinuxRuntime.rootDir(activity), "opt/appimages/user")
        File(imports, "some/sub").mkdirs()
        for (id in listOf("..", ".", "", "some/sub")) open(activity, "appimage:$id")
        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-app-link" } }
        for (dir in listOf(imports.parentFile, imports, File(imports, "some/sub"))) assertFalse(File(dir, ".instance").exists())
    }

    @Test
    fun aLaunchOfNoImportIsNotSaved() {
        open(activity, "appimage:none")
        assertFalse(saved(activity).containsKey("user_app_launch"))
    }

    @Test
    fun twoLaunchersKeepALaunchEach() = withMigratableApp("each") { key ->
        val other = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        val states = listOf(activity, other).map {
            open(it, key)
            waitFor { UserAppsState.migrationAsk != null }
            saved(it)
        }
        for (state in states) {
            val next = restored(state)
            assertTrue(UserAppsState.migrationAsk != null)
            UserAppsState.dropMigrationAsk(next)
        }
    }

    @Test
    fun aRestoredLaunchDoesNotStartALaterImport() = withMigratableApp("later") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }
        val state = saved(activity)
        File(LinuxRuntime.rootDir(activity), "opt/appimages/user/later/.instance").writeText("another")

        val next = restored(state)

        assertNull(UserAppsState.migrationAsk)
        assertNull(shadowOf(next).nextStartedActivity)
    }

    @Test
    fun aMigrationThatFailedIsAskedAboutAgain() = withMigratableApp("asked") { key ->
        val migration = UserAppsState.migration
        UserAppsState.migration = { _, _, _ -> "no network" }
        try {
            repeat(2) {
                open(activity, key)
                waitFor { UserAppsState.migrationAsk != null }
                UserAppsState.answerMigration(activity, true)
                waitFor { UserAppsState.working == null }
                assertEquals(SessionService.MODE_RUN, shadowOf(activity).nextStartedActivity?.getStringExtra(SessionService.EXTRA_MODE))
            }
            assertFalse(File(LinuxRuntime.rootDir(activity), "opt/appimages/user/asked/migrate-asked").exists())
        } finally {
            UserAppsState.migration = migration
        }
    }

    @Test
    fun aMigrationToAnotherReleaseIsAskedAboutWithThatRelease() = withMigratableApp("newer") { key ->
        val migration = UserAppsState.migration
        val updating = UserAppsState.updating
        val release = com.droiddeck.launcher.runtime.UserApps.Release("2", "", "a.AppImage", "https://example.com/a.AppImage")
        val installed = mutableListOf<String>()
        UserAppsState.migration = { _, _, _ -> throw com.droiddeck.launcher.runtime.UserApps.OtherRelease(com.droiddeck.launcher.runtime.UserApps.UpdateCheck.Available(release)) }
        UserAppsState.updating = { _, _, agreed, _ -> installed += agreed.tag; null }
        try {
            open(activity, key)
            waitFor { UserAppsState.migrationAsk != null }
            assertNull(UserAppsState.migrationAsk?.release)
            UserAppsState.answerMigration(activity, true)
            waitFor { UserAppsState.migrationAsk != null }
            assertEquals("2", UserAppsState.migrationAsk?.release?.tag)
            assertEquals(emptyList<String>(), installed)
            assertNull(shadowOf(activity).nextStartedActivity)
            UserAppsState.answerMigration(activity, true)
            waitFor { UserAppsState.working == null }
            assertEquals(listOf("2"), installed)
            assertEquals(SessionService.MODE_RUN, shadowOf(activity).nextStartedActivity?.getStringExtra(SessionService.EXTRA_MODE))
        } finally {
            UserAppsState.migration = migration
            UserAppsState.updating = updating
            UserAppsState.forgetCheck(key)
        }
    }

    @Test
    fun aLaunchStaysSavedUntilItsSessionHasBegun() = withMigratableApp("begun") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }
        val id = Bundle().also {
            ReflectionHelpers.callInstanceMethod<Void>(activity, "saveLauncherState", ReflectionHelpers.ClassParameter.from(Bundle::class.java, it))
        }.getString("user_app_launch_id")!!
        val onDisk = { activity.getSharedPreferences("user_app_launches", 0).contains(id) }
        UserAppsState.answerMigration(activity, false)
        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-apps-asked" } }
        assertEquals(id, shadowOf(activity).nextStartedActivity?.getStringExtra(SessionActivity.EXTRA_USER_APP_LAUNCH))
        assertTrue(onDisk())
        assertFalse(FrontEndActivity.SavedUserAppLaunches.has(activity, id))
        FrontEndActivity.SavedUserAppLaunches.finish(activity, id)
        assertFalse(onDisk())
    }

    @Test
    fun aQuestionThatIsOpenIsNotReplacedByAnotherLaunchers() = withMigratableApp("open") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }
        val asked = UserAppsState.migrationAsk
        val other = Robolectric.buildActivity(FrontEndActivity::class.java).get()
        open(other, key)
        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-app-link" } }
        assertTrue(asked === UserAppsState.migrationAsk)
        assertNull(shadowOf(other).nextStartedActivity)
        UserAppsState.answerMigration(activity, false)
        assertEquals(SessionService.MODE_RUN, shadowOf(activity).nextStartedActivity?.getStringExtra(SessionService.EXTRA_MODE))
        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-apps-asked" } }
    }

    @Test
    fun aLaunchNamesTheImportItIsFor() = withMigratableApp("named") { key ->
        open(activity, key)
        waitFor { UserAppsState.migrationAsk != null }
        UserAppsState.answerMigration(activity, false)
        assertEquals("named", shadowOf(activity).nextStartedActivity?.getStringExtra(SessionService.EXTRA_PROGRAM_INSTANCE))
        waitFor { Thread.getAllStackTraces().keys.none { it.name == "user-apps-asked" } }
    }

    private fun open(on: FrontEndActivity, key: String) {
        ReflectionHelpers.callInstanceMethod<Void>(on, "handleUserAppLink", ReflectionHelpers.ClassParameter.from(String::class.java, key))
    }

    private fun waitFor(done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue(System.currentTimeMillis() < until)
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** An imported AppImage from before images were kept, which asks at its first launch. */
    private fun withMigratableApp(id: String, test: (String) -> Unit) {
        val root = LinuxRuntime.rootDir(activity)
        val dir = File(root, "opt/appimages/user/$id")
        val take = FileLock.take
        FileLock.take = { java.io.Closeable {} }  // the app's own needs its native library
        try {
            File(dir, "app-1").mkdirs()
            File(dir, "app-1/AppRun").writeText("")
            Files.createSymbolicLink(File(dir, "app").toPath(), Paths.get("app-1"))
            for ((name, text) in mapOf("name" to id, ".instance" to id, "github-repo" to "a/b", "github-asset" to "a.AppImage")) File(dir, name).writeText(text)
            test("appimage:$id")
        } finally {
            FileLock.take = take
            UserAppsState.dropMigrationAsk(activity)
            root.deleteRecursively()
        }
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
