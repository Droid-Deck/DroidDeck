package com.droiddeck.launcher.gameport.core.designsystem

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/designsystem/app/gameport/core/designsystem/NotificationBell.kt

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentEnforcement
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The colour of the number on a bell, and of a line that is new. */
val NotificationOrange = Color(0xFFFF9800)

/**
 * The bell of the app, the same on the game page and on the home: always white; still when it has nothing to tell, with a small shake (now and then again while it is not looked at) and the orange
 * number of what it tells when [count] is above zero.
 */
@Composable
fun NotificationBell(count: Int, onClick: () -> Unit, contentDescription: String, modifier: Modifier = Modifier, buttonModifier: Modifier = Modifier, size: Dp = 40.dp) {
    val angle = remember { Animatable(0f) }
    LaunchedEffect(count > 0) {
        try {
            while (count > 0) {
                for (target in listOf(-14f, 12f, -9f, 6f, 0f)) angle.animateTo(target, tween(70))
                delay(SHAKE_EVERY_MS)
            }
        } finally {
            // Stopped in the middle of a shake, the bell does not stay tilted.
            withContext(NonCancellable) { angle.snapTo(0f) }
        }
    }
    // 40 dp stays 40 dp: the 48 dp Android keeps for a finger would make the bell larger than the buttons beside it, and put its arrow off centre.
    CompositionLocalProvider(LocalMinimumInteractiveComponentEnforcement provides false) {
    Box(modifier) {
        GlassIconButton(onClick = onClick, modifier = buttonModifier.size(size)) {
            Icon(
                Icons.Filled.Notifications,
                contentDescription = contentDescription,
                tint = Color.White,
                modifier = Modifier.rotate(angle.value),
            )
        }
        if (count > 0) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF1B1B1B),
                modifier = Modifier.align(Alignment.TopEnd).size(16.dp).background(NotificationOrange, CircleShape).wrapContentSize(Alignment.Center),
            )
        }
    }
    }
}

/** One line of a bell's card: a dot (orange while new), the words, a chevron when tapping leads somewhere, and a check that marks it as read. Same as the lines of the game page. */
@Composable
fun BellLine(text: String, new: Boolean, onClick: () -> Unit, readLabel: String, onRead: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (new) NotificationOrange else Color.White.copy(alpha = 0.3f)))
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = if (new) NotificationOrange else Color.White)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(16.dp))
        if (onRead != null) GlassIconButton(onClick = onRead, modifier = Modifier.size(28.dp)) { Icon(Icons.Filled.Check, contentDescription = readLabel, modifier = Modifier.size(16.dp)) }
    }
}

private const val SHAKE_EVERY_MS = 9_000L
