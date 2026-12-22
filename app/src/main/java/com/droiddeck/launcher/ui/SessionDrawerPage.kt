package com.droiddeck.launcher.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.session.SessionPrefs

/** HUD holds the Performance page and GAMES the Game page; the names stay because saved page orders use them. */
internal enum class SessionDrawerPage(val firstControl: String) {
    CONTROLLER("section-controller-input"),
    HUD("section-performance-pacing"),
    POWER("section-power-manage"),
    FRAMEGEN("fg"),
    DISPLAY("section-display"),
    EFFECTS("section-effects-look"),
    GAMES("section-game-profile"),
    COMPATIBILITY("compat-recent"),
    VR("section-vr-steamvr"),
    SESSION("pause"),
    MORE("more-edit"),
    ACHIEVEMENTS("achievements"),
    AGENT("agent-input"),
}

internal object DrawerPages {
    private val defaultOrder = SessionDrawerPage.entries.toMutableList().apply {
        remove(SessionDrawerPage.VR)
        add(indexOf(SessionDrawerPage.MORE) + 1, SessionDrawerPage.VR)
    }.toList()

    var order by mutableStateOf(defaultOrder)
        private set
    var hidden by mutableStateOf(emptySet<SessionDrawerPage>())
        private set

    /** The order captured when a page row was grabbed in Arrange pages; Back restores it. */
    var heldFrom: List<SessionDrawerPage>? = null

    fun hideable(page: SessionDrawerPage) = page != SessionDrawerPage.SESSION && page != SessionDrawerPage.MORE

    fun load(context: Context) {
        order = arrange(SessionPrefs.drawerPageOrder(context))
        hidden = SessionPrefs.drawerPageHidden(context).mapNotNull { name -> SessionDrawerPage.entries.firstOrNull { it.name == name } }
            .filter(::hideable).toSet()
    }

    fun arrange(saved: List<String>): List<SessionDrawerPage> {
        if (saved.isEmpty()) return defaultOrder
        val all = SessionDrawerPage.entries
        val out = saved.mapNotNull { name -> all.firstOrNull { it.name == name } }.distinct().toMutableList()
        for (page in all.filterNot { it in out }) {
            val before = all.subList(0, all.indexOf(page)).lastOrNull { it in out }
            out.add(if (before == null) 0 else out.indexOf(before) + 1, page)
        }
        return out
    }

    fun setHidden(context: Context, page: SessionDrawerPage, hide: Boolean) {
        hidden = if (hide && hideable(page)) hidden + page else hidden - page
        if (DevPreview.drawer == null) SessionPrefs.setDrawerPageHidden(context, hidden.map { it.name }.toSet())
    }

    /** [placed] holds the pages on offer in their new order; pages not on offer keep their slots. */
    fun rearrange(context: Context, placed: List<SessionDrawerPage>) {
        if (placed.isEmpty() || !order.containsAll(placed)) return
        val next = placed.iterator()
        order = order.map { if (it in placed) next.next() else it }
        if (DevPreview.drawer == null) SessionPrefs.setDrawerPageOrder(context, order.map { it.name })
    }

    fun reset(context: Context) {
        order = defaultOrder
        hidden = emptySet()
        if (DevPreview.drawer != null) return
        SessionPrefs.setDrawerPageOrder(context, order.map { it.name })
        SessionPrefs.setDrawerPageHidden(context, emptySet())
    }

    fun isDefault() = order == defaultOrder && hidden.isEmpty()
}

internal fun offeredDrawerPages(
    hasAchievements: Boolean = false, hasAgent: Boolean = com.droiddeck.launcher.agent.AgentTab.shown,
): List<SessionDrawerPage> =
    DrawerPages.order.filter {
        (hasAchievements || it != SessionDrawerPage.ACHIEVEMENTS) &&
            (hasAgent || it != SessionDrawerPage.AGENT)
    }

internal fun sessionDrawerPages(
    hasAchievements: Boolean = false, hasAgent: Boolean = com.droiddeck.launcher.agent.AgentTab.shown,
): List<SessionDrawerPage> = offeredDrawerPages(hasAchievements, hasAgent).filter { it !in DrawerPages.hidden }

internal fun defaultDrawerPage(
    hasAchievements: Boolean = false, hasAgent: Boolean = com.droiddeck.launcher.agent.AgentTab.shown,
): SessionDrawerPage = sessionDrawerPages(hasAchievements, hasAgent).strip().first()

/** The pages shown as tabs: everything up to and including the More tab. */
internal fun List<SessionDrawerPage>.strip(): List<SessionDrawerPage> {
    val more = indexOf(SessionDrawerPage.MORE)
    return if (more < 0) this else subList(0, more + 1)
}

/** The pages kept inside More: those after the More tab. */
internal fun List<SessionDrawerPage>.inMore(): List<SessionDrawerPage> {
    val more = indexOf(SessionDrawerPage.MORE)
    return if (more < 0) emptyList() else subList(more + 1, size)
}

/** The tab that stands for [page]: the More tab for a page kept inside More. */
internal fun List<SessionDrawerPage>.tabFor(page: SessionDrawerPage): SessionDrawerPage =
    if (page in inMore()) SessionDrawerPage.MORE else page

internal fun List<SessionDrawerPage>.step(current: SessionDrawerPage, direction: Int): SessionDrawerPage {
    val index = indexOf(current).coerceAtLeast(0)
    return this[Math.floorMod(index + direction, size)]
}
