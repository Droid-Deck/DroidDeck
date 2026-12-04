package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.Store


internal val FlathubTeal = Color(0xFF3FB8AF)
internal val FlathubInk = Color(0xFF04211F)

internal const val FLATHUB = "flathub"

internal class SourceColours(val fill: Color, val ink: Color, val dot: Color)

internal val FavoritesColours = SourceColours(Color(0xFF3D1A26), Color(0xFFFFB3C8), Color(0xFFFF5C8A))

internal fun sourceColours(source: String): SourceColours = when (source) {
    Store.GOG.id -> SourceColours(Color(0xFF3A1A3C), Color(0xFFE6A3EA), Color(0xFFC25BC8))
    Store.EPIC.id -> SourceColours(Color(0xFF2A2A2A), Color(0xFFDDDDDD), Color(0xFFBDBDBD))
    Store.AMAZON.id -> SourceColours(Color(0xFF3A2A0A), Color(0xFFFFC266), Color(0xFFFF9900))
    Store.XBOX.id -> SourceColours(Color(0xFF17381B), Color(0xFFC6EDC2), Color(0xFF70C850))
    Store.ITCH.id -> SourceColours(Color(0xFF3A1A1E), Color(0xFFFFB3B3), Color(0xFFFF5C5C))
    Store.GAMEJOLT.id -> SourceColours(Color(0xFF232E00), Color(0xFFE3FF66), Color(0xFFCCFF00))
    Store.BATTLENET.id -> SourceColours(Color(0xFF0A2440), Color(0xFF9DD1FF), Color(0xFF148EFF))
    Store.UBISOFT.id -> SourceColours(Color(0xFF0B1E44), Color(0xFFA8C6FF), Color(0xFF2E7DFF))
    Store.EA.id -> SourceColours(Color(0xFF3A0E12), Color(0xFFFF9A9A), Color(0xFFFF4747))
    Store.ROCKSTAR.id -> SourceColours(Color(0xFF3A2A06), Color(0xFFFFD780), Color(0xFFFCAF17))
    Library.SOURCE_STEAM, Store.STEAM.id -> SourceColours(Color(0xFF16293D), Color(0xFF7CC4FF), Color(0xFF1A9FFF))
    Library.SOURCE_COLLECTION -> SourceColours(Color(0xFF2B1A3D), Color(0xFFD2A8FF), Color(0xFFA25BFF))
    FLATHUB -> SourceColours(Color(0xFF0B2E2B), Color(0xFF9FE3DD), FlathubTeal)
    else -> SourceColours(Color(0xFF1A1D22), Color(0xFF9AA3AF), Color(0xFF9AA3AF))
}

@Composable
internal fun sourceLabel(source: String): String = when (source) {
    Library.SOURCE_STEAM, Store.STEAM.id -> stringResource(R.string.source_steam)
    Library.SOURCE_COLLECTION -> stringResource(R.string.soundtracks_collections)
    Store.GOG.id -> Store.GOG.label
    Store.EPIC.id -> Store.EPIC.label
    Store.AMAZON.id -> Store.AMAZON.label
    Store.XBOX.id -> Store.XBOX.label
    Store.ITCH.id -> Store.ITCH.label
    Store.GAMEJOLT.id -> Store.GAMEJOLT.label
    Store.BATTLENET.id -> Store.BATTLENET.label
    Store.UBISOFT.id -> Store.UBISOFT.shortLabel
    Store.EA.id -> Store.EA.label
    Store.ROCKSTAR.id -> Store.ROCKSTAR.shortLabel
    else -> stringResource(R.string.source_added)
}

@Composable
internal fun SourceChip(source: String, small: Boolean = false, modifier: Modifier = Modifier, label: String? = null, colours: SourceColours? = null) {
    val c = colours ?: sourceColours(source)
    Text(
        label ?: sourceLabel(source), fontSize = if (small) 10.sp else 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.4.sp,
        color = c.ink, maxLines = 1,
        modifier = modifier.clip(RoundedCornerShape(6.dp)).background(c.fill)
            .padding(horizontal = if (small) 6.dp else 8.dp, vertical = if (small) 1.dp else 2.dp),
    )
}

/** The store a card comes from, as a full-width band above its art. */
@Composable
internal fun SourceBanner(source: String, modifier: Modifier = Modifier, label: String? = null, colours: SourceColours? = null) {
    val c = colours ?: sourceColours(source)
    Box(modifier.fillMaxWidth().heightIn(min = 20.dp).background(c.fill).padding(horizontal = 8.dp, vertical = 3.dp), contentAlignment = Alignment.CenterStart) {
        Text(
            label ?: sourceLabel(source), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp, lineHeight = 12.sp,
            color = c.ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun StateChip(text: String, tone: ChipTone, small: Boolean = false, fraction: Float? = null, key: Any? = null) {
    val pal = LocalPalette.current
    val (fill, ink) = when (tone) {
        ChipTone.OK -> Color(0xFF16321F) to pal.good
        ChipTone.BUSY -> pal.signal.copy(alpha = 0.18f) to pal.signal
        ChipTone.WARN -> Color(0xFF3A2E10) to Color(0xFFFFC24D)
        ChipTone.DEAL -> Color(0xFF1E3A1A) to Color(0xFF9BE27A)
        ChipTone.PLAIN -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    val shape = RoundedCornerShape(6.dp)
    Box(Modifier.clip(shape).background(fill)) {
        if (fraction != null) ChipFill(fraction, key, ink.copy(alpha = 0.26f))
        Text(
            text, fontSize = if (small) 9.sp else 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.3.sp, color = ink, maxLines = 1,
            modifier = Modifier.padding(horizontal = if (small) 5.dp else 8.dp, vertical = if (small) 1.dp else 2.dp),
        )
    }
}

internal enum class ChipTone { OK, BUSY, WARN, DEAL, PLAIN }
