package com.droiddeck.launcher.files

import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.ui.LocalPalette
import com.droiddeck.launcher.ui.Motion
import com.droiddeck.launcher.ui.controllerConfirm
import com.droiddeck.launcher.ui.focusGlide

internal data class RailItem(val label: String, val icon: ImageVector, val selected: Boolean, val onClick: () -> Unit)

internal data class RailSection(val header: String, val items: List<RailItem>)

private const val FOLDED = "places_folded"

/** The places beside the files. Folded, only their icons stay. */
@Composable
internal fun PlacesRail(title: String, sections: List<RailSection>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val pal = LocalPalette.current
    val colors = MaterialTheme.colorScheme
    val prefs = remember { context.getSharedPreferences("file_manager", Context.MODE_PRIVATE) }
    var folded by remember { mutableStateOf(prefs.getBoolean(FOLDED, false)) }
    val fold = { folded = !folded; prefs.edit().putBoolean(FOLDED, folded).apply() }
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.fillMaxHeight().animateContentSize(Motion.tw(180)).width(if (folded) 60.dp else 188.dp)
            .verticalScroll(rememberScrollState()).padding(horizontal = 8.dp).padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        sections.forEachIndexed { index, section ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = if (index == 0 || !folded) 34.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (folded) Arrangement.Center else Arrangement.SpaceBetween,
            ) {
                if (!folded) Text(section.header, color = colors.onSurfaceVariant, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 10.dp))
                if (index == 0) Box(
                    Modifier.size(32.dp).focusGlide(CircleShape).clip(CircleShape).testTag("files-rail-fold").semantics { contentDescription = title }
                        .clickable(role = Role.Button, onClick = fold).controllerConfirm(onClick = fold),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (folded) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                }
            }
            section.items.forEach { item ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).focusGlide(shape).clip(shape)
                        .background(if (item.selected) pal.signal.copy(alpha = 0.14f) else Color.Transparent)
                        .selectable(item.selected, role = Role.Tab, onClick = item.onClick).controllerConfirm(onClick = item.onClick)
                        .then(if (folded) Modifier.semantics { contentDescription = item.label } else Modifier)
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (folded) Arrangement.Center else Arrangement.spacedBy(12.dp),
                ) {
                    Icon(item.icon, null, tint = if (item.selected) pal.signal else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    if (!folded) Text(item.label, color = if (item.selected) pal.signal else colors.onBackground, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
