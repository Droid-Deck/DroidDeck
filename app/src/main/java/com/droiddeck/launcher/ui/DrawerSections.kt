package com.droiddeck.launcher.ui

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs

/**
 * Inside the session menu every top-level settings group folds to its header and a summary of its values.
 * Groups start folded; a group the player opens or folds stays that way across sessions. A group holding a question
 * that blocks the rest of its page is pinned open until it is answered.
 */
internal object DrawerSectionState {
    private val chosen = mutableStateMapOf<String, Boolean>()

    fun load(context: Context) {
        if (DevPreview.drawer != null) return
        chosen.clear()
        chosen.putAll(SessionPrefs.drawerSections(context))
    }

    /** Sections that start open until the user folds them: the Power page's master switch should be seen first. */
    private val OPEN_AT_FIRST = setOf("power-manage")

    fun isOpen(key: String) = chosen[key] ?: (key in OPEN_AT_FIRST)

    /** Previews open the sections they mean to show. */
    fun openForPreview(context: Context, keys: List<String>) {
        keys.forEach { chosen[it] = true }
        SessionPrefs.setDrawerSections(context, chosen.toMap())
    }

    fun toggle(context: Context, key: String) {
        chosen[key] = !isOpen(key)
        if (DevPreview.drawer == null) SessionPrefs.setDrawerSections(context, chosen.toMap())
    }
}

internal class DrawerSections(val context: Context, val track: (String) -> Modifier)

internal val LocalDrawerSections = compositionLocalOf<DrawerSections?> { null }

@Composable
internal fun DrawerSection(
    sections: DrawerSections, key: String, title: String, summary: String?, tag: String?, pinnedOpen: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val open = pinnedOpen || DrawerSectionState.isOpen(key)
    val source = remember { MutableInteractionSource() }
    val hot = source.collectIsFocusedAsState().value || source.collectIsHoveredAsState().value
    val rotation by animateFloatAsState(if (open) 180f else 0f, Motion.tw(180), label = "sectionArrow")
    val state = stringResource(if (open) R.string.widgets_expanded else R.string.widgets_collapsed)
    val toggle = { if (!pinnedOpen) DrawerSectionState.toggle(sections.context, key) }
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.fillMaxWidth().padding(top = 6.dp).clip(shape)
            .background(colors.surface).border(1.dp, if (open) pal.line2 else pal.line, shape),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .then(sections.track("section-$key"))
                .testTag("drawer-section-$key")
                .background(if (hot) pal.signal.copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent)
                .glideBorder(hot, shape, pal.signal)
                .hoverable(source)
                .clickable(interactionSource = source, indication = LocalIndication.current, role = Role.Button, onClick = toggle)
                .controllerConfirm(onClick = toggle)
                .semantics { contentDescription = title; stateDescription = state }
                .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(title.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp,
                        color = if (open) colors.onBackground else colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false))
                    if (tag != null) Text(
                        tag, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = pal.signal, maxLines = 1,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(pal.signal.copy(alpha = 0.14f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                if (!open && !summary.isNullOrEmpty()) Text(
                    summary, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Icon(Icons.Outlined.ExpandMore, contentDescription = null, tint = colors.onSurfaceVariant,
                modifier = Modifier.size(22.dp).rotate(rotation))
        }
        AnimatedVisibility(open, enter = expandVertically(Motion.tw(200)) + fadeIn(Motion.tw(160)),
            exit = shrinkVertically(Motion.tw(160)) + fadeOut(Motion.tw(120))) {
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                // Only top-level groups fold; groups and dialogs opened from inside one draw normally.
                CompositionLocalProvider(LocalDrawerSections provides null) { content() }
            }
        }
    }
}
