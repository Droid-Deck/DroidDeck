package com.droiddeck.launcher.ui

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.HexenPack
import com.droiddeck.launcher.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HexenSetup(supported: Boolean, available: Boolean) {
    SettingsGroup(stringResource(R.string.hexen_title)) {
        if (supported) PackRow(false, available)
        PackRow(true, true)
    }
}

@Composable
private fun PackRow(gpu: Boolean, available: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ready by remember(gpu) { mutableStateOf(HexenPack.ready(context, gpu)) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openInputStream(uri)).use {
                        HexenPack.install(HexenPack.dir(context, gpu), it, gpu)
                    }
                }
                ready = true
                failed = false
            } catch (e: Exception) {
                Log.w("HexEn", "Import failed", e)
                failed = true
            } finally {
                busy = false
            }
        }
    }
    SettingsRow(stringResource(if (gpu) R.string.hexen_gpu else R.string.hexen_ready), stringResource(when {
            busy -> R.string.hexen_busy
            failed -> R.string.hexen_invalid
            !available -> R.string.hexen_locked
            ready -> R.string.hexen_installed
            gpu -> R.string.hexen_gpu_hint
            else -> R.string.hexen_select
        }), hintLines = 5) {
            PadTextButton(enabled = !busy, onClick = { picker.launch(arrayOf("application/zip", "application/x-zip-compressed")) }) {
                Text(stringResource(R.string.hexen_import))
            }
        }
}
