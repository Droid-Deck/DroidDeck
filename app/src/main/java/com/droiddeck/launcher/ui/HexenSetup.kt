package com.droiddeck.launcher.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.HexenInstaller
import com.droiddeck.launcher.HexenPack
import com.droiddeck.launcher.R

@Composable
internal fun HexenSetup(supported: Boolean, available: Boolean) {
    SettingsGroup(stringResource(R.string.hexen_title)) {
        if (supported) ProcessorRow(false, available)
        ProcessorRow(true, true)
    }
}

@Composable
private fun ProcessorRow(gpu: Boolean, available: Boolean) {
    val context = LocalContext.current
    val job by HexenInstaller.status.collectAsState()
    val current = job?.takeIf { it.gpu == gpu }
    val ready = remember(gpu, current?.busy) { HexenPack.ready(context, gpu) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) HexenInstaller.start(context, uri, gpu)
    }
    val hint = when {
        current != null -> stringResource(current.message, current.percent)
        !available -> stringResource(R.string.hexen_locked)
        ready -> stringResource(R.string.hexen_installed)
        gpu -> stringResource(R.string.hexen_gpu_hint)
        else -> stringResource(R.string.hexen_select)
    }
    SettingsRow(stringResource(if (gpu) R.string.hexen_gpu else R.string.hexen_ready), hint, hintLines = 5) {
        PadTextButton(enabled = job?.busy != true && available, onClick = { picker.launch(arrayOf("*/*")) }) {
            Text(stringResource(if (ready) R.string.hexen_rebuild else R.string.hexen_choose))
        }
    }
}
