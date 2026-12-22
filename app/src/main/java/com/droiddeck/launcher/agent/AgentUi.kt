package com.droiddeck.launcher.agent

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object AgentUi {
    private const val TIMEOUT_MS = 5_000L
    private const val GATE_TAG = "setting-agent-commands"

    fun handle(context: Context, request: JSONObject): JSONObject = when (val op = request.optString("op", "dump")) {
        "dump" -> onMain { dump(request.optBoolean("all")) }
        "click" -> onMain { act(request) { node -> click(context, node) } }
        "set-text" -> onMain {
            val text = request.optString("text")
            act(request) { node ->
                node.config.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(text))
                    ?: throw AgentException("NOT_EDITABLE", "That node takes no text")
            }
        }
        else -> throw AgentException("INVALID_REQUEST", "ui op '$op' is not dump, click or set-text")
    }.put("ok", true).put("command", "ui")

    internal fun roots(): List<Pair<View, ViewRootForTest>> {
        if (Build.VERSION.SDK_INT < 29) throw AgentException("UNSUPPORTED", "The UI dump needs Android 10 or later")
        val found = mutableListOf<Pair<View, ViewRootForTest>>()
        fun walk(view: View) {
            if (view is ViewRootForTest) found += view to view
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        WindowInspector.getGlobalWindowViews().filter { it.isAttachedToWindow && it.isShown }.forEach(::walk)
        return found
    }

    internal val LocalOnly = SemanticsPropertyKey<Unit>("AgentLocalOnly")

    internal fun visitPublic(node: SemanticsNode, action: (SemanticsNode) -> Unit) {
        if (node.config.contains(LocalOnly)) return
        action(node)
        node.children.forEach { visitPublic(it, action) }
    }

    private fun dump(all: Boolean): JSONObject {
        val windows = JSONArray()
        for ((view, root) in roots()) {
            val nodes = JSONArray()
            val location = IntArray(2).also { view.getLocationOnScreen(it) }
            visitPublic(root.semanticsOwner.rootSemanticsNode) { node ->
                val json = describe(node, location)
                if (all || json.has("tag") || json.has("text") || json.has("description") || json.optBoolean("clickable")) nodes.put(json)
            }
            windows.put(JSONObject()
                .put("display", view.display?.displayId ?: JSONObject.NULL)
                .put("window", view.rootView.javaClass.simpleName)
                .put("nodes", nodes))
        }
        return JSONObject().put("windows", windows)
    }

    internal fun describe(node: SemanticsNode, origin: IntArray): JSONObject {
        val config = node.config
        val json = JSONObject().put("id", node.id)
        config.getOrNull(SemanticsProperties.TestTag)?.let { json.put("tag", it) }
        val text = textFields(config)
        text.keys().forEach { json.put(it, text.get(it)) }
        config.getOrNull(SemanticsProperties.Role)?.let { json.put("role", it.toString()) }
        config.getOrNull(SemanticsProperties.ToggleableState)?.let { json.put("toggle", it.name) }
        config.getOrNull(SemanticsProperties.Selected)?.let { json.put("selected", it) }
        config.getOrNull(SemanticsProperties.Focused)?.let { json.put("focused", it) }
        if (config.contains(SemanticsProperties.Disabled)) json.put("disabled", true)
        if (config.contains(SemanticsActions.OnClick)) json.put("clickable", true)
        if (config.contains(SemanticsActions.SetText)) json.put("editable", true)
        val b = node.boundsInWindow
        json.put("bounds", JSONArray()
            .put(origin[0] + b.left.toInt()).put(origin[1] + b.top.toInt())
            .put(origin[0] + b.right.toInt()).put(origin[1] + b.bottom.toInt()))
        return json
    }

    internal fun textFields(config: SemanticsConfiguration): JSONObject {
        val password = config.contains(SemanticsProperties.Password)
        val json = JSONObject()
        for ((key, value) in listOf(
            "text" to config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text },
            "editableText" to config.getOrNull(SemanticsProperties.EditableText)?.text,
            "description" to config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
            "state" to config.getOrNull(SemanticsProperties.StateDescription),
        )) value?.let { json.put(key, if (password) "<redacted>" else it) }
        return json
    }

    private fun act(request: JSONObject, action: (SemanticsNode) -> Unit): JSONObject {
        val tag = request.optString("tag").takeIf { it.isNotEmpty() }
        val text = if (tag == null) request.optString("match").takeIf { it.isNotEmpty() } else null
        if (tag == null && text == null) throw AgentException("INVALID_REQUEST", "Name the node by tag or match")
        val matches = mutableListOf<Pair<SemanticsNode, IntArray>>()
        for ((view, root) in roots()) {
            val origin = IntArray(2).also { view.getLocationOnScreen(it) }
            visitPublic(root.semanticsOwner.rootSemanticsNode) { node ->
                val config = node.config
                val hit = if (tag != null) config.getOrNull(SemanticsProperties.TestTag) == tag
                else (config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
                    ?: config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ") ?: "")
                    .contains(text!!, ignoreCase = true)
                if (hit) matches += node to origin
            }
        }
        val index = request.optInt("index", 0)
        val (node, origin) = matches.getOrNull(index)
            ?: throw AgentException("NO_SUCH_NODE", "No node with ${if (tag != null) "tag '$tag'" else "text '$text'"} (${matches.size} found)")
        requireUnprotected(node)
        action(node)
        return JSONObject().put("matches", matches.size).put("node", describe(node, origin))
    }

    /**
     * The node a click on [node] means: itself when it has a click action, else its first clickable descendant (a
     * tagged row whose switch or button holds the action), else its nearest clickable ancestor (a label inside a
     * button).
     */
    internal fun clickTarget(node: SemanticsNode): SemanticsNode {
        if (node.config.contains(SemanticsActions.OnClick)) return node
        val queue = ArrayDeque(node.children)
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (next.config.contains(SemanticsActions.OnClick)) return next
            queue.addAll(next.children)
        }
        return generateSequence(node.parent) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            ?: throw AgentException("NOT_CLICKABLE", "That node, its contents and its parents have no click action")
    }

    internal fun requireUnprotected(node: SemanticsNode) {
        if (generateSequence(node) { it.parent }.any { it.config.getOrNull(SemanticsProperties.TestTag) == GATE_TAG }) {
            throw AgentException("PROTECTED_CONTROL", "Debugging tools are switched on the device only")
        }
    }

    internal fun click(context: Context, node: SemanticsNode) {
        val target = clickTarget(node)
        requireUnprotected(target)
        val action = target.config.getOrNull(SemanticsActions.OnClick)?.action
            ?: throw AgentException("NOT_CLICKABLE", "That node has no click action")
        AgentAccess.dispatchUiAction(context) { action() }
    }

    internal fun <T> onMain(timeoutMs: Long = TIMEOUT_MS, block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val main = Handler(Looper.getMainLooper())
        val task = FutureTask { runCatching(block) }
        if (!main.post(task)) throw AgentException("TIMEOUT", "The UI thread is unavailable")
        val answer = try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw AgentException("TIMEOUT", "The UI thread did not answer")
        } finally {
            if (task.cancel(false)) main.removeCallbacks(task)
        }
        return answer.getOrThrow()
    }
}
