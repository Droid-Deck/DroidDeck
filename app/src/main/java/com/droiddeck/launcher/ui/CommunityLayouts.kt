package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.input.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private fun fetchText(url: String): String? = runCatching {
    (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 10_000; readTimeout = 15_000
        try {
            if (responseCode != 200) return@run null
            inputStream.use { stream ->
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (bytes.size() <= 1_000_000) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    bytes.write(buffer, 0, read)
                }
                bytes.takeIf { it.size() <= 1_000_000 }?.toString(Charsets.UTF_8.name())
            }
        } finally { disconnect() }
    }
}.getOrNull()

/** Shared Winlator layouts: the list, a preview of one as it would sit on this screen, and Use. */
@Composable
internal fun CommunityLayouts(role: InputRole, onUse: (Pair<SavedInputLayout, SavedInputBindings>) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var names by remember { mutableStateOf<List<String>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val previews = remember { mutableStateMapOf<String, Pair<SavedInputLayout, SavedInputBindings>?>() }
    val broken = remember { mutableStateMapOf<String, Boolean>() }
    var loading by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(attempt) {
        failed = false
        val text = withContext(Dispatchers.IO) { fetchText(WinlatorLayouts.INDEX_URL) }
        names = text?.let(WinlatorLayouts::parseIndex)
        failed = names.isNullOrEmpty()
    }
    Text(stringResource(R.string.flow_community_hint), Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    SettingsGroup(stringResource(R.string.flow_community)) {
        val list = names
        when {
            failed -> ActionRow(stringResource(R.string.flow_community_failed), null, stringResource(R.string.input_capture_retry), { attempt++ })
            list == null -> Text(stringResource(R.string.flow_loading), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> for (file in list) {
                val title = file.removeSuffix(".icp").removeSuffix(".ICP")
                val preview = previews[file]
                SettingsRow(title, if (broken[file] == true) stringResource(R.string.flow_community_failed) else null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        preview?.let { InputLayoutThumbnail(it.first, role) }
                        if (preview == null) SecondaryButton(stringResource(if (loading == file) R.string.flow_loading else R.string.flow_preview),
                            enabled = loading == null, compact = true, modifier = Modifier.testTag("community-preview-$title")) {
                            loading = file
                            scope.launch {
                                val metrics = inputDisplayMetrics(context, role)
                                val raw = withContext(Dispatchers.IO) { fetchText(WinlatorLayouts.fileUrl(file)) }
                                previews[file] = raw?.let {
                                    WinlatorLayouts.import(it, title, if (role == InputRole.PRIMARY) InputLayoutScreen.MAIN else InputLayoutScreen.SECONDARY,
                                        metrics.widthPixels, metrics.heightPixels)
                                }
                                broken[file] = previews[file] == null
                                loading = null
                            }
                        }
                        else PrimaryButton(stringResource(R.string.flow_use), compact = true, modifier = Modifier.testTag("community-use-$title")) { onUse(preview) }
                    }
                }
            }
        }
    }
}
