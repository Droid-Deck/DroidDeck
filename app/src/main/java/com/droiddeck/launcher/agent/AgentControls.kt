package com.droiddeck.launcher.agent

import android.content.Context
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.OfflineMode
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.ui.DownloadsNav
import com.droiddeck.launcher.ui.MoreTabs
import com.droiddeck.launcher.ui.NavTabs
import com.droiddeck.launcher.ui.RailRequest
import com.droiddeck.launcher.ui.SettingMenuAnchor
import com.droiddeck.launcher.ui.SettingMenuOptions
import com.droiddeck.launcher.ui.SettingsEntry
import com.droiddeck.launcher.ui.SettingsIndex
import com.droiddeck.launcher.ui.SettingsJump
import com.droiddeck.launcher.ui.SetupTabs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.lang.ref.WeakReference

/** The session drawer, for agents: SessionActivity attaches while it exists. */
object AgentDrawer {
    interface Host {
        /** Opens or closes the drawer and turns to [page] when given; answers the drawer's state. */
        fun drawer(open: Boolean?, page: String?): JSONObject
    }

    @Volatile private var host: WeakReference<Host>? = null

    fun attach(h: Host) { host = WeakReference(h) }

    fun detach(h: Host) { if (host?.get() === h) host = null }

    fun handle(request: JSONObject): JSONObject {
        val h = host?.get() ?: throw AgentException("NO_SESSION_WINDOW", "The session drawer needs a session window; start a session first")
        val page = request.optString("page").takeIf { it.isNotBlank() }
        val open = when (val op = request.optString("op", "state")) {
            "state" -> null
            "open" -> true
            "close" -> false
            "page" -> page?.let { true } ?: throw AgentException("INVALID_REQUEST", "drawer page needs a page name")
            else -> throw AgentException("INVALID_REQUEST", "drawer op '$op' is not state, open, close or page")
        }
        return AgentUi.onMain { h.drawer(open, if (open == false) null else page) }.put("ok", true).put("command", "drawer")
    }

    /** The page named [name] (case-insensitive enum name) among [offered], or a clear error listing them. */
    internal fun <T : Enum<T>> pageNamed(name: String, offered: List<T>): T =
        offered.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
            ?: throw AgentException("INVALID_PAGE", "No drawer page '$name'; pages: ${offered.joinToString { it.name.lowercase() }}")
}

/** Settings by their on-screen label or test tag, through the same controls a person uses. */
object AgentSettings {
    private const val MENU_SETTLE_MS = 450L
    private const val APPLY_SETTLE_MS = 150L
    private const val SETTLE_READS = 8
    private const val TAG_PREFIX = "setting-"

    fun handle(context: Context, request: JSONObject): JSONObject = when (val op = request.optString("op", "list")) {
        "list" -> list(context, request.optString("query"))
        "open" -> open(context, request.optString("query"))
        "get" -> control(context, request, null)
        "set" -> {
            AgentAccess.requireCommands(context)
            if (!request.has("value") || request.isNull("value")) throw AgentException("INVALID_REQUEST", "settings set needs a value")
            control(context, request, request.optString("value"))
        }
        else -> throw AgentException("INVALID_REQUEST", "settings op '$op' is not list, open, get or set")
    }.put("ok", true).put("command", "settings")

    private fun entries(context: Context, query: String): List<SettingsEntry> {
        val frost = SessionPrefs.launcherFrost(context)
        return if (query.isBlank()) SettingsIndex.entries.filter { it.shown(frost) }
        else SettingsIndex.search(context, query, frost)
    }

    private fun describe(context: Context, entry: SettingsEntry): JSONObject = JSONObject()
        .put("title", context.getString(entry.title))
        .put("path", JSONArray(entry.path(context)))
        .put("place", entry.place.name.lowercase())
        .put("section", entry.section?.key ?: JSONObject.NULL)
        .put("tab", entry.tab ?: JSONObject.NULL)
        .put("opens", entry.section != null || entry.tab != null)

    private fun list(context: Context, query: String): JSONObject =
        JSONObject().put("settings", JSONArray(entries(context, query).map { describe(context, it) }))

