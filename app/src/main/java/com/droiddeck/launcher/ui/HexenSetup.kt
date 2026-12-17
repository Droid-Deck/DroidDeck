package com.droiddeck.launcher.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.HexenInstaller
import com.droiddeck.launcher.HexenPack
import com.droiddeck.launcher.NssPack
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
    if (android.os.Build.VERSION.SDK_INT >= 31 &&
        (android.os.Build.SOC_MODEL.startsWith("SM8750") || android.os.Build.SOC_MODEL == "CQ8725S" ||
            com.droiddeck.launcher.session.UpscaleComponent.npuArch() == "v79")) NssSetup()
}

@Composable
internal fun NssSetup() {
    val context = LocalContext.current
    val job by NssPack.state.collectAsState()
    val ready = remember(job) { NssPack.ready(context) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) NssPack.install(context, uri)
    }
    SettingsGroup(stringResource(R.string.nss_title)) {
        SettingsRow(stringResource(R.string.nss_model), when {
            ready -> stringResource(R.string.nss_installed)
            job != null -> stringResource(job!!.message, job!!.percent)
            else -> stringResource(R.string.nss_setup)
        }, hintLines = 5) {
            if (!ready) PadTextButton(enabled = job?.busy != true, onClick = { NssPack.install(context, null) }) {
                Text(stringResource(R.string.nss_install))
            }
        }
        if (!ready) SettingsRow(stringResource(R.string.nss_file), NssPack.MODEL) {
            PadTextButton(enabled = job?.busy != true, onClick = { picker.launch(arrayOf("*/*")) }) {
                Text(stringResource(R.string.nss_import))
            }
        }
        SettingsRow(stringResource(R.string.nss_license), null) {
            val browser = androidx.compose.ui.platform.LocalUriHandler.current
            PadTextButton(onClick = { browser.openUri(NssPack.SOURCE) }) {
                Text(stringResource(R.string.nss_source))
            }
        }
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
