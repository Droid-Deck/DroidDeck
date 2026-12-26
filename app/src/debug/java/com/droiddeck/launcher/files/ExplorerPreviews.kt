package com.droiddeck.launcher.files

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.ui.PreviewCase
import com.droiddeck.launcher.ui.PreviewHost
import java.io.File

private fun sampleFolder(context: Context): File {
    val home = File(context.cacheDir, "preview/Download")
    if (home.isDirectory) return home
    home.mkdirs()
    listOf("Emulation", "Mods", "Screenshots", "Backups").forEach { File(home, it).mkdir() }
    val sizes = mapOf("Balatro-mod-pack.zip" to 4_800_000, "Hollow Knight saves.7z" to 380_000, "Setup.exe" to 9_200_000, "Trailer.mp4" to 6_400_000, "Theme song.mp3" to 3_100_000,
        "Manual.pdf" to 1_200_000, "notes.txt" to 2_400, "launcher.apk" to 7_700_000, "user.sav" to 65_536)
    sizes.forEach { (name, size) -> java.io.RandomAccessFile(File(home, name), "rw").use { it.setLength(size.toLong()) } }
    val picture = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF3D7EA6.toInt()) }
    File(home, "Screenshot 1.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 90, it) }
    return home
}

@Composable
private fun Explorer(grid: Boolean = false, pick: PickRequest? = null, setUp: ExplorerState.(File) -> Unit = {}) = PreviewHost {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember {
        val home = sampleFolder(context)
        ExplorerState(context, scope, home, pick).apply {
            view(grid, compact = false)
            for (side in sides) side.tab.apply {
                if (side === sides[1]) { place = Place.Folder(home); root = home }
                read = dir?.let(FileListing::read).orEmpty()
                loading = false
            }
            setUp(home)
        }
    }
    ExplorerScreen(state)
}

private fun ExplorerState.entry(name: String) = tab.read.first { it.name == name }

internal val explorerPreviewCases: List<PreviewCase> = listOf(
    PreviewCase("files-list") { Explorer() },
    PreviewCase("files-grid") { Explorer(grid = true) },
    PreviewCase("files-split") { Explorer { showSplit(true) } },
    PreviewCase("files-selection") { Explorer { listOf("Mods", "notes.txt", "Setup.exe").forEach { toggle(tab, entry(it)) } } },
    PreviewCase("files-tabs") { Explorer { newTab(Place.Folder(File(it, "Mods"))); showTab(sides[0], 0) } },
    PreviewCase("files-properties") { Explorer { dialog = ExplorerDialog.Properties(listOf(entry("Manual.pdf"))) } },
    PreviewCase("files-open-with") { Explorer { onAddGame = {}; dialog = ExplorerDialog.OpenWith(File(it, "Setup.exe")) } },
    PreviewCase("files-pick-folder") { Explorer(pick = PickRequest(true, emptyList(), "Choose a ROMs folder") {}) },
)
