package com.droiddeck.launcher

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.update.AppUpdates
import com.droiddeck.launcher.update.AppUpdates.Channel
import com.droiddeck.launcher.update.AppUpdates.Follow
import com.droiddeck.launcher.update.UpdateLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
        source = menu.sources.single().id
    }

    @After fun tearDown() = menu.unregister()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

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
}
