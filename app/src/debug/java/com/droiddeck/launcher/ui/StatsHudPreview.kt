package com.droiddeck.launcher.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.hud.FrameStats
import com.droiddeck.launcher.session.StatsHud
import java.io.File

@Composable
private fun StatsArtwork(steam: Boolean = false) = PreviewHost {
    val context = LocalContext.current
    val cover = remember(steam) {
        if (steam) null else File(context.cacheDir, "stats-preview-capsule.png").also { file ->
            val art = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(art)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, 240f, 360f, 0xff5338a5.toInt(), 0xffeca77e.toInt(), Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, 240f, 360f, paint)
            paint.shader = null
            paint.color = 0xfffbebad.toInt()
            canvas.drawCircle(153f, 121f, 40f, paint)
            paint.color = 0xff2b2054.toInt()
            canvas.drawPath(android.graphics.Path().apply {
                moveTo(0f, 242f)
                lineTo(77f, 168f)
                lineTo(127f, 228f)
                lineTo(183f, 169f)
                lineTo(240f, 221f)
                lineTo(240f, 360f)
                lineTo(0f, 360f)
                close()
            }, paint)
            file.outputStream().use { art.compress(Bitmap.CompressFormat.PNG, 100, it) }
            art.recycle()
        }
    }
    StatsHudView(StatsHud.GAME, HudData(
        fps = 60.3f, avgFps = 59.8f, lows = FrameStats.Lows.EMPTY, graph = FloatArray(180) { 16.4f + (it % 7) / 10f },
        slowPerMinute = 0, engine = if (steam) "" else "DXVK", resolution = "1920x1080 @ 60Hz", refreshHz = 60,
        proton = if (steam) null else "DroidDeck-Proton 11-19.1", device = null, gpuName = "", fanRpm = null,
        title = if (steam) stringResource(steamClientLabel("arm64")) else "Sample Game: A Long Title",
        cover = cover, played = if (steam) null else "2:21", clock = "3:13 PM",
        fpsHistory = emptyList(), cpuHistory = emptyList(), gpuHistory = emptyList(),
        coreGroups = emptyList(), gameCores = emptySet(), fahrenheit = false, tempColor = { _, _ -> Color.White },
        redC = { null }, steamClient = steam,
    ), Modifier.fillMaxSize()) {}
}

@DroidDeckPreviews @Composable private fun StatsGameArtworkPreview() = StatsArtwork()
@DroidDeckPreviews @Composable private fun StatsSteamArtworkPreview() = StatsArtwork(steam = true)

internal val statsArtworkPreviewCases = listOf(
    PreviewCase("stats-game-artwork") { StatsArtwork() },
    PreviewCase("stats-steam-artwork") { StatsArtwork(steam = true) },
)
