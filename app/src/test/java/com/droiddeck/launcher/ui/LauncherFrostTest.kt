package com.droiddeck.launcher.ui

import android.app.Activity
import android.content.Context
import android.view.WindowManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.droiddeck.launcher.session.SessionPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherFrostTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val graphite get() = Themes.byId(Themes.GRAPHITE)
    private val whiteRed get() = Themes.byId(Themes.WHITE_RED)

    @Before fun clear() {
        app.getSharedPreferences("session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun contrast(a: Color, b: Color) = (maxOf(a.luminance(), b.luminance()) + 0.05f) / (minOf(a.luminance(), b.luminance()) + 0.05f)

    private val wallpapers = listOf(Color.White, Color.Black, Color(0xFF808080), Color(0xFFFFE600), Color(0xFF00008B), Color(0xFF20AA96), Color(0xFFE2725B))

    private val steps = (0..FROST_MAX step FROST_STEP).toList()

    private fun look(theme: Palette, transparency: Int = FROST_WALLPAPER_DEFAULT, cards: Boolean = false, cardTransparency: Int = FROST_DEFAULT) =
        frostLook(theme, FrostChoice(transparency, cards, cardTransparency))

    @Test fun hintTextStaysReadableOnThePageAndOnCardsOverAnyPartOfAnyWallpaper() {
        for (theme in Themes.all) for (t in steps) for (c in listOf(0, FROST_DEFAULT, FROST_MAX)) {
            val look = look(theme, t, cards = true, cardTransparency = c)
            val frosted = theme.frosted(look)
            assertTrue("${theme.id} $t/$c veil ${look.veil.alpha}", look.veil.alpha in 0.31f..0.95f)
            for (wallpaper in wallpapers) {
                val page = look.veil.compositeOver(wallpaper)
                val card = frosted.surface.compositeOver(page)
                val at = "${theme.id} $t/$c over $wallpaper"
                assertTrue("$at page", contrast(frosted.onSurfaceVariant, page) >= 4.5f)
                assertTrue("$at card", contrast(frosted.onSurfaceVariant, card) >= 4.5f)
            }
        }
    }

    private fun custom(bg: Color, text: Color) = Palette(
        "custom", graphite.label, graphite.detail,
        background = bg, surface = bg, surfaceVariant = bg, line = bg, line2 = bg,
        onBackground = text, onSurfaceVariant = text,
        primary = text, primary2 = text, onPrimary = bg, signal = text, good = text,
    )

    @Test fun aMidGreyCustomPaletteStaysReadableOverBlackAndWhiteWallpaper() {
        val grey = custom(Color(0xFF999999), Color.Black)
        val look = look(grey, cards = false)
        for (wallpaper in listOf(Color.Black, Color.White)) {
            assertTrue("over $wallpaper", contrast(Color.Black, look.veil.compositeOver(wallpaper)) >= 4.5f)
        }
    }

    @Test fun whenNoTintIsReadableTheVeilTurnsSolid() {
        val dim = custom(Color.Black, Color(0xFF777777))
        assertEquals(1f, look(dim, cards = false).veil.alpha)
    }

    @Test fun aTintThatLosesTheTextOverOneWallpaperTurnsSolid() {
        val grey = custom(Color.Black, Color(0xFF757575))
        val look = look(grey, cards = false)
        for (wallpaper in listOf(Color.Black, Color.White)) {
            assertTrue("over $wallpaper", contrast(Color(0xFF757575), look.veil.compositeOver(wallpaper)) >= 4.5f)
        }
    }

    @Test fun atTheDefaultTransparencyTheVeilStaysUnderThreeQuarters() {
        for (theme in Themes.all) assertTrue(theme.id, look(theme, cards = true).veil.alpha <= 0.75f)
    }

    @Test fun moreTransparencyNeverThickensTheVeilOrTheCards() {
        for (theme in Themes.all) {
            val veils = steps.map { look(theme, it).veil.alpha }
            assertTrue("${theme.id}: $veils", veils.zipWithNext().all { (a, b) -> b <= a + 0.005f })
            val cards = steps.map { look(theme, cards = true, cardTransparency = it).cardAlpha }
            assertTrue("${theme.id} cards: $cards", cards.zipWithNext().all { (a, b) -> b <= a })
        }
        assertTrue(look(graphite, FROST_MAX).veil.alpha < look(graphite).veil.alpha)
        assertTrue(look(whiteRed, FROST_MAX).veil.alpha < look(whiteRed).veil.alpha)
    }

    @Test fun withoutCardsTheFrostOnlyMovesHintTextTowardTheMainText() {
        val frosted = graphite.frosted(look(graphite))
        assertEquals(graphite.background, frosted.background)
        assertEquals(graphite.surface, frosted.surface)
        assertEquals(graphite.surfaceVariant, frosted.surfaceVariant)
        assertEquals(graphite.onBackground, frosted.onBackground)
        assertTrue(frosted.onSurfaceVariant.luminance() > graphite.onSurfaceVariant.luminance())
        assertTrue(frosted.onSurfaceVariant.luminance() < graphite.onBackground.luminance())
    }

    @Test fun cardsGoSeeThroughByTheirOwnTransparencyAndAreSolidAtZero() {
        for (theme in Themes.all) {
            val frosted = theme.frosted(look(theme, cards = true))
            assertTrue(theme.id, frosted.surface.alpha in 0.5f..0.8f && frosted.surfaceVariant.alpha == frosted.surface.alpha)
            assertEquals(theme.surface, frosted.surface.copy(alpha = 1f))
            assertEquals(theme.background, frosted.background)
            assertEquals(1f, look(theme, cards = true, cardTransparency = 0).cardAlpha)
        }
    }

    @Test fun firstTurningTheFrostOnFrostsTheWallpaperAndCardsAtTheDefaults() {
        assertFalse(SessionPrefs.launcherFrost(app))
        assertTrue(SessionPrefs.frostWallpaper(app))
        assertTrue(SessionPrefs.frostCards(app))
        assertEquals(FROST_WALLPAPER_DEFAULT, SessionPrefs.frostTransparency(app))
        assertEquals(FROST_DEFAULT, SessionPrefs.frostCardTransparency(app))
        SessionPrefs.setLauncherFrost(app, true)
        SessionPrefs.setFrostWallpaper(app, false)
        SessionPrefs.setFrostCards(app, false)
        SessionPrefs.setFrostTransparency(app, 999)
        SessionPrefs.setFrostCardTransparency(app, -5)
        assertTrue(SessionPrefs.launcherFrost(app))
        assertFalse(SessionPrefs.frostWallpaper(app))
        assertFalse(SessionPrefs.frostCards(app))
        assertEquals(FROST_MAX, SessionPrefs.frostTransparency(app))
        assertEquals(0, SessionPrefs.frostCardTransparency(app))
    }

    @Test fun searchFindsTheFrostOnlyWhereSettingsShowsIt() {
        val frosted = SettingsIndex.entries.single { it.frost }
        assertTrue(frosted in SettingsIndex.search(app, "transparency", frost = true))
        assertFalse(frosted in SettingsIndex.search(app, "transparency", frost = false))
        assertTrue(SettingsIndex.search(app, "theme", frost = false).isNotEmpty())
    }

    @Test fun theWindowIsPreparedWhileBlurIsOffAndShowsNoWallpaperUntilShown() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val frost = LauncherFrost(activity)
        val flags = WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        frost.prepare(true)
        assertFalse(frost.available)
        assertTrue(frost.prepared)
        assertEquals(0, activity.window.attributes.flags and flags)
        frost.show(true)
        assertEquals(flags, activity.window.attributes.flags and flags)
    }

    @Test fun aWindowThatWasNotPreparedKeepsItsBackgroundAndShowsNoWallpaper() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val before = activity.window.decorView.background
        val frost = LauncherFrost(activity)
        frost.prepare(false)
        frost.show(true)
        assertFalse(frost.prepared)
        assertEquals(before, activity.window.decorView.background)
        assertEquals(0, activity.window.attributes.flags and (WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER or WindowManager.LayoutParams.FLAG_BLUR_BEHIND))
    }
}
