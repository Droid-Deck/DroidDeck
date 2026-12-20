package com.droiddeck.launcher.ui

import android.text.Spanned
import android.text.TextPaint
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import io.noties.markwon.core.spans.CodeSpan
import io.noties.markwon.ext.tables.TableRowSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class AgentMarkdownPaletteTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val reply = "Run `build` first\n\n| Step | Result |\n| --- | --- |\n| Build | [PR](https://github.com/owner/repo/pull/1) |\n\nDone"
    private var palette by mutableStateOf(Themes.innerGamer(0f))

    private fun View.markdownView(): TextView? = when (this) {
        is TextView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).markdownView() }
        else -> null
    }

    private fun showReply(): TextView {
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            CompositionLocalProvider(LocalPalette provides palette) { AgentMarkdown(reply, Modifier) }
        }
        compose.waitForIdle()
        return requireNotNull(root.markdownView())
    }

    private fun assertColors(view: TextView, expected: Palette) {
        assertEquals(expected.primary2.toArgb(), view.paint.linkColor)
        val code = TextPaint()
        (view.text as Spanned).getSpans(0, view.text.length, CodeSpan::class.java).single().updateDrawState(code)
        assertEquals(expected.surfaceVariant.toArgb(), code.bgColor)
    }

    @Test fun innerGamerHueStepsRecolorTheReplyWithoutRenderingItAgain() {
        val view = showReply()
        val rendered = view.tag as Spanned
        val rows = rendered.getSpans(0, rendered.length, TableRowSpan::class.java).toSet()
        assertTrue(rows.isNotEmpty())
        for (hue in listOf(3f, 90f, 180f, 357f)) {
            palette = Themes.innerGamer(hue)
            compose.waitForIdle()
            assertSame(rendered, view.tag)
            val current = view.text as Spanned
            assertEquals(rows, current.getSpans(0, current.length, TableRowSpan::class.java).toSet())
            assertColors(view, palette)
        }
    }

    @Test fun switchingThemesRendersTheReplyInTheNewColors() {
        val view = showReply()
        for (id in listOf(Themes.GRAPHITE, Themes.WHITE_RED, Themes.INNER_GAMER)) {
            val before = view.tag
            palette = Themes.byId(id)
            compose.waitForIdle()
            assertNotSame(before, view.tag)
            assertColors(view, palette)
        }
    }
}
