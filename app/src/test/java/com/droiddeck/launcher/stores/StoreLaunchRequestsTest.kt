package com.droiddeck.launcher.stores

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class StoreLaunchRequestsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun clearAccount() {
        StoreAccounts.clear(app, Store.EA)
    }

    @Test fun anEaLauncherNeedsAnOfferAndAnAccount() {
        fun reason(offer: String) = StoreLaunchRequests.handle(app,
            JSONObject().put("op", "ea-launcher").put("offers", org.json.JSONArray().put(offer))).getString("reason")
        assertTrue(reason("../OFB-EAST:1") == "no-offer")
        assertTrue(reason("OFB-EAST:12345") == "sign-in-expired")
    }

    @Test fun eaSignedInReflectsAccountState() {
        val signedOut = StoreLaunchRequests.handle(app, JSONObject().put("op", "ea-signed-in"))
        assertTrue(signedOut.getBoolean("ok"))
        assertFalse(signedOut.getBoolean("signedIn"))

        val future = System.currentTimeMillis() + 3_600_000L
        StoreAccounts.write(app, Store.EA, JSONObject()
            .put("access_token", "tok")
            .put("refresh_token", "ref")
            .put("expires_at", future)
            .put("user_id", "1001")
            .put("persona_id", "2002")
            .put("display_name", "Player")
            .put("ea_id", "player"))
        val signedIn = StoreLaunchRequests.handle(app, JSONObject().put("op", "ea-signed-in"))
        assertTrue(signedIn.getBoolean("ok"))
        assertTrue(signedIn.getBoolean("signedIn"))

        StoreAccounts.write(app, Store.EA, JSONObject()
            .put("access_token", "tok")
            .put("refresh_token", "ref")
            .put("expires_at", System.currentTimeMillis() - 10_000L)
            .put("user_id", "1001")
            .put("refresh_rejected", true))
        val rejected = StoreLaunchRequests.handle(app, JSONObject().put("op", "ea-signed-in"))
        assertTrue(rejected.getBoolean("ok"))
        assertFalse(rejected.getBoolean("signedIn"))
    }
}
