package com.droiddeck.launcher.discord

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DiscordPresenceTest {
    @Test
    fun aSteamGameShowsAsTheStatusWithItsStoreArt() {
        val activity = DiscordPresence.activity(DiscordPresence.Status("Hades", null, 1145360), 1_700_000_000_000)

        assertEquals("DroidDeck", activity.getString("name"))
        assertEquals(0, activity.getInt("type"))
        assertEquals("Hades", activity.getString("details"))
        assertEquals(2, activity.getInt("status_display_type"))
        assertEquals(1_700_000_000_000, activity.getJSONObject("timestamps").getLong("start"))
        val assets = activity.getJSONObject("assets")
        assertEquals("https://cdn.cloudflare.steamstatic.com/steam/apps/1145360/header.jpg", assets.getString("large_image"))
        assertEquals("Hades", assets.getString("large_text"))
        assertTrue(assets.getString("small_image").endsWith("/artwork/discord/droiddeck-icon.png"))
    }

    @Test
    fun steamArtKeepsAsciiDigitsInAnArabicLocale() {
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG-u-nu-arab"))
            val assets = DiscordPresence.activity(DiscordPresence.Status("Hades", null, 1145360), 0).getJSONObject("assets")
            assertEquals("https://cdn.cloudflare.steamstatic.com/steam/apps/1145360/header.jpg", assets.getString("large_image"))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    @Test
    fun aGameWithoutSteamArtUsesTheDroidDeckIcon() {
        val assets = DiscordPresence.activity(DiscordPresence.Status("Dolphin", null, null), 0).getJSONObject("assets")

        assertTrue(assets.getString("large_image").endsWith("/artwork/discord/droiddeck-icon.png"))
        assertFalse(assets.has("small_image"))
    }

    @Test
    fun outsideAGameTheStatusStaysTheAppWithWhatTheUserIsDoing() {
        val activity = DiscordPresence.activity(DiscordPresence.Status(null, "In Steam", null), 0)

        assertEquals("In Steam", activity.getString("details"))
        assertFalse(activity.has("status_display_type"))
    }

    @Test
    fun framesAreSetActivityCommandsAndNullClears() {
        val set = JSONObject(DiscordRpc.frame(JSONObject().put("details", "Hades")))
        val clear = JSONObject(DiscordRpc.frame(null))

        assertEquals("SET_ACTIVITY", set.getString("cmd"))
        assertEquals(0, set.getJSONObject("args").getInt("pid"))
        assertEquals("Hades", set.getJSONObject("args").getJSONObject("activity").getString("details"))
        assertTrue(set.getString("nonce").isNotEmpty())
        assertTrue(clear.getJSONObject("args").isNull("activity"))
        assertTrue(clear.getJSONObject("args").has("activity"))
    }
}