    private fun open(context: Context, query: String): JSONObject {
        if (query.isBlank()) throw AgentException("INVALID_REQUEST", "settings open needs a label or search words")
        val found = entries(context, query)
        val entry = found.firstOrNull { context.getString(it.title).equals(query.trim(), ignoreCase = true) && (it.section != null || it.tab != null) }
            ?: found.firstOrNull { it.section != null || it.tab != null }
            ?: throw AgentException("NOT_IN_SETTINGS", if (found.isEmpty()) "No setting matches '$query'"
                else "'$query' is not on a settings page: " + found.joinToString("; ") { it.path(context).joinToString(" > ") })
        val title = context.getString(entry.title)
        AgentUi.onMain {
            SettingsJump.to(title)
            val section = entry.section
            val tab = entry.tab
            if (section != null) SetupTabs.openSection = section
            else if (tab != null) {
                if (tab == NavTabs.MORE) MoreTabs.editing = true
                if (tab == "downloads") DownloadsNav.showSettings = true
                RailRequest.key = tab
            }
        }
        return JSONObject().put("setting", describe(context, entry))
    }

    private class Hit(val node: SemanticsNode, val origin: IntArray, val window: Int, val windowId: Int)

    private fun flatten(): List<Hit> {
        val out = mutableListOf<Hit>()
        AgentUi.roots().forEachIndexed { index, (view, root) ->
            val origin = IntArray(2).also { view.getLocationOnScreen(it) }
            val id = System.identityHashCode(view)
            AgentUi.visitPublic(root.semanticsOwner.rootSemanticsNode) { node ->
                out += Hit(node, origin, index, id)
            }
        }
        return out
    }

    private fun SemanticsNode.tag() = config.getOrNull(SemanticsProperties.TestTag)
    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.trim()
    private fun SemanticsNode.description() = config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")?.trim()
    private fun SemanticsNode.isSwitch() = config.getOrNull(SemanticsProperties.Role) == Role.Switch ||
        config.contains(SemanticsProperties.ToggleableState)
    private fun SemanticsNode.isSlider() = config.contains(SemanticsActions.SetProgress)
    private fun SemanticsNode.clickable() = config.contains(SemanticsActions.OnClick)

    private fun locate(tag: String?, label: String?): Hit {
        val all = flatten()
        if (tag != null) {
            return all.firstOrNull { it.node.tag() == tag } ?: all.firstOrNull { it.node.tag() == TAG_PREFIX + tag }
                ?: throw AgentException("NO_SUCH_SETTING", "No control tagged '$tag' on screen; open its page first (settings open, drawer page)")
        }
        val want = label!!.trim()
        all.firstOrNull { it.node.description().equals(want, true) && (it.node.isSwitch() || it.node.isSlider()) }?.let { return it }
        for ((i, hit) in all.withIndex()) {
            if (!hit.node.text().equals(want, true)) continue
            val bounds = hit.node.boundsInWindow
            // The first control after the label is its own: a setting chip, switch or slider, or a plain button
            val control = all.drop(i + 1).firstOrNull { other ->
                other.window == hit.window && (other.node.tag()?.startsWith(TAG_PREFIX) == true || other.node.isSwitch() ||
                    other.node.isSlider() || other.node.clickable())
            } ?: continue
            if (controlBelongs(bounds.top, bounds.bottom, control.node.boundsInWindow.top)) return control
        }
        throw AgentException("NO_SUCH_SETTING", "No setting labelled '$want' on screen; open its page first (settings open, drawer page)")
    }

    /** A row's control sits beside its label or under it with the hint, never rows further down. */
    internal fun controlBelongs(labelTop: Float, labelBottom: Float, controlTop: Float): Boolean =
        controlTop <= labelBottom + (labelBottom - labelTop).coerceAtLeast(1f) * 6f

