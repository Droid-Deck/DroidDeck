package com.droiddeck.launcher

import android.content.Intent
import androidx.compose.ui.geometry.Rect
import com.droiddeck.launcher.core.SteamIntegration
import com.droiddeck.launcher.frontend.GameRequest
import com.droiddeck.launcher.session.LaunchCoordinator
import com.droiddeck.launcher.stores.steam.SteamClientSignIn
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun aReplacementIntentCancelsAFloodedSteamStoreSignIn() {
        val signIn = Intent(activity, SessionActivity::class.java)
            .putExtra(SteamClientSignIn.EXTRA_STORE_SIGN_IN, true)
        val floodType = Class.forName("com.droiddeck.launcher.FrontEndActivity\$PendingFlood")
        val constructor = floodType.getDeclaredConstructor(Rect::class.java, Intent::class.java).apply { isAccessible = true }
        val pendingFlood = constructor.newInstance(Rect(0f, 0f, 8f, 8f), signIn)
        constructor.isAccessible = false
        val setFlood = FrontEndActivity::class.java.getDeclaredMethod("setFlood", floodType).apply { isAccessible = true }
        setFlood.invoke(activity, pendingFlood)
        setFlood.isAccessible = false
        assertTrue(SteamClientSignIn.arm(activity))

        deliver(Intent(activity, FrontEndActivity::class.java).setAction(SteamIntegration.ACTION_SETUP))
        val callback = FrontEndActivity::class.java.getDeclaredMethod("launchFlooded", floodType).apply { isAccessible = true }
        try {
            callback.invoke(activity, pendingFlood)
        } finally {
            callback.isAccessible = false
        }

        assertFalse(activity.getSharedPreferences("stores", android.content.Context.MODE_PRIVATE)
            .getBoolean("steam_client_sign_in_pending", false))
        val getFlood = FrontEndActivity::class.java.getDeclaredMethod("getFlood").apply { isAccessible = true }
        assertNull(getFlood.invoke(activity))
        getFlood.isAccessible = false
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aReplayedSteamSignInRequestDoesNotSupersedeAQueuedLaunch() {
        val ticket = coordinator.beginLaunch()
        activity.getSharedPreferences("stores", android.content.Context.MODE_PRIVATE).edit()
            .putString("steam_client_sign_in_open_request", "new-request")
            .commit()
        val replay = Intent(activity, FrontEndActivity::class.java)
            .setAction(SteamClientSignIn.ACTION_OPEN)
            .putExtra("com.droiddeck.launcher.extra.STEAM_STORE_SIGN_IN_REQUEST", "consumed-request")

        deliver(replay)

        assertTrue(coordinator.isCurrent(ticket))
        assertNull(shadowOf(activity).nextStartedActivity)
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
