package com.droiddeck.launcher.files

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.focusGlide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val EDITOR_FONT_SIZE_SP = 13
internal const val EDITOR_LINE_HEIGHT_SP = 18
internal const val EDITOR_TAB_WIDTH = 4
internal const val EDITOR_MAX_OPEN_BYTES = 4L * 1024 * 1024
internal const val EDITOR_MAX_EDIT_BYTES = 512L * 1024

/** Rows measured per call, so no single layout ever spans the document. */
private const val EDITOR_ROW_BATCH = 4096
/** Lines the caret may sit outside the window before the view follows it instead. */
private const val EDITOR_CARET_MARGIN_LINES = 16
/** Compose's Constraints reject a single dimension of 262144px, so the origin spacer is split. */
private const val EDITOR_SPACER_CHUNK_PX = 200_000f

internal enum class EditorCharset(val label: String, private val charsetName: String) {
    UTF8("UTF-8", "UTF-8"),
    GB18030("GB18030", "GB18030"),
    ;

    val charset: Charset get() = Charset.forName(charsetName)
}

internal enum class EditorLock { NONE, BINARY, TOO_LARGE, PERMISSION, LOSSY }

internal enum class EditorLoadState { LOADING, READY, TOO_LARGE, UNREADABLE }

internal data class DecodedEditorText(val text: String, val charset: EditorCharset, val lossy: Boolean)

internal fun editorIsBinary(bytes: ByteArray, sample: Int = 8192): Boolean {
    val limit = minOf(bytes.size, sample)
    for (i in 0 until limit) if (bytes[i].toInt() == 0) return true
    return false
}

private fun strictDecode(bytes: ByteArray, charset: Charset): String? = try {
    charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (e: CharacterCodingException) {
    null
}

internal fun decodeEditorText(bytes: ByteArray): DecodedEditorText {
    strictDecode(bytes, Charsets.UTF_8)?.let { return DecodedEditorText(it, EditorCharset.UTF8, false) }
    strictDecode(bytes, EditorCharset.GB18030.charset)?.let { return DecodedEditorText(it, EditorCharset.GB18030, false) }
    return DecodedEditorText(String(bytes, Charsets.UTF_8), EditorCharset.UTF8, true)
}

internal fun resolveEditorSaveTarget(file: File): File {
    val isLink = runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
    if (!isLink) return file
    // rename(2) replaces the link itself, so stage next to and rename onto the real target
    return runCatching { file.canonicalFile }.getOrDefault(file)
}

internal fun readCapped(input: InputStream, limit: Long): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return out.toByteArray()
        total += n
        if (total > limit) return null
        out.write(buffer, 0, n)
    }
}

internal fun expandEditorTabs(text: String, width: Int = EDITOR_TAB_WIDTH): String {
    if (text.indexOf('\t') < 0) return text
    val out = StringBuilder(text.length)
    var column = 0
    for (c in text) {
        when (c) {
            '\n' -> {
                out.append(c)
                column = 0
            }
            '\t' -> {
                val pad = width - (column % width)
                repeat(pad) { out.append(' ') }
                column += pad
            }
            else -> {
                out.append(c)
                column++
            }
        }
    }
    return out.toString()
}

internal fun lineCountOf(text: String): Int {
    var lines = 1
    for (i in text.indices) if (text[i] == '\n') lines++
    return lines
}

internal fun lineIndexOfOffset(text: String, offset: Int): Int {
    val end = offset.coerceIn(0, text.length)
    var line = 0
    var i = 0
    while (i < end) {
        if (text[i] == '\n') line++
        i++
    }
    return line
}

internal fun columnOfOffset(text: String, offset: Int): Int {
    val end = offset.coerceIn(0, text.length)
    var start = end
    while (start > 0 && text[start - 1] != '\n') start--
    return end - start + 1
}

internal fun findEditorMatches(
    text: String,
    query: String,
    matchCase: Boolean = false,
    limit: Int = 10000,
): List<IntRange> {
    if (query.isEmpty()) return emptyList()
    val out = ArrayList<IntRange>()
    var at = 0
    while (out.size < limit) {
        val found = text.indexOf(query, at, ignoreCase = !matchCase)
        if (found < 0) break
        out.add(found until found + query.length)
        at = found + query.length
    }
    return out
}

internal fun replaceEditorMatches(text: String, matches: List<IntRange>, replacement: String): String {
    if (matches.isEmpty()) return text
    val out = StringBuilder(text.length)
    var cursor = 0
    for (m in matches) {
        if (m.first < cursor || m.last >= text.length) continue
        out.append(text, cursor, m.first).append(replacement)
        cursor = m.last + 1
    }
    out.append(text, cursor, text.length)
    return out.toString()
}

/** Visual row count per logical line. Zero means "not measured yet". */
private class EditorRowCounts {
    var counts: IntArray = IntArray(0)
        private set

    /** Drops every measurement, keeping the first [keep] lines that the edit cannot have touched. */
    fun reset(size: Int, keep: Int = 0) {
        val preserved = keep.coerceIn(0, minOf(size, counts.size))
        counts = IntArray(size).also {
            if (preserved > 0) counts.copyInto(it, 0, 0, preserved)
        }
    }

