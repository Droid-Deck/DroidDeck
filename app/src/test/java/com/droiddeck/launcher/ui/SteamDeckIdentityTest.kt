package com.droiddeck.launcher.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SettingsReset
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h960dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SteamDeckIdentityTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun steamSheetPersistsOptInAndSupportsReset() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        val key = "steamDeckIdentity"
        prefs.edit().remove(key).commit()
        assertFalse(SessionPrefs.steamDeckIdentity(context))
        compose.setContent {
            DroidDeckTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ModeSheetRows(
                        ModeSettings(mode = SessionService.MODE_STEAM, resolution = "auto", hdr = false,
                            hdrReason = null, touchMode = "auto", suspendPolicy = "auto", oscMode = "auto",
                            directAudio = null, mic = null, steamClientArch = "arm64"),
                        ModeSettingsActions(onResolution = {}, onHdr = {}, onTouch = {}, onSuspendPolicy = {},
                            onOsc = {}, onInputSettings = {}, onDirectAudio = {}, onMic = {}, onDismiss = {}),
                        SheetTab.STEAM,
                    )
                }
            }
        }
        val toggle = compose.onNodeWithTag("setting-steam-deck-identity")
        toggle.performScrollTo().performClick()
        compose.runOnIdle { assertTrue(prefs.getBoolean(key, false)) }
        toggle.performClick()
        compose.runOnIdle { assertFalse(prefs.getBoolean(key, true)) }
        assertTrue(SettingsReset.isSessionSetting(key))
        assertTrue(SettingsIndex.search(context, "Steam Deck").any {
            it.place == SettingsPlace.SHEET && it.title == R.string.mode_steam_deck_identity
        })
    }
}
