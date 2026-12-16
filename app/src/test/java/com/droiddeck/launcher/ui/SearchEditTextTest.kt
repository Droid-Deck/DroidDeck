package com.droiddeck.launcher.ui

import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SearchEditTextTest {
    @Test fun openingKeyboardSkipsEditorProbesButLeavesNormalFocusSearchIntact() {
        val context = RuntimeEnvironment.getApplication()
        val nextEditor = EditText(context)
        val searches = mutableListOf<Int>()
        val parent = object : FrameLayout(context) {
            override fun focusSearch(focused: View?, direction: Int): View {
                searches += direction
                return nextEditor
            }
        }
        val search = SearchEditText(context).apply {
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        parent.addView(search)
        parent.addView(nextEditor)

        val editorInfo = EditorInfo()
        assertNotNull(search.onCreateInputConnection(editorInfo))
        assertTrue(searches.isEmpty())
        assertEquals(EditorInfo.IME_ACTION_SEARCH, editorInfo.imeOptions and EditorInfo.IME_MASK_ACTION)
        assertEquals(0, editorInfo.imeOptions and
            (EditorInfo.IME_FLAG_NAVIGATE_NEXT or EditorInfo.IME_FLAG_NAVIGATE_PREVIOUS))

        assertSame(nextEditor, search.focusSearch(View.FOCUS_DOWN))
        assertSame(nextEditor, search.focusSearch(View.FOCUS_UP))
        assertEquals(listOf(View.FOCUS_DOWN, View.FOCUS_UP), searches)
    }
}