    /** Drops measurements from [from] on while resizing to [size]; the prefix stays valid. */
    fun invalidateFrom(from: Int, size: Int) {
        val preserved = from.coerceIn(0, minOf(size, counts.size))
        counts = IntArray(size).also {
            if (preserved > 0) counts.copyInto(it, 0, 0, preserved)
        }
    }

    operator fun get(index: Int): Int = counts[index]

    operator fun set(index: Int, value: Int) {
        counts[index] = value
    }

    val size: Int get() = counts.size
}

@Composable
internal fun TextEditorScreen(
    file: File,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    var text by remember { mutableStateOf("") }
    var selection by remember { mutableStateOf(TextRange.Zero) }
    var composing by remember { mutableStateOf<TextRange?>(null) }
    var loadState by remember { mutableStateOf(EditorLoadState.LOADING) }
    var lock by remember { mutableStateOf(EditorLock.NONE) }
    var charset by remember { mutableStateOf(EditorCharset.UTF8) }
    var saveTarget by remember { mutableStateOf<File?>(null) }
    var dirty by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var showDiscard by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var replacement by remember { mutableStateOf("") }
    var matchCase by remember { mutableStateOf(false) }
    var matchIndex by remember { mutableIntStateOf(0) }

    // Only a slice of the document reaches Compose's text layout at a time; yTop is the absolute
    // pixel position of the window's first line, kept in Double so scrolling never drifts.
    var window by remember { mutableStateOf(EditorWindow(0, 0, 0, 0)) }
    var yTop by remember { mutableDoubleStateOf(0.0) }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    // Which window and edit the layout was produced for. A window rebuilt back to line 0 must not
    // read row positions from the window it replaced, so yOfLine only trusts a matching key.
    var layoutKey by remember { mutableStateOf<Pair<EditorWindow, Int>?>(null) }
    var editVersion by remember { mutableIntStateOf(0) }
    var viewportHeight by remember { mutableIntStateOf(0) }
    var viewportWidth by remember { mutableIntStateOf(0) }
    // The field width the row counts in rowCounts were measured at. The physical layout can
    // report a new width one frame before fieldWidthPx propagates, so onTextLayout only writes
    // counts while this agrees with the width the field is laid out at; until the width effect
    // below has rebuilt the counts for the new width, the old width's numbers stay readable.
    var rewrapWidth by remember { mutableStateOf(Float.NaN) }

    val scrollState = rememberScrollState()
    val rowCounts = remember { EditorRowCounts() }
    val textMeasurer = rememberTextMeasurer()

    // The field lays lines out from an sp line height, so every position has to come from the same
    // px value or system font scaling shifts the window origin and the gutter.
    val lineHeightPx = with(density) { EDITOR_LINE_HEIGHT_SP.sp.toPx() }
    val lineHeightDp = with(density) { lineHeightPx.toDp() }
    val totalLines = remember(text) { lineCountOf(text) }
    val cursorLine = lineIndexOfOffset(text, selection.end)
    val cursorColumn = columnOfOffset(text, selection.end)
    val matches = remember(text, query, matchCase) { findEditorMatches(text, query, matchCase) }
    val readOnly = lock != EditorLock.NONE
    val bodyStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = EDITOR_FONT_SIZE_SP.sp,
        lineHeight = EDITOR_LINE_HEIGHT_SP.sp,
        color = MaterialTheme.colorScheme.onBackground,
    )
    val gutterStyle = bodyStyle.copy(fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val digitWidthPx = remember(gutterStyle) { textMeasurer.measure("0", gutterStyle).size.width.toFloat() }
    val gutterWidth = with(density) {
        val digits = totalLines.coerceAtLeast(1).toString().length
        maxOf(40.dp, (digitWidthPx * digits).toDp() + 18.dp)
    }
    val gutterWidthPx = with(density) { gutterWidth.toPx() }
    val fieldWidthPx = if (viewportWidth > 0) {
        // Exactly what BasicTextField gets after the gutter padding: measuring any wider than the
        // field wraps lines that the field would keep on one row.
        (viewportWidth - gutterWidthPx).coerceAtLeast(1f)
    } else {
        1000f
    }

    // Documents the editor could fully edit before are laid out whole, which keeps select all,
    // copy and search working document-wide; only the larger read-only ones are windowed.
    fun isWindowed() = text.length > EDITOR_MAX_EDIT_BYTES

    fun measureRowSlice(from: Int, until: Int) {
        if (from >= until) return
        val start = lineStartOffset(text, from)
        val end = lineStartOffset(text, until)
        val block = text.substring(start, end)
        if (block.isEmpty()) {
            for (line in from until until) rowCounts[line] = 1
            return
        }
        val result = textMeasurer.measure(
            text = AnnotatedString(block),
            style = bodyStyle,
            constraints = Constraints(maxWidth = fieldWidthPx.roundToInt().coerceAtLeast(1)),
            maxLines = Int.MAX_VALUE,
            overflow = TextOverflow.Clip,
            softWrap = true,
        )
        // Walk the slice once instead of calling lineStartOffset per line, which rescans the
        // document from the start each time and turns a large file into quadratic work.
        var at = start
        for (line in from until until) {
            val lineStart = at - start
            val nextBreak = text.indexOf('\n', at)
            at = if (nextBreak < 0) text.length else nextBreak + 1
            val lineEnd = at - start
            // The last character, not the offset past it: getLineForOffset(text.length) lands on the
            // final row, which would undercount a wrapped final line by one.
            rowCounts[line] = maxOf(
                1,
                result.getLineForOffset(maxOf(lineStart, lineEnd - 1)) - result.getLineForOffset(lineStart) + 1,
            )
        }
    }

    fun ensureRows(from: Int, until: Int) {
        val limit = minOf(until, rowCounts.size)
        var at = maxOf(0, from)
        while (at < limit) {
            if (rowCounts[at] != 0) {
                at++
                continue
            }
            var unknownEnd = at
            while (unknownEnd < limit && rowCounts[unknownEnd] == 0) unknownEnd++
            var slice = at
            while (slice < unknownEnd) {
                val sliceEnd = minOf(unknownEnd, slice + EDITOR_ROW_BATCH)
                measureRowSlice(slice, sliceEnd)
                slice = sliceEnd
            }
            at = unknownEnd
        }
    }

    fun rowsOf(line: Int): Int {
        if (line !in 0 until rowCounts.size) return 1
        if (rowCounts[line] == 0) ensureRows(line, line + 1)
        return maxOf(1, rowCounts[line])
    }

    fun yOfLine(line: Int): Double {
        if (window.isEmpty) return 0.0
        // With the window anchored at line 0 the layout already holds absolute positions, which is
        // how whole-document rendering reveals a line without measuring anything.
        val layout = textLayout
        val key = layoutKey
        if (layout != null && key != null && key.first == window && key.second == editVersion &&
            window.startLine == 0 && line in window.startLine until window.endLine
        ) {
            val local = lineStartOffset(text, line) - window.startOffset
            if (local in 0..layout.layoutInput.text.length) {
                return layout.getLineTop(layout.getLineForOffset(local)).toDouble()
            }
        }
        val target = line.coerceIn(0, maxOf(0, rowCounts.size - 1))
        val rowHeight = lineHeightPx.toDouble()
        if (target > window.startLine) {
            ensureRows(window.startLine, target)
            var y = yTop
            for (at in window.startLine until target) y += maxOf(1, rowCounts[at]) * rowHeight
            return y
        }
        if (target < window.startLine) {
            ensureRows(target, window.startLine)
            var y = yTop
            for (at in target until window.startLine) y -= maxOf(1, rowCounts[at]) * rowHeight
            return y
        }
        return yTop
    }

    /**
     * Rebuilds the window around the line at the top of the viewport. The window always spans a few
     * viewports of wrapped rows, so neither the text field nor the gutter ever sees more than that.
     */
    fun rewindow(topLine: Int, topY: Double, caretLine: Int) {
        // rowCounts is resized in the same synchronous step as text, so it is always the live line
        // count: a captured count goes stale the moment an edit changes the number of lines.
        val rowCount = rowCounts.size
        if (rowCount <= 0) return
        if (!isWindowed()) {
            val whole = editorWindow(text, 0, rowCount)
            if (whole != window) window = whole
            if (yTop != 0.0) yTop = 0.0
            return
        }
        val rowHeight = lineHeightPx.toDouble()
        val viewportRows = max(1, ceil(max(viewportHeight, 1200) / lineHeightPx).toInt())
        val above = viewportRows * 2
        val below = viewportRows * 3

        var start = topLine.coerceIn(0, rowCount - 1)
        var y = topY
        var collected = 0
        while (start > 0 && collected < above) {
            val from = max(0, start - EDITOR_ROW_BATCH)
            ensureRows(from, start)
            while (start > from && collected < above) {
                start--
                val rows = maxOf(1, rowCounts[start])
                collected += rows
                y -= rows * rowHeight
            }
        }

        var end = min(rowCount, start + 1)
        var covered = 0
        if (topLine in 0 until rowCount) {
            ensureRows(topLine, min(rowCount, topLine + EDITOR_ROW_BATCH))
            covered = maxOf(1, rowCounts[topLine])
            end = topLine + 1
            while (end < rowCount && covered < below) {
                val to = min(rowCount, end + EDITOR_ROW_BATCH)
                ensureRows(end, to)
                while (end < to && covered < below) {
                    covered += maxOf(1, rowCounts[end])
                    end++
                }
            }

            // A single logical line can wrap past the budget itself. The scroll walk below stops
            // on such a line with nothing rendered after it, so grow the window until the lines
            // after the giant one fill a viewport; otherwise scrolling clamps at the window edge
            // and the next line can never enter the window.
            var extended = true
            while (extended) {
                extended = false
                var giant = -1
                for (at in end - 1 downTo topLine) {
                    if (maxOf(1, rowCounts[at]) > below - viewportRows) giant = at
                }
                if (giant < 0) break
                var after = 0
                for (at in giant + 1 until end) after += maxOf(1, rowCounts[at])
                if (after >= viewportRows) break
                val to = min(rowCount, end + EDITOR_ROW_BATCH)
                ensureRows(end, to)
                while (end < to && after < viewportRows) {
                    after += maxOf(1, rowCounts[end])
                    end++
                    extended = true
                }
            }
        }

        // The caret has to be part of the rendered text, but only when it is close: reaching any
        // further would grow the window back towards the whole document.
        if (caretLine >= end && caretLine < end + EDITOR_CARET_MARGIN_LINES) {
            ensureRows(end, min(rowCount, caretLine + 1))
            end = min(rowCount, caretLine + 1)
        } else if (caretLine < start && start - caretLine <= EDITOR_CARET_MARGIN_LINES) {
            ensureRows(caretLine, start)
            for (at in caretLine until start) y -= maxOf(1, rowCounts[at]) * rowHeight
            start = caretLine
        }

        if (end <= start) end = min(rowCount, start + 1)
        val next = editorWindow(text, start, end)
        if (next != window) window = next
        if (y != yTop) yTop = y
    }

    /**
     * Absolute pixel Y of the top of the row the caret sits on. A logical line can wrap well past
     * the viewport, so revealing the whole line would scroll the caret back out of view.
     */
    fun caretRowTop(line: Int): Double {
        val layout = textLayout
        val key = layoutKey
        if (layout != null && key != null && key.first == window && key.second == editVersion &&
            line in window.startLine until window.endLine
        ) {
            val local = selection.end - window.startOffset
            if (local in 0..layout.layoutInput.text.length) {
                return yTop + layout.getLineTop(layout.getLineForOffset(local)).toDouble()
            }
        }
        val lineTop = yOfLine(line)
        if (rowsOf(line) <= 1) return lineTop
        val lineStart = lineStartOffset(text, line)
        val lineEnd = lineStartOffset(text, line + 1)
        if (lineEnd <= lineStart) return lineTop
        val measured = textMeasurer.measure(
            text = AnnotatedString(text.substring(lineStart, lineEnd)),
            style = bodyStyle,
            constraints = Constraints(maxWidth = fieldWidthPx.roundToInt().coerceAtLeast(1)),
            maxLines = Int.MAX_VALUE,
            overflow = TextOverflow.Clip,
            softWrap = true,
        )
        if (measured.lineCount == 0) return lineTop
        val local = (selection.end - lineStart).coerceIn(0, lineEnd - lineStart)
        val row = measured.getLineForOffset(local).coerceIn(0, measured.lineCount - 1)
        return lineTop + measured.getLineTop(row).toDouble()
    }

    suspend fun revealLine(line: Int) {
        if (viewportHeight <= 0) return
        val caretTop = caretRowTop(line)
        val caretBottom = caretTop + lineHeightPx.toDouble()
        val current = scrollState.value.toDouble()
        val viewport = viewportHeight.toDouble()
        val target = when {
            caretTop < current -> caretTop
            caretBottom > current + viewport -> caretBottom - viewport
            else -> return
        }.roundToInt().coerceAtLeast(0)

        if (scrollState.maxValue < target) {
            // The window was just rebuilt around this line, so its content height is not laid out
            // yet and scrollTo would clamp to the old range.
            withTimeoutOrNull(1_000) {
                snapshotFlow { scrollState.maxValue }.first { it >= target }
            }
        }
        val clamped = target.coerceAtMost(scrollState.maxValue)
        if (clamped != scrollState.value) scrollState.scrollTo(clamped)
    }

    // Every path that replaces the document has to rebuild the window offsets against the new text,
    // otherwise substring() runs on stale offsets.
    fun commitDocument(next: String, nextSelection: TextRange, nextComposing: TextRange? = null) {
        val lines = lineCountOf(next)
        // The shared prefix wraps identically in both strings, so measurements before its line stay
        // valid even when a replace-all changed lines above the window.
        val keep = firstChangedLine(text, next).coerceAtMost(lines)
        // A document rendered whole always starts at line 0, which is also what keeps yTop at 0. The
        // mode has to come from the replacement: judging by the outgoing text leaves a partial
        // window behind when a replace-all drops the file back under the threshold.
        val wholeDoc = next.length <= EDITOR_MAX_EDIT_BYTES
        val start = if (wholeDoc) {
            0
        } else {
            window.startLine.coerceIn(0, (lines - 1).coerceAtLeast(0))
        }
        val end = if (wholeDoc) lines else minOf(lines, maxOf(start + 1, window.endLine))
        val oldCounts = rowCounts.counts.copyOf()
        val rowHeight = lineHeightPx.toDouble()
        // Only changes above the window move its absolute origin.
        val shift = keep < start && oldCounts.size >= start

        var oldAbove = 0.0
        if (shift) {
            for (line in keep until start) oldAbove += maxOf(1, oldCounts[line]) * rowHeight
        }

        text = next
        selection = nextSelection
        composing = nextComposing
        rowCounts.invalidateFrom(keep, lines)

        if (shift) {
            ensureRows(keep, start)
            var newAbove = 0.0
            for (line in keep until start) newAbove += maxOf(1, rowCounts[line]) * rowHeight
            yTop += newAbove - oldAbove
        }

        if (start == 0) yTop = 0.0
        window = editorWindow(next, start, end)
        editVersion++
    }

    LaunchedEffect(file) {
        loadState = EditorLoadState.LOADING
        val target = withContext(Dispatchers.IO) { resolveEditorSaveTarget(file) }
        saveTarget = target
        val size = withContext(Dispatchers.IO) { target.length() }
        if (size > EDITOR_MAX_OPEN_BYTES) {
            loadState = EditorLoadState.TOO_LARGE
            return@LaunchedEffect
        }
        val read = withContext(Dispatchers.IO) {
            runCatching { target.inputStream().use { readCapped(it, EDITOR_MAX_OPEN_BYTES) } }
        }
        val bytes = read.getOrNull()
        if (bytes == null) {
            loadState = if (read.isFailure) EditorLoadState.UNREADABLE else EditorLoadState.TOO_LARGE
            return@LaunchedEffect
        }
        val decoded = decodeEditorText(bytes)
        text = expandEditorTabs(decoded.text)
        charset = decoded.charset
        lock = when {
            editorIsBinary(bytes) -> EditorLock.BINARY
            decoded.lossy -> EditorLock.LOSSY
            bytes.size > EDITOR_MAX_EDIT_BYTES -> EditorLock.TOO_LARGE
            !target.canWrite() -> EditorLock.PERMISSION
            else -> EditorLock.NONE
        }
        rowCounts.reset(lineCountOf(text))
        window = editorWindow(text, 0, 0)
        yTop = 0.0
        textLayout = null
        selection = TextRange.Zero
        editVersion++
        rewrapWidth = fieldWidthPx
        loadState = EditorLoadState.READY
    }

    // A width change rewraps every line, so the row counts, the window's absolute origin and the
    // scroll position have to be rebuilt together: keeping the scroll while yTop moves would leave
    // the viewport inside the spacer. Until this effect has rebuilt them, the collector below
    // skips and onTextLayout keeps the old width's counts, so the order the two effects run in
    // does not decide what the anchor arithmetic reads.
    LaunchedEffect(fieldWidthPx) {
        if (loadState != EditorLoadState.READY || fieldWidthPx <= 0f || rowCounts.size == 0) {
            return@LaunchedEffect
        }
        val rowHeight = lineHeightPx.toDouble()
        val offset = scrollState.value.toDouble()
        // The logical line at the top of the viewport under the old wrapping: what the reader is
        // actually looking at, and the only position worth preserving across a rewrap.
        val anchor = if (window.isEmpty || rowCounts[window.startLine] == 0) {
            window.startLine
        } else {
            lineAtY(rowCounts.counts, window.startLine, yTop, offset, rowHeight)
        }
        var anchorY = yTop
        var at = window.startLine
        while (at > anchor) {
            at--
            anchorY -= maxOf(1, rowCounts[at]) * rowHeight
        }
        while (at < anchor) {
            anchorY += maxOf(1, rowCounts[at]) * rowHeight
            at++
        }
        val relative = offset - anchorY

        rowCounts.reset(rowCounts.size)
        ensureRows(0, anchor)
        var newAnchorY = 0.0
        for (line in 0 until anchor) newAnchorY += maxOf(1, rowCounts[line]) * rowHeight
        rewindow(anchor, newAnchorY, cursorLine)
        val target = (newAnchorY + relative).roundToInt().coerceAtLeast(0)
        if (scrollState.maxValue < target) {
            // The spacer just changed height; scrollTo would clamp to the range laid out so far.
            withTimeoutOrNull(1_000) {
                snapshotFlow { scrollState.maxValue }.first { it >= target }
            }
        }
        val clamped = target.coerceAtMost(scrollState.maxValue)
        if (clamped != scrollState.value) scrollState.scrollTo(clamped)
        rewrapWidth = fieldWidthPx
    }

    LaunchedEffect(loadState, viewportHeight, viewportWidth, fieldWidthPx, rewrapWidth) {
        if (loadState != EditorLoadState.READY || viewportHeight <= 0 || viewportWidth <= 0) {
            return@LaunchedEffect
        }
        if (rewrapWidth != fieldWidthPx) {
            // The width effect has not rebuilt the row counts for this width yet; opening the
            // gate re-keys this collector, so the re-anchor always gets its say first.
            return@LaunchedEffect
        }
        var lastScroll = scrollState.value
        var lastSelection = selection.end
        // Set when this collector moves the caret to follow the viewport; revealing that
        // relocation would bounce the scroll straight back to where it was.
        var internalCaret = -1
        snapshotFlow { Triple(scrollState.value, selection.end, editVersion) }
            .collect { (rawScroll, rawSelection, _) ->
                val scrolled = rawScroll != lastScroll
                val caretMoved = rawSelection != lastSelection
                val internalMove = caretMoved && rawSelection == internalCaret
                if (caretMoved) internalCaret = -1
                lastScroll = rawScroll
                lastSelection = rawSelection
                val caretLine = lineIndexOfOffset(text, rawSelection)

                if (window.isEmpty) {
                    rewindow(0, 0.0, caretLine)
                    return@collect
                }

                if (!isWindowed()) {
                    // The whole document is rendered, but a replace-all can cross back under the
                    // threshold while a partial window is still on screen: rewindow restores it.
                    rewindow(0, 0.0, caretLine)
                    if (caretMoved && !internalMove) revealLine(caretLine)
                    return@collect
                }

                val offset = rawScroll.toDouble()
                val rowHeight = lineHeightPx.toDouble()
                ensureRows(window.startLine, window.endLine)
                var topLine = window.startLine
                var topY = yTop
                while (topLine + 1 < window.endLine && topY + maxOf(1, rowCounts[topLine]) * rowHeight <= offset) {
                    topY += maxOf(1, rowCounts[topLine]) * rowHeight
                    topLine++
                }
                while (topLine > window.startLine && topY > offset) {
                    topLine--
                    topY -= maxOf(1, rowCounts[topLine]) * rowHeight
                }

                rewindow(topLine, topY, caretLine)

                if (caretMoved) {
                    if (caretLine < window.startLine || caretLine >= window.endLine) {
                        // A jump far outside the window (a search hit) has to carry the window with
                        // it: revealLine can only scroll as far as the current content height.
                        rewindow(caretLine, yOfLine(caretLine), caretLine)
                    }
                    if (!internalMove) revealLine(caretLine)
                } else if (scrolled && (caretLine < window.startLine || caretLine >= window.endLine)) {
                    // Scrolling left a collapsed caret behind: follow what is on screen instead of
                    // growing the window across the document to keep it. A noncollapsed selection
                    // belongs to the document rather than the viewport, so it stays put here.
                    if (selection.start == selection.end) {
                        val relocated = lineStartOffset(text, topLine)
                        internalCaret = relocated
                        selection = TextRange(relocated)
                    }
                }
            }
    }

    LaunchedEffect(query, matchCase) {
        if (query.isEmpty()) return@LaunchedEffect
        matchIndex = 0
        val first = matches.firstOrNull() ?: return@LaunchedEffect
        selection = TextRange(first.first, first.last + 1)
        composing = TextRange.Zero
    }

    LaunchedEffect(text) { matchIndex = 0 }

    fun gotoMatch(delta: Int) {
        if (matches.isEmpty()) return
        matchIndex = Math.floorMod(matchIndex + delta, matches.size)
        val m = matches[matchIndex]
        selection = TextRange(m.first, m.last + 1)
        composing = TextRange.Zero
    }

    fun replaceCurrent() {
        if (readOnly) return
        val m = matches.getOrNull(matchIndex) ?: return
        dirty = true
        matchIndex = 0
        commitDocument(
            text.replaceRange(m.first, m.last + 1, replacement),
            TextRange(m.first + replacement.length),
            TextRange.Zero,
        )
    }

    fun replaceAll() {
        if (readOnly || matches.isEmpty()) return
        val all = findEditorMatches(text, query, matchCase, limit = Int.MAX_VALUE)
        dirty = true
        matchIndex = 0
        commitDocument(replaceEditorMatches(text, all, replacement), TextRange.Zero, TextRange.Zero)
    }

    fun save() {
        if (readOnly || saving || loadState != EditorLoadState.READY) return
        val snapshot = text
        val bytes = snapshot.toByteArray(charset.charset)
        val target = saveTarget ?: resolveEditorSaveTarget(file)
        saving = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val parent = target.parentFile
                    if (parent == null) {
                        target.writeBytes(bytes)
                    } else {
                        val tmp = File.createTempFile(".${target.name}.", ".droiddeck-tmp", parent)
                        try {
                            tmp.writeBytes(bytes)
                            runCatching {
                                Files.setPosixFilePermissions(tmp.toPath(), Files.getPosixFilePermissions(target.toPath()))
                            }
                            if (!tmp.renameTo(target)) error("rename to ${target.name} failed")
                        } finally {
                            tmp.delete()
                        }
                    }
                }.isSuccess
            }
            saving = false
            if (ok) {
                if (text == snapshot) dirty = false
            } else {
                Toast.makeText(context, context.getString(R.string.fm_edit_save_failed, file.name), Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun tryExit() {
        if (saving) return
        if (dirty && !readOnly) showDiscard = true else onExit()
    }

    BackHandler { tryExit() }

    if (showDiscard) {
        OutlinedAlertDialog(
            onDismissRequest = { showDiscard = false },
            title = { Text(stringResource(R.string.fm_edit_discard_title)) },
            text = { Text(stringResource(R.string.fm_edit_discard_text, file.name)) },
            confirmButton = {
                TextButton(onClick = onExit, modifier = Modifier.focusGlide(CircleShape)) {
                    Text(stringResource(R.string.fm_edit_discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscard = false }, modifier = Modifier.focusGlide(CircleShape)) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    val windowText = text.substring(window.startOffset, window.endOffset)
    val shownSelection = clampSelectionToWindow(window, selection.start, selection.end)
    val localSelection = TextRange(
        shownSelection.start - window.startOffset,
        shownSelection.end - window.startOffset,
    )
    val localComposition = composing?.let {
        val range = clampSelectionToWindow(window, it.start, it.end)
        TextRange(range.start - window.startOffset, range.end - window.startOffset)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            IconButton(onClick = { tryExit() }, modifier = Modifier.focusGlide(CircleShape)) {
                Icon(
                    Icons.Filled.ArrowBack,
                    stringResource(R.string.fm_back),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    text = file.name,
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (dirty) {
                    Text(
                        text = "\u2022 " + stringResource(R.string.fm_edit_modified),
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
            }
            if (loadState == EditorLoadState.READY && lock != EditorLock.NONE) {
                Text(
                    text = stringResource(
                        if (lock == EditorLock.BINARY) R.string.fm_edit_binary else R.string.fm_edit_read_only,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp,
                    maxLines = 1,
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            IconButton(
                onClick = { showSearch = !showSearch },
                enabled = loadState == EditorLoadState.READY,
                modifier = Modifier.focusGlide(CircleShape),
            ) {
                Icon(
                    Icons.Filled.Search,
                    stringResource(R.string.fm_edit_find),
                    tint = if (showSearch) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = { save() },
                enabled = loadState == EditorLoadState.READY && !readOnly && dirty && !saving,
                modifier = Modifier.focusGlide(CircleShape),
            ) {
                Icon(
                    Icons.Filled.Save,
                    stringResource(R.string.fm_edit_save),
                    tint = if (dirty) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (showSearch && loadState == EditorLoadState.READY) {
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 4.dp),
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it; matchIndex = 0 },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.fm_edit_find), fontSize = 13.sp) },
                        textStyle = MaterialTheme.typography.bodySmall,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { gotoMatch(1) }),
                        modifier = Modifier.weight(1f).height(44.dp).focusGlide(),
                    )
                    Text(
                        text = if (matches.isEmpty()) "0/0" else "${matchIndex.coerceAtMost(matches.size - 1) + 1}/${matches.size}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 6.dp).widthIn(min = 44.dp, max = 72.dp),
                    )
                    IconButton(
                        onClick = { gotoMatch(-1) },
                        enabled = matches.isNotEmpty(),
                        modifier = Modifier.focusGlide(CircleShape).size(40.dp),
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowUp,
                            stringResource(R.string.fm_edit_find_previous),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = { gotoMatch(1) },
                        enabled = matches.isNotEmpty(),
                        modifier = Modifier.focusGlide(CircleShape).size(40.dp),
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowDown,
                            stringResource(R.string.fm_edit_find_next),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    TextButton(onClick = { matchCase = !matchCase }, modifier = Modifier.focusGlide(CircleShape)) {
                        Text(
                            text = "Aa",
                            color = if (matchCase) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 13.sp,
                        )
                    }
                    IconButton(onClick = { showSearch = false }, modifier = Modifier.focusGlide(CircleShape).size(40.dp)) {
                        Icon(
                            Icons.Filled.Close,
                            stringResource(R.string.common_cancel),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 2.dp, end = 4.dp, bottom = 4.dp),
                ) {
                    OutlinedTextField(
                        value = replacement,
                        onValueChange = { replacement = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.fm_edit_replace), fontSize = 13.sp) },
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).height(44.dp).focusGlide(),
                    )
                    TextButton(
                        onClick = { replaceCurrent() },
                        enabled = !readOnly && matches.isNotEmpty(),
                        modifier = Modifier.focusGlide(CircleShape),
                    ) {
                        Text(stringResource(R.string.fm_edit_replace), fontSize = 13.sp)
                    }
                    TextButton(
                        onClick = { replaceAll() },
                        enabled = !readOnly && matches.isNotEmpty(),
                        modifier = Modifier.focusGlide(CircleShape),
                    ) {
                        Text(stringResource(R.string.fm_edit_replace_all), fontSize = 13.sp)
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onSizeChanged { viewportHeight = it.height; viewportWidth = it.width },
        ) {
            when (loadState) {
                EditorLoadState.LOADING -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                )

                EditorLoadState.TOO_LARGE, EditorLoadState.UNREADABLE -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (loadState == EditorLoadState.TOO_LARGE) R.string.fm_edit_too_large
                            else R.string.fm_edit_open_failed,
                            if (loadState == EditorLoadState.TOO_LARGE) FileOps.formatBytes(context, file.length())
                            else file.name,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                    )
                }

                EditorLoadState.READY -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(start = gutterWidth)
                            .verticalScroll(scrollState),
                    ) {
                        // Compose's Constraints reject a single height of 262144px, so the window's
                        // absolute origin is laid out as several bounded spacers instead of one.
                        var originLeft = yTop
                        while (originLeft > EDITOR_SPACER_CHUNK_PX) {
                            Spacer(modifier = Modifier.height(with(density) { EDITOR_SPACER_CHUNK_PX.toDp() }))
                            originLeft -= EDITOR_SPACER_CHUNK_PX
                        }
                        Spacer(modifier = Modifier.height(with(density) { originLeft.toFloat().toDp() }))
                        Box {
                            // Validation and placement must read the same layout: onTextLayout can
                            // swap textLayout for a shorter one between the two reads.
                            val highlightLayout = textLayout
                            val cursorRow = highlightLayout?.let { layout ->
                                if (window.isEmpty) -1 else {
                                    val local = (selection.end - window.startOffset).coerceIn(0, windowText.length)
                                    if (selection.end in window.startOffset..window.endOffset) {
                                        layout.getLineForOffset(local)
                                    } else {
                                        -1
                                    }
                                }
                            } ?: -1
                            if (highlightLayout != null && cursorRow in 0 until highlightLayout.lineCount) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .offset { IntOffset(0, highlightLayout.getLineTop(cursorRow).roundToInt()) }
                                        .fillMaxWidth()
                                        .height(lineHeightDp)
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
                                )
                            }
                            BasicTextField(
                                value = TextFieldValue(
                                    text = windowText,
                                    selection = localSelection,
                                    composition = localComposition,
                                ),
                                onValueChange = { next ->
                                    val edited = applyWindowEdit(
                                        text,
                                        window,
                                        next.text,
                                        next.selection.start,
                                        next.selection.end,
                                    )
                                    val nextComposing = next.composition?.let {
                                        TextRange(window.startOffset + it.start, window.startOffset + it.end)
                                    }
                                    // A selection dragged right to left still covers
                                    // [min, max) in the document; only its display is reversed.
                                    val selMin = minOf(selection.start, selection.end)
                                    val selMax = maxOf(selection.start, selection.end)
                                    val spansOutside = selMin != selMax &&
                                        (selMin < window.startOffset ||
                                            selMax > window.endOffset)
                                    if (spansOutside && next.text != windowText) {
                                        // The field only holds the clamped slice of a selection that
                                        // reaches outside the window, so the edit belongs to the
                                        // document selection: replacing it is what the clamped
                                        // caret cannot say, and the caret jump below follows.
                                        val localFrom = minOf(localSelection.start, localSelection.end)
                                        val localTo = maxOf(localSelection.start, localSelection.end)
                                        val inserted = editorInsertedText(
                                            windowText,
                                            next.text,
                                            localFrom,
                                            localTo,
                                        )
                                        val replaced = text.replaceRange(selMin, selMax, inserted)
                                        if (replaced != text) {
                                            dirty = true
                                            val docComposing = if (next.composition != null) {
                                                TextRange(selMin, selMin + inserted.length)
                                            } else {
                                                null
                                            }
                                            commitDocument(
                                                replaced,
                                                TextRange(selMin + inserted.length),
                                                docComposing,
                                            )
                                        }
                                    } else if (edited.text != text) {
                                        dirty = true
                                        commitDocument(
                                            edited.text,
                                            TextRange(edited.selectionStart, edited.selectionEnd),
                                            nextComposing,
                                        )
                                    } else {
                                        selection = TextRange(edited.selectionStart, edited.selectionEnd)
                                        composing = nextComposing
                                    }
                                },
                                readOnly = readOnly,
                                textStyle = bodyStyle,
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Text,
                                    capitalization = KeyboardCapitalization.None,
                                ),
                                onTextLayout = { result ->
                                    textLayout = result
                                    layoutKey = window to editVersion
                                    val counts = rowCounts.counts
                                    // Counts are only valid for the width they were measured at:
                                    // while the physical layout is a frame ahead of rewrapWidth,
                                    // keep the previous width's numbers for the width effect.
                                    if (rewrapWidth == fieldWidthPx &&
                                        abs(result.size.width - fieldWidthPx) <= 1f &&
                                        !window.isEmpty && window.endLine <= counts.size
                                    ) {
                                        var at = 0
                                        for (line in window.startLine until window.endLine) {
                                            val lineStart = at
                                            val nextBreak = windowText.indexOf('\n', at)
                                            at = if (nextBreak < 0) windowText.length else nextBreak + 1
                                            counts[line] = maxOf(
                                                1,
                                                result.getLineForOffset(maxOf(lineStart, at - 1)) -
                                                    result.getLineForOffset(lineStart) + 1,
                                            )
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    if (textLayout != null && !window.isEmpty) {
                        EditorGutter(
                            layout = textLayout!!,
                            window = window,
                            windowText = windowText,
                            scrollY = scrollState.value.toDouble(),
                            yTop = yTop,
                            viewportHeight = viewportHeight,
                            lineHeightDp = lineHeightDp,
                            cursorLine = cursorLine,
                            gutterWidth = gutterWidth,
                            gutterStyle = gutterStyle,
                            highlight = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                            modifier = Modifier.align(Alignment.TopStart),
                        )
                    }
                }
            }
        }

        if (loadState == EditorLoadState.READY) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.fm_edit_position, cursorLine + 1, cursorColumn),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = charset.label + "  \u2022  " + FileOps.formatBytes(context, file.length()),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun EditorGutter(
    layout: TextLayoutResult,
    window: EditorWindow,
    windowText: String,
    scrollY: Double,
    yTop: Double,
    viewportHeight: Int,
    lineHeightDp: Dp,
    cursorLine: Int,
    gutterWidth: Dp,
    gutterStyle: TextStyle,
    highlight: Color,
    modifier: Modifier = Modifier,
) {
    val top = yTop - scrollY
    // top and viewportHeight are pixels; dividing by the dp number would skew the visible row range
    // on any density other than 1.
    val lineHeightPx = with(LocalDensity.current) { lineHeightDp.toPx() }
    val firstRow = if (layout.lineCount > 0) {
        ((-top) / lineHeightPx).toInt().coerceIn(0, layout.lineCount - 1)
    } else {
        0
    }
    val lastRow = if (layout.lineCount > 0) {
        ((viewportHeight - top) / lineHeightPx).toInt().coerceIn(firstRow, layout.lineCount - 1)
    } else {
        -1
    }

    Box(
        modifier = modifier
            .width(gutterWidth)
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .width(1.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.outlineVariant),
        )
        for (row in firstRow..lastRow) {
            val line = window.startLine + lineIndexOfOffset(windowText, layout.getLineStart(row))
            Box(
                modifier = Modifier
                    .offset { IntOffset(0, (top + layout.getLineTop(row)).roundToInt()) }
                    .fillMaxWidth()
                    .height(lineHeightDp)
                    .then(if (line == cursorLine) Modifier.background(highlight) else Modifier),
            ) {
                Text(
                    text = (line + 1).toString(),
                    color = if (line == cursorLine) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    style = gutterStyle,
                    modifier = Modifier.fillMaxWidth().padding(end = 6.dp),
                )
            }
        }
    }
}
