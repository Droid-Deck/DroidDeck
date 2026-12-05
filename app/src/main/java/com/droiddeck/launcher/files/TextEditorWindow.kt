package com.droiddeck.launcher.files

import androidx.compose.ui.text.TextRange

/** Offset of the first character of the zero-based [line], clamped to the end of the text. */
internal fun lineStartOffset(text: String, line: Int): Int {
    var at = 0
    var current = 0
    while (current < line) {
        val next = text.indexOf('\n', at)
        if (next < 0) return text.length
        at = next + 1
        current++
    }
    return at
}

/**
 * A contiguous run of whole logical lines. The editor renders one window at a time so a multi
 * megabyte document never reaches Compose's text layout.
 */
internal data class EditorWindow(
    val startLine: Int,
    val endLine: Int,
    val startOffset: Int,
    val endOffset: Int,
) {
    val isEmpty: Boolean get() = endLine <= startLine
}

internal fun editorWindow(text: String, startLine: Int, endLine: Int): EditorWindow {
    val start = lineStartOffset(text, startLine)
    val end = lineStartOffset(text, endLine)
    return EditorWindow(startLine, endLine, start, end)
}

/** An edit made inside a window, expressed against the whole document. */
internal data class EditorEdit(val text: String, val selectionStart: Int, val selectionEnd: Int)

internal fun applyWindowEdit(
    document: String,
    window: EditorWindow,
    editedWindow: String,
    selectionStart: Int,
    selectionEnd: Int,
): EditorEdit = EditorEdit(
    text = document.substring(0, window.startOffset) + editedWindow + document.substring(window.endOffset),
    selectionStart = window.startOffset + selectionStart,
    selectionEnd = window.startOffset + selectionEnd,
)

/**
 * The text [new] makes of [old] with [selectionStart,selectionEnd) replaced: the edit payload when
 * only a window slice of the document is compared, so an edit against a selection reaching outside
 * the window can be applied to the document selection instead. The payload is derived from the
 * field's clamped selection boundaries rather than a string diff, because a window starting with
 * `abab` whose first `ab` is edited into `aab` shares its suffix with the old slice and a diff
 * would report the inserted `a` as nothing.
 */
internal fun editorInsertedText(
    old: String,
    new: String,
    selectionStart: Int,
    selectionEnd: Int,
): String {
    val head = selectionStart.coerceIn(0, old.length)
    val tail = old.length - selectionEnd.coerceIn(0, old.length)
    val from = head.coerceAtMost(new.length)
    val to = (new.length - tail).coerceIn(from, new.length)
    return new.substring(from, to)
}

/**
 * A selection expressed against the whole document, narrowed to what the window can show. Endpoints
 * are clamped but never swapped: a selection dragged right to left has to stay reversed.
 */
internal fun clampSelectionToWindow(window: EditorWindow, selectionStart: Int, selectionEnd: Int): TextRange =
    TextRange(
        selectionStart.coerceIn(window.startOffset, window.endOffset),
        selectionEnd.coerceIn(window.startOffset, window.endOffset),
    )

/**
 * Zero-based line where [old] and [new] first differ. The shared prefix before that point holds the
 * same newlines in both strings, so measurements taken for earlier lines still describe [new].
 */
internal fun firstChangedLine(old: String, new: String): Int {
    val limit = minOf(old.length, new.length)
    var at = 0
    while (at < limit && old[at] == new[at]) at++
    var line = 0
    for (index in 0 until at) if (old[index] == '\n') line++
    return line
}

/**
 * Zero-based line whose row contains the pixel [offsetY], walking from [fromLine], a line known to
 * start at [fromY]. [rows] must hold the visual row count of every line up to the result.
 */
internal fun lineAtY(
    rows: IntArray,
    fromLine: Int,
    fromY: Double,
    offsetY: Double,
    rowHeight: Double,
): Int {
    if (rows.isEmpty()) return 0
    var line = fromLine.coerceIn(0, rows.size - 1)
    var y = fromY
    while (line > 0 && y > offsetY) {
        line--
        y -= rows[line] * rowHeight
    }
    while (line + 1 < rows.size && y + rows[line] * rowHeight <= offsetY) {
        y += rows[line] * rowHeight
        line++
    }
    return line
}

/** Visual rows occupied by the lines in [from, until). Unknown (zero) rows count as one. */
internal fun rowsBetween(rows: IntArray, from: Int, until: Int): Int {
    var total = 0
    for (line in from until until) {
        if (line in rows.indices) total += maxOf(1, rows[line])
    }
    return total
}
