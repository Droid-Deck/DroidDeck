package com.droiddeck.launcher.ui

import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.net.Uri
import android.text.Selection
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.widget.TextView
import android.widget.Toast
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.droiddeck.launcher.R
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.MarkwonSpansFactory
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.core.spans.CodeBlockSpan
import io.noties.markwon.core.spans.CodeSpan
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TableAwareMovementMethod
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tables.TableRowSpan
import io.noties.markwon.ext.tasklist.TaskListPlugin
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.parser.Parser
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File

/** Part of an agent's reply: Markdown text, or an image the agent named on a line of its own. */
internal sealed interface ReplyPart {
    data class Prose(val text: String) : ReplyPart
    data class Picture(val alt: String, val path: String) : ReplyPart
}

private val PICTURE_LINE = Regex("""^\s*!\[([^\]]*)]\(\s*(?:<(?:file://)?(/[^>]*)>|(?:file://)?(/[^)<>]*?))\s*\)\s*$""")
private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")

/** Splits [text] at lines that hold only an image of a local absolute path, outside code fences. */
internal fun replyParts(text: String): List<ReplyPart> {
    val parts = mutableListOf<ReplyPart>()
    val prose = StringBuilder()
    fun flush() {
        if (prose.isNotBlank()) parts += ReplyPart.Prose(prose.toString().trimEnd('\n'))
        prose.clear()
    }
    var fence: String? = null
    for (line in text.lines()) {
        val marker = FENCE.matchEntire(line)
        val picture = if (fence == null) PICTURE_LINE.matchEntire(line) else null
        val open = fence
        when {
            picture != null -> {
                flush()
                val path = picture.groupValues[2].ifEmpty { picture.groupValues[3] }
                parts += ReplyPart.Picture(picture.groupValues[1].trim(), path.trim())
                continue
            }
            marker == null -> Unit
            open == null -> fence = marker.groupValues[1]
            marker.groupValues[1].let { it[0] == open[0] && it.length >= open.length } && marker.groupValues[2].isBlank() -> fence = null
        }
        prose.append(line).append('\n')
    }
    flush()
    return parts
}

/**
 * Where the app reads a file the agent named by its guest path: the app's own folders and shared
 * storage are bound at the same paths in the guest, everything else lives in the rootfs.
 */
internal fun agentHostFile(context: Context, guestPath: String): File {
    val app = context.applicationContext
    val same = listOfNotNull(app.filesDir.path, app.cacheDir.path, LinuxRuntime.sharedStorage(app)?.path)
    return if (same.any { guestPath == it || guestPath.startsWith("$it/") }) File(guestPath)
    else File(LinuxRuntime.rootDir(app), guestPath.removePrefix("/"))
}

/** An agent's reply, with the images it names shown in place. */
@Composable
internal fun AgentReply(text: String, modifier: Modifier) {
    val parts = remember(text) { replyParts(text) }
    if (parts.size == 1 && parts[0] is ReplyPart.Prose) {
        AgentMarkdown(text, modifier)
        return
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        parts.forEach { part ->
            when (part) {
                is ReplyPart.Prose -> AgentMarkdown(part.text, Modifier)
                is ReplyPart.Picture -> AgentPicture(part)
            }
        }
    }
}

@Composable
private fun AgentPicture(picture: ReplyPart.Picture) {
    val context = LocalContext.current
    val file = remember(picture.path) { agentHostFile(context, picture.path) }
    var viewing by remember(picture.path) { mutableStateOf(false) }
    if (!file.isFile) {
        Text(stringResource(R.string.agent_image_missing, picture.alt.ifBlank { picture.path }), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    AsyncImage(
        model = file, contentDescription = picture.alt.ifBlank { file.name }, contentScale = ContentScale.Fit,
        modifier = Modifier.widthIn(max = 560.dp).heightIn(max = 420.dp).clip(Shape12).clickable { viewing = true },
    )
    if (viewing) PictureViewer(file, picture.alt.ifBlank { file.name }) { viewing = false }
}

@Composable
internal fun AgentMarkdown(text: String, modifier: Modifier) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val density = LocalDensity.current
    val textSize = with(density) { 15.sp.toPx() }
    val lineSpacing = with(density) { 3.sp.toPx() }
    val theme = remember(context, pal.id, density) { AgentMarkdownTheme(context) }
    val renderer = remember(theme) { agentMarkdownRenderer(context, theme) }
    val rendered = remember(renderer, text) { renderer.toMarkdown(text) }
    AndroidView(
        modifier = modifier,
        factory = { TextView(it).apply {
            setTextIsSelectable(true)
            movementMethod = TableAwareMovementMethod.create()
            includeFontPadding = false
        } },
        update = { view ->
            view.setTextColor(colors.onSurface.toArgb())
            view.setLinkTextColor(pal.primary2.toArgb())
            view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSize)
            view.setLineSpacing(lineSpacing, 1f)
            val codeBackground = pal.surfaceVariant.toArgb()
            if (theme.codeBackground != codeBackground) {
                theme.codeBackground = codeBackground
                view.invalidate()
            }
            setAgentMarkdown(view, renderer, rendered)
        },
    )
}

