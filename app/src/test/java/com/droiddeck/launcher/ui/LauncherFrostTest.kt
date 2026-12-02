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

    private val wallpapers = listOf(null, Color.White, Color.Black, Color(0xFF808080), Color(0xFFFFE600), Color(0xFF00008B), Color(0xFF20AA96), Color(0xFFE2725B))

    private val steps = (0..FROST_MAX step FROST_STEP).toList()

    private fun look(theme: Palette, wallpaper: Color?, transparency: Int = FROST_DEFAULT, cards: Boolean = false, cardTransparency: Int = FROST_DEFAULT) =
        frostLook(theme, FrostChoice(wallpaper, transparency, cards, cardTransparency))

    private fun behind(theme: Palette, wallpaper: Color?) = wallpaper ?: if (theme.background.luminance() > 0.5f) Color.Black else Color.White

    @Test fun overADarkWallpaperTheVeilIsTheGamePagesTint() {
        assertEquals(0.58f, look(graphite, Color(0xFF101820)).veil.alpha, 0.01f)
        assertEquals(0.7f, look(whiteRed, Color(0xFFF2F2F2)).veil.alpha, 0.01f)
    }

    @Test fun aBrightWallpaperGetsAStrongerVeilUnderADarkThemeAndADarkOneNoWeakerUnderTheLightTheme() {
        assertTrue(look(graphite, Color.White).veil.alpha > look(graphite, Color(0xFF101820)).veil.alpha)
        assertTrue(look(whiteRed, Color.Black).veil.alpha >= look(whiteRed, Color(0xFFF2F2F2)).veil.alpha)
    }

    @Test fun hintTextStaysReadableOnThePageAndOnCardsAtEveryTransparency() {
        for (theme in Themes.all) for (wallpaper in wallpapers) for (t in steps) for (c in listOf(0, FROST_DEFAULT, FROST_MAX)) {
            val look = look(theme, wallpaper, t, cards = true, cardTransparency = c)
            val frosted = theme.frosted(look)
            val page = look.veil.compositeOver(behind(theme, wallpaper))
            val card = frosted.surface.compositeOver(page)
            val at = "${theme.id} $t/$c over $wallpaper"
            assertTrue("$at veil ${look.veil.alpha}", look.veil.alpha in 0.31f..0.95f)
            assertTrue("$at page", contrast(frosted.onSurfaceVariant, page) >= 4.5f)
            assertTrue("$at card", contrast(frosted.onSurfaceVariant, card) >= 4.5f)
        }
    }

    @Test fun atTheDefaultTransparencyTheVeilStaysUnderThreeQuartersOverAnyWallpaper() {
        for (theme in Themes.all) for (wallpaper in wallpapers) {
            assertTrue("${theme.id} over $wallpaper", look(theme, wallpaper, cards = true).veil.alpha <= 0.75f)
        }
        assertEquals(0.58f, look(graphite, Color(0xFF20AA96)).veil.alpha, 0.01f)
    }

    @Test fun moreTransparencyNeverThickensTheVeilOrTheCards() {
        for (theme in Themes.all) for (wallpaper in wallpapers) {
            val veils = steps.map { look(theme, wallpaper, it).veil.alpha }
            assertTrue("${theme.id} over $wallpaper: $veils", veils.zipWithNext().all { (a, b) -> b <= a + 0.005f })
            val cards = steps.map { look(theme, wallpaper, cards = true, cardTransparency = it).cardAlpha }
            assertTrue("${theme.id} cards over $wallpaper: $cards", cards.zipWithNext().all { (a, b) -> b <= a })
        }
        assertTrue(look(graphite, Color(0xFF20AA96), FROST_MAX).veil.alpha < look(graphite, Color(0xFF20AA96)).veil.alpha)
        assertTrue(look(graphite, null, FROST_MAX).veil.alpha < look(graphite, null).veil.alpha)
    }

    @Test fun anUnknownWallpaperCountsAsTheWorstOne() {
        for (t in steps) {
            assertEquals(look(graphite, Color.White, t).veil, look(graphite, null, t).veil)
            assertEquals(look(whiteRed, Color.Black, t).veil, look(whiteRed, null, t).veil)
        }
    }

    @Test fun withoutCardsTheFrostOnlyMovesHintTextTowardTheMainText() {
        val frosted = graphite.frosted(look(graphite, Color(0xFF20AA96)))
        assertEquals(graphite.background, frosted.background)
        assertEquals(graphite.surface, frosted.surface)
        assertEquals(graphite.surfaceVariant, frosted.surfaceVariant)
        assertEquals(graphite.onBackground, frosted.onBackground)
        assertTrue(frosted.onSurfaceVariant.luminance() > graphite.onSurfaceVariant.luminance())
        assertTrue(frosted.onSurfaceVariant.luminance() < graphite.onBackground.luminance())
    }

    @Test fun cardsGoSeeThroughByTheirOwnTransparencyAndAreSolidAtZero() {
        for (theme in Themes.all) {
            val frosted = theme.frosted(look(theme, Color(0xFF808080), cards = true))
            assertTrue(theme.id, frosted.surface.alpha in 0.5f..0.8f && frosted.surfaceVariant.alpha == frosted.surface.alpha)
            assertEquals(theme.surface, frosted.surface.copy(alpha = 1f))
            assertEquals(theme.background, frosted.background)
            assertEquals(1f, look(theme, Color(0xFF808080), cards = true, cardTransparency = 0).cardAlpha)
        }
    }

    @Test fun firstTurningTheFrostOnFrostsTheWallpaperAndCardsAtTheDefaults() {
        assertFalse(SessionPrefs.launcherFrost(app))
        assertTrue(SessionPrefs.frostWallpaper(app))
        assertTrue(SessionPrefs.frostCards(app))
        assertEquals(FROST_DEFAULT, SessionPrefs.frostTransparency(app))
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
