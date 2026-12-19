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
        if (supported) {
            ProcessorRow(false, available)
            val job by HexenInstaller.status.collectAsState()
            val context = LocalContext.current
            if (remember(job?.busy) { HexenPack.ready(context, false) })
                ProcessorRow(false, available, detail = true)
        }
        ProcessorRow(true, true)
    }
}

@Composable
private fun ProcessorRow(gpu: Boolean, available: Boolean, detail: Boolean = false) {
    val context = LocalContext.current
    val job by HexenInstaller.status.collectAsState()
    val current = job?.takeIf { it.gpu == gpu && it.detail == detail }
    val ready = remember(gpu, detail, current?.busy) { HexenPack.ready(context, gpu, detail) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) HexenInstaller.start(context, uri, gpu, detail)
    }
    val hint = when {
        current != null -> stringResource(current.message, current.percent)
        !available -> stringResource(R.string.hexen_locked)
        ready -> stringResource(R.string.hexen_installed)
        detail -> stringResource(R.string.hexen_detail_hint)
        gpu -> stringResource(R.string.hexen_gpu_hint)
        else -> stringResource(R.string.hexen_select)
    }
    val label = if (gpu) R.string.hexen_gpu else if (detail) R.string.hexen_detail else R.string.hexen_ready
    SettingsRow(stringResource(label), hint, hintLines = 5) {
        PadTextButton(enabled = job?.busy != true && available, onClick = { picker.launch(arrayOf("*/*")) }) {
            Text(stringResource(if (ready) R.string.hexen_rebuild else R.string.hexen_choose))
        }
    }
}
