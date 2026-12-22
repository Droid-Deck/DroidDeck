package com.droiddeck.launcher.nexus

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NexusModsFilterTest {
    private fun adultFilter(filter: org.json.JSONObject) = filter.optJSONArray("adultContent")?.getJSONObject(0)?.get("value")

    private val skyrim = NexusGames.Game(1704, "skyrimspecialedition", "Skyrim Special Edition")

    @Test
    fun adultModsAreLeftOutUnlessAskedFor() {
        assertEquals(false, adultFilter(NexusMods.filter(skyrim, "")))
        assertEquals(false, adultFilter(NexusMods.filter(skyrim, "skse")))
        assertEquals(false, adultFilter(NexusMods.filter(skyrim, "https://www.nexusmods.com/skyrimspecialedition/mods/198")))
        assertFalse(NexusMods.filter(skyrim, "", adult = true).has("adultContent"))
    }

    @Test
    fun aModNumberSearchSendsStringIdsWithTheGame() {
        val filter = NexusMods.filter(skyrim, "198")
        assertEquals("1704", filter.getJSONArray("gameId").getJSONObject(0).get("value"))
        assertEquals("198", filter.getJSONArray("modId").getJSONObject(0).get("value"))
        assertFalse(filter.has("nameStemmed"))
    }

    @Test
    fun showingAdultModsIsOffUntilTurnedOn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        NexusPrefs.load(context)
        assertFalse(NexusPrefs.showAdult.value)
        NexusPrefs.setShowAdult(context, true)
        assertTrue(context.getSharedPreferences("nexus", Context.MODE_PRIVATE).getBoolean("show_adult", false))
        NexusPrefs.setShowAdult(context, false)
        assertFalse(NexusPrefs.showAdult.value)
    }
}
