package com.droiddeck.launcher

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.droiddeck.launcher.update.AppUpdates
import com.droiddeck.launcher.update.AppUpdates.Channel
import com.droiddeck.launcher.update.AppUpdates.Follow
import com.droiddeck.launcher.update.UpdateLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class UpdatesMenuTest {
    private val lookups = ArrayList<Runnable>()
    private lateinit var menu: UpdatesMenu

    @Before
    fun setUp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        menu = UpdatesMenu(activity, Handler(Looper.getMainLooper()), lookups::add) {
            AppUpdates.Catalog(null, null, emptyList(), 0L)
        }
        menu.start()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun aLinkThatWaitsForAnInstallOpensAfterAnOlderLookupEnds() {
        menu.open(UpdateLink.Test(1))
        menu.stage = "downloading"
        menu.open(UpdateLink.Test(2))

        lookups.removeAt(0).run()
        idle()
        assertNotEquals(Follow(Channel.TEST, 1), menu.follow)

        menu.stage = null
        idle()
        lookups.single().run()
        idle()
        assertEquals(Follow(Channel.TEST, 2), menu.follow)
    }

    @Test
    fun aChannelPickedWhileALinkWaitsWins() {
        menu.stage = "downloading"
        menu.open(UpdateLink.Test(1))
        menu.actions().onFollow(Follow(Channel.STABLE))

        menu.stage = null
        idle()
        assertTrue(lookups.isEmpty())
        assertEquals(Follow(Channel.STABLE), menu.follow)
    }
}
