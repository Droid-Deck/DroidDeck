package com.droiddeck.launcher.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs

@Composable
internal fun MorePage(s: FrontEndState, a: FrontEndActions, onSelect: (String) -> Unit, modifier: Modifier) {
    val keys = NavTabs.more(s)
    val open: (String) -> Unit = { key -> if (key == "components") a.onComponents(true) else onSelect(key) }
    val context = LocalContext.current
    var rows by remember(context) { mutableStateOf(SessionPrefs.moreTabRows(context)) }
    Column(modifier.verticalScroll(rememberScrollState())) {
        PageHeader(stringResource(R.string.rail_more)) {
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                HeaderIconButton(
                    stringResource(if (rows) R.string.fm_grid_view else R.string.stores_view_list),
                    if (rows) Icons.Filled.GridView else Icons.Filled.ViewList, "more-layout",
                    Modifier.size(48.dp).testTag("more-layout"),
                ) {
                    rows = !rows
                    SessionPrefs.setMoreTabRows(context, rows)
                }
                HeaderIconButton(
                    stringResource(R.string.more_edit_tabs), Icons.Filled.Edit, "more-edit-tabs",
                    Modifier.focusRequester(MoreTabs.button).size(48.dp).testTag("more-edit-tabs"),
                ) { MoreTabs.editing = true }
            }
        }
        if (rows) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                keys.forEachIndexed { index, key ->
                    MoreTile(s, key, first = index == 0, rows = true, modifier = Modifier.fillMaxWidth()) { open(key) }
                }
            }
        } else BoxWithConstraints(Modifier.fillMaxWidth()) {
            val gap = 12.dp
            val columns = ((maxWidth + gap) / (160.dp + gap)).toInt().coerceIn(2, 5)
            Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                keys.chunked(columns).forEachIndexed { r, row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        row.forEachIndexed { c, key ->
                            MoreTile(s, key, first = r == 0 && c == 0, rows = false, modifier = Modifier.weight(1f)) { open(key) }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MoreTile(s: FrontEndState, key: String, first: Boolean, rows: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val (label, icon) = railLabelIcon(key)
    val src = remember { MutableInteractionSource() }
    val hot = rememberHot(src)
    val shape = RoundedCornerShape(18.dp)
    val count = railCount(s, key)
    val badge = railBadge(s, key)
    Box(
        contentAlignment = if (rows) Alignment.CenterStart else Alignment.Center,
        modifier = modifier
            .then(if (first) Modifier.paneEntry() else Modifier.paneItem("more:$key"))
            .testTag("more-$key")
            .height(if (rows) 60.dp else 112.dp).clip(shape)
            .background(colors.surface).then(if (hot) Modifier.background(pal.signal.copy(alpha = 0.12f)) else Modifier)
            .glideBorder(hot, shape, pal.signal, pal.line)
            .hoverable(src)
            .clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Tab, onClick = onClick)
            .controllerConfirm(onClick = onClick),
    ) {
        val tint = if (hot) pal.signal else colors.onSurfaceVariant
        val title: @Composable (Modifier) -> Unit = { labelModifier ->
            Text(stringResource(label), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = labelModifier)
        }
        val attention: @Composable () -> Unit = {
            Box(Modifier.size(9.dp).clip(CircleShape).background(AttentionAmber))
        }
        if (rows) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
                title(Modifier.weight(1f))
                if (badge) attention()
                if (count > 0) CountPill(count)
            }
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(30.dp))
                title(Modifier.padding(horizontal = 8.dp))
            }
            if (badge) Box(Modifier.align(Alignment.TopEnd).padding(12.dp)) { attention() }
            if (count > 0) Box(Modifier.align(Alignment.TopEnd).padding(10.dp)) { CountPill(count) }
        }
    }
}
