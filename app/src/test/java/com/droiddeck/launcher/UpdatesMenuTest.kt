package com.droiddeck.launcher

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.ResolveInfo
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.update.AppUpdates
import com.droiddeck.launcher.update.AppUpdates.Channel
import com.droiddeck.launcher.update.AppUpdates.Follow
import com.droiddeck.launcher.update.SelfInstaller
import com.droiddeck.launcher.update.UpdateLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class UpdatesMenuTest {
    private val lookups = ArrayList<Runnable>()
    private lateinit var menu: UpdatesMenu
    private lateinit var activity: Activity
    private lateinit var source: String

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        menu = UpdatesMenu(activity, Handler(Looper.getMainLooper()), lookups::add) { _, selected, _ ->
            AppUpdates.Catalog(null, null, emptyList(), 0L, sourceId = selected.id, catalogBranch = selected.catalogBranch)
        }
        menu.start()
        ReflectionHelpers.setField(menu, "lastCheck", System.currentTimeMillis())
        source = menu.sources.single().id
    }

    @After fun tearDown() = menu.unregister()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun registerSystemInstaller(): Intent {
        val pkg = "com.android.packageinstaller"
        val cls = "com.android.packageinstaller.InstallStart"
        val pm = shadowOf(activity.packageManager)
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            flags = ApplicationInfo.FLAG_SYSTEM
        }
        val actInfo = ActivityInfo().apply {
            packageName = pkg
            name = cls
            applicationInfo = appInfo
        }
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL").setComponent(ComponentName(pkg, cls))
        pm.addResolveInfoForIntent(confirm, ResolveInfo().apply { activityInfo = actInfo })
        pm.installPackage(android.content.pm.PackageInfo().apply {
            packageName = pkg
            applicationInfo = appInfo
        })
        return confirm
    }

    private fun sendInstallStatus(sessionId: Int, status: Int, confirm: Intent? = null) {
        val broadcast = Intent(SelfInstaller.ACTION_STATUS).apply {
            setPackage(activity.packageName)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
            putExtra(PackageInstaller.EXTRA_STATUS, status)
            if (confirm != null) putExtra(Intent.EXTRA_INTENT, confirm)
        }
        activity.sendBroadcast(broadcast)
        idle()
    }

    @Test
    fun aLinkThatWaitsForAnInstallOpensAfterAnOlderLookupEnds() {
        menu.open(UpdateLink.Test(1))
        menu.stage = "downloading"
        menu.open(UpdateLink.Test(2))

        lookups.removeAt(0).run()
        idle()
        assertNotEquals(Follow(Channel.TEST, 1, source), menu.follow)

        menu.stage = null
        idle()
        lookups.single().run()
        idle()
        assertEquals(Follow(Channel.TEST, 2, source), menu.follow)
    }

    @Test
    fun aHiddenSourceCannotPublishALinkLookupOrChangeTheFollowedChannel() {
        val before = menu.follow
        menu.open(UpdateLink.Test(1))
        lookups.single().run()
        AppUpdates.saveSources(activity, menu.sources.map { it.copy(hidden = true) })
        idle()
        assertEquals(before, menu.follow)
        assertNull(menu.catalog)
        assertEquals(activity.getString(R.string.upd_no_download), menu.error)
    }

    @Test
    fun officialInstallLinksCannotOpenASameNumberedForkBuild() {
        val fork = RepositorySources.source("owner/fork-ci")
        AppUpdates.saveSources(activity, listOf(menu.sources.single().copy(hidden = true), fork))
        val selected = Follow(Channel.STABLE, sourceId = fork.id)
        AppUpdates.setFollow(activity, selected)
        menu.unregister()
        menu.start()
        menu.open(UpdateLink.Test(1054))

        assertTrue(lookups.isEmpty())
        assertEquals(selected, menu.follow)
        assertTrue(menu.error.orEmpty().contains(AppUpdates.sourceBuiltIns().single()))
    }

    @Test
    fun officialLinksAcceptAnExplicitSelectionOfTheCompiledFeed() {
        AppUpdates.saveSources(activity, menu.sources.map { it.copy(catalogBranch = BuildConfig.UPDATE_CATALOG_BRANCH) })
        menu.open(UpdateLink.Test(1054))
        lookups.single().run()
        idle()
        assertEquals(Follow(Channel.TEST, 1054, source), menu.follow)
        assertEquals(BuildConfig.UPDATE_CATALOG_BRANCH, menu.catalog?.catalogBranch)
    }

    @Test
    fun officialInstallLinksLeaveAnAlternateCatalogBranchAlone() {
        val alternate = if (BuildConfig.UPDATE_CATALOG_BRANCH == "preview-builds") "dev" else "preview-builds"
        AppUpdates.saveSources(activity, menu.sources.map { it.copy(catalogBranch = alternate) })
        val before = menu.follow
        menu.open(UpdateLink.Preview(null))

        assertTrue(lookups.isEmpty())
        assertEquals(before, menu.follow)
        assertTrue(menu.error.orEmpty().contains(AppUpdates.sourceBuiltIns().single()))
    }

    @Test
    fun savingSourcesCancelsALinkQueuedBehindAnInstall() {
        menu.stage = "downloading"
        menu.open(UpdateLink.Test(1))
        AppUpdates.saveSources(activity, menu.sources.map { it.copy(hidden = true) })
        menu.actions().onSourcesChanged()
        menu.stage = null
        idle()
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun aChannelPickedWhileALinkWaitsWins() {
        menu.stage = "downloading"
        menu.open(UpdateLink.Test(1))
        menu.actions().onFollow(Follow(Channel.STABLE))

        menu.stage = null
        idle()
        assertTrue(lookups.isEmpty())
        assertEquals(Follow(Channel.STABLE, sourceId = source), menu.follow)
    }

    @Test
    fun confirmationPromptWhilePausedIsDeferredUntilResume() {
        val confirm = registerSystemInstaller()
        ReflectionHelpers.setField(menu, "session", 7)
        menu.onResume()
        menu.onPause()

        sendInstallStatus(7, PackageInstaller.STATUS_PENDING_USER_ACTION, confirm)

        assertEquals(activity.getString(R.string.upd_stage_confirm), menu.stage)
        assertNull(shadowOf(activity).nextStartedActivity)

        menu.onResume()
        val launched = shadowOf(activity).nextStartedActivity
        assertNotNull(launched)
        assertEquals(confirm.component, launched.component)

        menu.onResume()
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun confirmationPromptWhileResumedStartsImmediately() {
        val confirm = registerSystemInstaller()
        ReflectionHelpers.setField(menu, "session", 9)
        menu.onResume()

        sendInstallStatus(9, PackageInstaller.STATUS_PENDING_USER_ACTION, confirm)

        val launched = shadowOf(activity).nextStartedActivity
        assertNotNull(launched)
        assertEquals(confirm.component, launched.component)
    }

    @Test
    fun failureWhileDeferredClearsPendingConfirm() {
        val confirm = registerSystemInstaller()
        ReflectionHelpers.setField(menu, "session", 11)
        menu.onPause()

        sendInstallStatus(11, PackageInstaller.STATUS_PENDING_USER_ACTION, confirm)
        assertNull(shadowOf(activity).nextStartedActivity)

        sendInstallStatus(11, PackageInstaller.STATUS_FAILURE_ABORTED)
        assertNull(menu.stage)

        menu.onResume()
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