internal class AgentMarkdownTheme(context: Context) : MarkwonTheme(MarkwonTheme.builderWithDefaults(context)) {
    var codeBackground = 0

    override fun getCodeBackgroundColor(paint: Paint) = codeBackground

    override fun getCodeBlockBackgroundColor(paint: Paint) = codeBackground
}

internal fun agentMarkdownRenderer(context: Context, theme: AgentMarkdownTheme): Markwon =
    Markwon.builder(context)
        .usePlugin(StrikethroughPlugin.create())
        .usePlugin(TablePlugin.create(context))
        .usePlugin(TaskListPlugin.create(context))
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureParser(builder: Parser.Builder) {
                builder.extensions(listOf(AutolinkExtension.create()))
            }

            override fun afterRender(node: Node, visitor: MarkwonVisitor) {
                val rows = mutableListOf<String>()
                node.accept(object : AbstractVisitor() {
                    override fun visit(customNode: CustomNode) {
                        if (customNode is TableHead || customNode is TableRow) {
                            val cells = generateSequence(customNode.firstChild) { it.next }.filterIsInstance<TableCell>().toList()
                            if (cells.isNotEmpty()) rows += cells.joinToString(" | ") { markdownCellText(it) }
                            else visitChildren(customNode)
                        } else visitChildren(customNode)
                    }
                })
                if (rows.isEmpty()) return
                // Markwon keeps table cells outside the text buffer; expose them for copy and accessibility.
                val builder = visitor.builder()
                val text = SpannableStringBuilder(builder.removeFromEnd(0))
                val spans = text.getSpans(0, text.length, TableRowSpan::class.java).sortedBy { text.getSpanStart(it) }
                for ((row, span) in spans.withIndex().reversed()) {
                    val start = text.getSpanStart(span)
                    val end = text.getSpanEnd(span)
                    val content = rows[row].ifEmpty { "\u00a0" }
                    text.removeSpan(span)
                    text.replace(start, end, content)
                    text.setSpan(span, start, start + content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                builder.append(text)
            }

            override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
                builder.setFactory(Code::class.java) { _, _ -> CodeSpan(theme) }
                builder.setFactory(FencedCodeBlock::class.java) { _, _ -> CodeBlockSpan(theme) }
                builder.setFactory(IndentedCodeBlock::class.java) { _, _ -> CodeBlockSpan(theme) }
            }

            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                builder.linkResolver { view, link ->
                    val intent = agentBrowserIntent(link) ?: return@linkResolver
                    try {
                        view.context.startActivity(intent)
                    } catch (_: android.content.ActivityNotFoundException) {
                        Toast.makeText(view.context, R.string.agent_browser_unavailable, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
        .build()

private fun markdownCellText(node: Node): String = buildString {
    node.accept(object : AbstractVisitor() {
        override fun visit(text: org.commonmark.node.Text) { append(text.literal) }
        override fun visit(code: org.commonmark.node.Code) { append(code.literal) }
        override fun visit(lineBreak: org.commonmark.node.SoftLineBreak) { append(' ') }
        override fun visit(lineBreak: org.commonmark.node.HardLineBreak) { append('\n') }
        override fun visit(html: org.commonmark.node.HtmlInline) { append(html.literal) }
    })
}

internal fun setAgentMarkdown(view: TextView, renderer: Markwon, rendered: Spanned) {
    if (view.tag === rendered) return
    val start = view.selectionStart
    val end = view.selectionEnd
    val sameText = view.text.toString() == rendered.toString()
    renderer.setParsedMarkdown(view, rendered)
    view.tag = rendered
    if (sameText && start in 0..rendered.length && end in 0..rendered.length) {
        (view.text as? Spannable)?.let { Selection.setSelection(it, start, end) }
    }
}

internal fun agentBrowserIntent(link: String): Intent? {
    val uri = Uri.parse(link)
    if (uri.scheme?.lowercase() !in listOf("http", "https") || uri.host.isNullOrBlank()) return null
    return Intent(Intent.ACTION_VIEW, uri).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
    }
}