    private fun read(context: Context, hit: Hit): JSONObject {
        val node = hit.node
        val json = AgentUi.describe(node, hit.origin)
        when {
            node.isSlider() -> {
                val range = node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) ?: ProgressBarRangeInfo.Indeterminate
                json.put("kind", "slider").put("value", range.current.toDouble())
                    .put("min", range.range.start.toDouble()).put("max", range.range.endInclusive.toDouble())
            }
            node.isSwitch() -> {
                val state = node.config.getOrNull(SemanticsProperties.ToggleableState)
                val on = if (state != null) state == ToggleableState.On
                else node.config.getOrNull(SemanticsProperties.StateDescription) == context.getString(R.string.widgets_on)
                json.put("kind", "switch").put("value", on)
            }
            node.clickable() && node.tag()?.startsWith(TAG_PREFIX) == true ->
                json.put("kind", "choice").put("value", (node.text() ?: node.description())?.let(::chipText) ?: JSONObject.NULL)
            node.clickable() -> json.put("kind", "button").put("value", node.text() ?: node.description() ?: JSONObject.NULL)
            else -> json.put("kind", "text").put("value", node.text() ?: JSONObject.NULL)
        }
        return json
    }

    private fun control(context: Context, request: JSONObject, value: String?): JSONObject {
        val tag = request.optString("tag").takeIf { it.isNotBlank() }
        val label = request.optString("label").takeIf { it.isNotBlank() }
        if (tag == null && label == null) throw AgentException("INVALID_REQUEST", "Name the setting by label or tag")
        val before = AgentUi.onMain { locate(tag, label).let { AgentUi.requireUnprotected(it.node); read(context, it) } }
        val result = JSONObject().put("setting", before)
        if (value == null) return result
        val refind = before.optString("tag").takeIf { it.isNotEmpty() }
        val changed = when (before.optString("kind")) {
            "switch" -> {
                val want = switchValue(value) ?: throw AgentException("INVALID_VALUE", "'$value' is not on or off")
                if (want != before.optBoolean("value")) {
                    AgentUi.onMain {
                        val node = locate(refind, label).node
                        if (!node.isSwitch()) throw AgentException("NO_SUCH_NODE", "The switch changed")
                        click(context, node)
                    }
                    true
                } else false
            }
            "slider" -> {
                val number = value.toFloatOrNull() ?: throw AgentException("INVALID_VALUE", "'$value' is not a number")
                if (number < before.optDouble("min").toFloat() || number > before.optDouble("max").toFloat()) {
                    throw AgentException("INVALID_VALUE", "$value is outside ${before.opt("min")}..${before.opt("max")}")
                }
                if (number.toDouble() != before.optDouble("value")) {
                    AgentUi.onMain {
                        val node = locate(refind, label).node
                        AgentUi.requireUnprotected(node)
                        AgentAccess.requireCommands(context)
                        val action = node.config.getOrNull(SemanticsActions.SetProgress)?.action
                        AgentAccess.dispatchUiAction(context) {
                            if (action?.invoke(number) != true) throw AgentException("NOT_EDITABLE", "The slider did not take $value")
                        }
                    }
                    true
                } else false
            }
            "choice" -> if (before.optString("value").equals(value.trim(), true)) false else { choose(context, refind, label, value); true }
            "button" -> throw AgentException("NOT_EDITABLE", "Here that setting is a button ('${before.optString("value")}'), " +
                "not a value; click it with ui click, or set it where it is a value")
            else -> throw AgentException("NOT_EDITABLE", "That control shows text only")
        }
        var after = AgentUi.onMain { read(context, locate(refind, label)) }
        if (changed) {
            // A chip cross-fades its old and new text for a moment; read until two reads agree.
            for (attempt in 0 until SETTLE_READS) {
                Thread.sleep(APPLY_SETTLE_MS)
                val next = AgentUi.onMain { read(context, locate(refind, label)) }
                val same = next.opt("value") == after.opt("value")
                after = next
                if (same && attempt > 0) break
            }
        }
        val prompt = confirmTagFor(refind)
        var promptShown = false
        if (changed && prompt != null) AgentUi.onMain {
            after = read(context, locate(refind, label))
            promptShown = flatten().any { it.node.tag() == prompt }
        }
        val moved = changed && before.opt("value") != after.opt("value")
        if (awaitingConfirmation(changed, moved, promptShown)) {
            throw AgentException("NOT_APPLIED",
                "The app did not apply '$value'; it is asking on screen to confirm. Answer there with ui click, or leave it")
        }
        return result.put("previous", before.opt("value")).put("setting", after).put("changed", moved)
    }

    /** Some choices, like Never for background behavior, wait for a confirmation the user answers on screen. */
    internal fun awaitingConfirmation(attempted: Boolean, moved: Boolean, promptShown: Boolean): Boolean =
        attempted && !moved && promptShown

    /** The confirm button a setting's held choice shows, so another row's open prompt never answers for it. */
    internal fun confirmTagFor(settingTag: String?): String? = when (settingTag) {
        "${TAG_PREFIX}suspend" -> com.droiddeck.launcher.ui.SUSPEND_NEVER_CONFIRM_TAG
        else -> null
    }

    /** A choice chip's text without the menu arrow drawn after it. */
    internal fun chipText(text: String): String = text.trim().trimEnd('▾', '▼', '⌄').trim()

    private fun click(context: Context, node: SemanticsNode) {
        AgentAccess.requireCommands(context)
        AgentUi.click(context, node)
    }

    internal fun optionFor(node: SemanticsNode, owner: Any): Boolean =
        node.clickable() && !node.text().isNullOrBlank() &&
            generateSequence(node.parent) { it.parent }.firstNotNullOfOrNull { it.config.getOrNull(SettingMenuOptions) } === owner

    private fun choose(context: Context, tag: String?, label: String?, value: String) {
        val (owner, window, id) = AgentUi.onMain {
            val hit = locate(tag, label)
            val token = hit.node.config.getOrNull(SettingMenuAnchor)
                ?: throw AgentException("NOT_EDITABLE", "That control has no settings menu")
            click(context, hit.node)
            Triple(token, hit.windowId, hit.node.id)
        }
        Thread.sleep(MENU_SETTLE_MS)
        AgentUi.onMain {
            val all = flatten()
            val chip = all.firstOrNull { it.windowId == window && it.node.id == id &&
                it.node.config.getOrNull(SettingMenuAnchor) === owner }
                ?: throw AgentException("NO_SUCH_NODE", "The setting changed before the choice")
            val options = all.filter { optionFor(it.node, owner) }
            val labels = options.map { it.node.text()!! }
            val pick = optionIndex(labels, value)
            if (pick == null) {
                if (options.isNotEmpty()) click(context, chip.node)
                throw AgentException("INVALID_VALUE", if (labels.isEmpty()) "No menu opened for that setting"
                    else "'$value' is not one of: " + labels.joinToString(", "))
            }
            click(context, options[pick].node)
        }
    }

    /** The option a value names: an exact label, else the only label containing it. */
    internal fun optionIndex(labels: List<String>, value: String): Int? {
        val want = value.trim()
        labels.indexOfFirst { it.trim().equals(want, ignoreCase = true) }.takeIf { it >= 0 }?.let { return it }
        val partial = labels.withIndex().filter { it.value.contains(want, ignoreCase = true) }
        return partial.singleOrNull()?.index
    }

    internal fun switchValue(value: String): Boolean? = when (value.trim().lowercase()) {
        "on", "true", "1", "yes", "enable", "enabled" -> true
        "off", "false", "0", "no", "disable", "disabled" -> false
        else -> null
    }
}

