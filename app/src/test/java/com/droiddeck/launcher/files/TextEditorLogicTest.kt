package com.droiddeck.launcher.files

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextEditorLogicTest {

    @Test
    fun nulByteMarksBinary() {
        val clean = "hello world".toByteArray()
        assertFalse(editorIsBinary(clean))
        val withNul = byteArrayOf(1, 2, 0, 3)
        assertTrue(editorIsBinary(withNul))
    }

    @Test
    fun binaryScanStopsAtSampleLimit() {
        val bytes = ByteArray(9000) { if (it == 8999) 0 else 65 }
        assertFalse(editorIsBinary(bytes))
        assertTrue(editorIsBinary(bytes, sample = 9000))
    }

    @Test
    fun utf8TextDecodesAsUtf8() {
        val decoded = decodeEditorText("你好, world".toByteArray(Charsets.UTF_8))
        assertEquals(EditorCharset.UTF8, decoded.charset)
        assertFalse(decoded.lossy)
        assertEquals("你好, world", decoded.text)
    }

    @Test
    fun gbkBytesFallBackToGb18030() {
        val gbk = "你好".toByteArray(Charset.forName("GBK"))
        val decoded = decodeEditorText(gbk)
        assertEquals(EditorCharset.GB18030, decoded.charset)
        assertFalse(decoded.lossy)
        assertEquals("你好", decoded.text)
    }

    @Test
    fun undecodableBytesStayLossyUtf8() {
        val decoded = decodeEditorText(byteArrayOf(0xFF.toByte()))
        assertEquals(EditorCharset.UTF8, decoded.charset)
        assertTrue(decoded.lossy)
    }

    @Test
    fun literalReplacementCharStaysCleanUtf8() {
        val decoded = decodeEditorText("�A".toByteArray(Charsets.UTF_8))
        assertEquals(EditorCharset.UTF8, decoded.charset)
        assertFalse(decoded.lossy)
    }

    @Test
    fun readCappedRefusesOverLimit() {
        val data = ByteArray(100) { 65 }
        assertArrayEquals(data, readCapped(ByteArrayInputStream(data), 100L))
        assertNull(readCapped(ByteArrayInputStream(data), 99L))
    }

    @Test
    fun tabsExpandToTabStops() {
        assertEquals("ab  c", expandEditorTabs("ab\tc"))
        assertEquals("    x", expandEditorTabs("\tx"))
        assertEquals("abcd    e", expandEditorTabs("abcd\te"))
        assertEquals("abc def g", expandEditorTabs("abc\tdef\tg"))
        assertEquals("a   \n    b", expandEditorTabs("a\t\n\tb"))
        assertEquals("plain text", expandEditorTabs("plain text"))
    }

    @Test
    fun lineCountCountsTrailingEmptyLine() {
        assertEquals(1, lineCountOf(""))
        assertEquals(1, lineCountOf("abc"))
        assertEquals(2, lineCountOf("a\nb"))
        assertEquals(2, lineCountOf("a\n"))
    }

    @Test
    fun offsetMapsToZeroBasedLineAndOneBasedColumn() {
        val text = "ab\ncd"
        assertEquals(0, lineIndexOfOffset(text, 0))
        assertEquals(0, lineIndexOfOffset(text, 2))
        assertEquals(1, lineIndexOfOffset(text, 3))
        assertEquals(1, lineIndexOfOffset(text, 5))
        assertEquals(1, columnOfOffset(text, 0))
        assertEquals(3, columnOfOffset(text, 2))
        assertEquals(2, columnOfOffset(text, 4))
        assertEquals(3, columnOfOffset(text, 5))
    }

    @Test
    fun findMatchesHonorsCaseAndLimit() {
        val text = "abcABCabc"
        val all = findEditorMatches(text, "abc", matchCase = false)
        assertEquals(listOf(0..2, 3..5, 6..8), all)
        val exact = findEditorMatches(text, "abc", matchCase = true)
        assertEquals(listOf(0..2, 6..8), exact)
        assertEquals(2, findEditorMatches(text, "abc", matchCase = false, limit = 2).size)
        assertEquals(emptyList<IntRange>(), findEditorMatches(text, ""))
        assertEquals(listOf(0..1), findEditorMatches("aaa", "aa"))
    }

    @Test
    fun replaceSpansEveryMatch() {
        val text = "one two one"
        val matches = findEditorMatches(text, "one", matchCase = true)
        assertEquals("1 two 1", replaceEditorMatches(text, matches, "1"))
        assertEquals(text, replaceEditorMatches(text, emptyList(), "x"))
    }

    @Test
    fun saveTargetResolvesSymbolicLink() {
        val dir = Files.createTempDirectory("editor-link").toFile()
        try {
            val target = File(dir, "real.txt").apply { writeText("hi") }
            val link = File(dir, "link.txt")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            assertEquals(target.canonicalFile, resolveEditorSaveTarget(link))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun saveTargetKeepsRegularFile() {
        val dir = Files.createTempDirectory("editor-plain").toFile()
        try {
            val plain = File(dir, "plain.txt").apply { writeText("hi") }
            assertEquals(plain, resolveEditorSaveTarget(plain))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lineStartOffsetWalksLinesAndClampsPastTheEnd() {
        val text = "ab\ncd\nef"
        assertEquals(0, lineStartOffset(text, 0))
        assertEquals(3, lineStartOffset(text, 1))
        assertEquals(6, lineStartOffset(text, 2))
        assertEquals(8, lineStartOffset(text, 3))
        assertEquals(8, lineStartOffset(text, 99))
        assertEquals(0, lineStartOffset("", 0))
        assertEquals(0, lineStartOffset("", 5))
    }

    @Test
    fun editorWindowCoversWholeLines() {
        val text = "aa\nbb\ncc"
        val window = editorWindow(text, 1, 3)
        assertEquals(1, window.startLine)
        assertEquals(3, window.endLine)
        assertEquals(3, window.startOffset)
        assertEquals(8, window.endOffset)
        assertFalse(window.isEmpty)
        assertEquals("bb\ncc", text.substring(window.startOffset, window.endOffset))

        val empty = editorWindow(text, 1, 1)
        assertTrue(empty.isEmpty)
        assertEquals(3, empty.startOffset)
        assertEquals(3, empty.endOffset)
    }

    @Test
    fun applyWindowEditSplicesOnlyTheWindow() {
        val document = "one\ntwo\nthree"
        val window = editorWindow(document, 1, 2)
        assertEquals(4, window.startOffset)
        assertEquals(8, window.endOffset)

        val inserted = applyWindowEdit(document, window, "twXo\n", 3, 3)
        assertEquals("one\ntwXo\nthree", inserted.text)
        assertEquals(7, inserted.selectionStart)
        assertEquals(7, inserted.selectionEnd)

        val deleted = applyWindowEdit(document, window, "", 0, 0)
        assertEquals("one\nthree", deleted.text)
        assertEquals(4, deleted.selectionStart)

        val tail = editorWindow("a\nb", 1, 2)
        val editedTail = applyWindowEdit("a\nb", tail, "bb", 2, 2)
        assertEquals("a\nbb", editedTail.text)
        assertEquals(4, editedTail.selectionStart)
        assertEquals(4, editedTail.selectionEnd)
    }

    @Test
    fun clampSelectionToWindowNarrowsButKeepsDirection() {
        val window = EditorWindow(1, 3, 4, 8)
        assertEquals(TextRange(4, 8), clampSelectionToWindow(window, -5, 99))
        assertEquals(TextRange(6, 6), clampSelectionToWindow(window, 6, 6))
        assertEquals(TextRange(7, 5), clampSelectionToWindow(window, 7, 5))
        assertEquals(TextRange(8, 4), clampSelectionToWindow(window, 9, 2))
        assertEquals(TextRange(0, 0), clampSelectionToWindow(EditorWindow(0, 0, 0, 0), 12, 12))
    }

    @Test
    fun firstChangedLineFindsTheSharedPrefix() {
        assertEquals(0, firstChangedLine("abc", "abd"))
        assertEquals(1, firstChangedLine("ab\ncd", "ab\ncx"))
        assertEquals(0, firstChangedLine("ab\ncd", "xb\ncd"))
        assertEquals(2, firstChangedLine("ab\ncd\nef", "ab\ncd\neg"))
        // One string a prefix of the other: the difference is past the last shared newline.
        assertEquals(1, firstChangedLine("ab\ncd", "ab\ncd\nextra"))
        assertEquals(0, firstChangedLine("ab", "ab\ncd"))
        assertEquals(0, firstChangedLine("ab\ncd", "ab"))
    }

    @Test
    fun lineAtYWalksVisualRowHeights() {
        val rows = intArrayOf(2, 1, 3)
        assertEquals(0, lineAtY(rows, 0, 0.0, 0.0, 10.0))
        assertEquals(0, lineAtY(rows, 0, 0.0, 15.0, 10.0))
        assertEquals(1, lineAtY(rows, 0, 0.0, 20.0, 10.0))
        assertEquals(1, lineAtY(rows, 0, 0.0, 25.0, 10.0))
        assertEquals(2, lineAtY(rows, 0, 0.0, 30.0, 10.0))
        assertEquals(2, lineAtY(rows, 0, 0.0, 1000.0, 10.0))
        assertEquals(0, lineAtY(rows, 2, 30.0, 5.0, 10.0))
        assertEquals(1, lineAtY(rows, 2, 30.0, 22.0, 10.0))
        assertEquals(0, lineAtY(IntArray(0), 0, 0.0, 40.0, 10.0))
        assertEquals(0, lineAtY(rows, 0, 0.0, -10.0, 10.0))
    }

    @Test
    fun rowsBetweenSumsKnownVisualRows() {
        val rows = intArrayOf(2, 1, 3)
        assertEquals(6, rowsBetween(rows, 0, 3))
        assertEquals(4, rowsBetween(rows, 1, 3))
        assertEquals(0, rowsBetween(rows, 0, 0))
        assertEquals(3, rowsBetween(rows, 2, 99))
        assertEquals(3, rowsBetween(intArrayOf(0, 2), 0, 2))
        assertEquals(0, rowsBetween(IntArray(0), 0, 5))
    }

    @Test
    fun editorInsertedTextIsTheLocalEditPayload() {
        assertEquals("x", editorInsertedText("abc", "axbc", 1, 1))
        assertEquals("", editorInsertedText("abc", "ac", 1, 2))
        assertEquals("xy", editorInsertedText("abc", "axyc", 1, 2))
        assertEquals("", editorInsertedText("abc", "abc", 1, 1))
        assertEquals("xyz", editorInsertedText("abc", "xyz", 0, 3))
        assertEquals("hi", editorInsertedText("", "hi", 0, 0))
        assertEquals("", editorInsertedText("hi", "", 0, 2))
        // The shared suffix stops before the inserted run, not at the string end.
        assertEquals("a", editorInsertedText("aab", "aaab", 1, 1))
        // A window slice sharing a suffix with the edit must not swallow the payload.
        assertEquals("a", editorInsertedText("abab", "aab", 0, 2))
    }
}