/** Steam's offline mode and what its logs say about sign-in and cloud sync. */
object AgentSteam {
    private const val TAIL_BYTES = 256 * 1024L
    private const val TAIL_LINES = 40
    private val CONNECTION = Regex("""\[(Logged On|Logged Off|Logging On|Logging Off|Connecting|Connected|Disconnected)\b|LogOn|LogOff|[Oo]ffline""")
    private val CLOUD = Regex("""Starting sync|Successfully synced|Failed sync|login=|offlineMode=|Sync Disabled|PerformSyncCloud|[Cc]onflict""")

    fun handle(context: Context, request: JSONObject): JSONObject {
        AgentAccess.requireCommands(context)
        when (val op = request.optString("op", "status")) {
            "status" -> {}
            "set" -> {
                val id = request.optString("mode")
                val mode = OfflineMode.Mode.entries.firstOrNull { it.id == id }
                    ?: throw AgentException("INVALID_VALUE", "Offline mode must be auto, on or off")
                OfflineMode.setMode(context, mode)
            }
            else -> throw AgentException("INVALID_REQUEST", "steam op '$op' is not status or set")
        }
        val logs = OfflineMode.steamLogDir(context)
        return JSONObject()
            .put("ok", true).put("command", "steam")
            .put("offlineMode", OfflineMode.mode(context).id)
            .put("offlineChoice", OfflineMode.enabled(context))
            .put("offlineNow", OfflineMode.active(context))
            .put("networkOnline", com.droiddeck.launcher.frontend.AutoComponents.isOnline(context))
            .put("steamRunning", com.droiddeck.launcher.session.SessionState.running &&
                com.droiddeck.launcher.session.SessionState.mode == com.droiddeck.launcher.session.SessionService.MODE_STEAM)
            .put("wantsOfflineMode", OfflineMode.steamWantsOffline(context) ?: JSONObject.NULL)
            .put("account", OfflineMode.account(context) ?: JSONObject.NULL)
            .put("connectionLog", JSONArray(tail(File(logs, "connection_log.txt"), CONNECTION)))
            .put("cloudLog", JSONArray(tail(File(logs, "cloud_log.txt"), CLOUD)))
    }

    internal fun matching(lines: List<String>, pattern: Regex, limit: Int = TAIL_LINES): List<String> =
        lines.filter { pattern.containsMatchIn(it) }.takeLast(limit)

    internal fun connectionLines(lines: List<String>) = matching(lines, CONNECTION)

    internal fun cloudLines(lines: List<String>) = matching(lines, CLOUD)

    private fun tail(file: File, pattern: Regex): List<String> {
        if (!file.isFile) return emptyList()
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val start = (raf.length() - TAIL_BYTES).coerceAtLeast(0L)
                raf.seek(start)
                val bytes = ByteArray((raf.length() - start).toInt())
                raf.readFully(bytes)
                val lines = String(bytes, Charsets.UTF_8).lines().let { if (start > 0) it.drop(1) else it }
                matching(lines, pattern)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
