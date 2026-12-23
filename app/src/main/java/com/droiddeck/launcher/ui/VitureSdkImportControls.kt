package com.droiddeck.launcher.ui

import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.agent.AgentAccess
import com.droiddeck.launcher.glasses.Glasses
import com.droiddeck.launcher.glasses.GlassesState
import com.droiddeck.launcher.glasses.VitureSdkImport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun VitureSdkImportControls(glasses: GlassesState, visible: Boolean) {
    val context = LocalContext.current
    val session = LocalActivityResultRegistryOwner.current as? SessionActivity
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<VitureSdkImport.Prepared?>(null) }
    var busy by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var errorTitle by remember { mutableStateOf(R.string.viture_sdk_import_failed) }
    val fallbackError = stringResource(R.string.viture_sdk_import_failed)
    fun discard() {
        val candidate = pending
        pending = null
        if (candidate != null) scope.launch(NonCancellable + Dispatchers.IO) { candidate.close() }
    }
    DisposableEffect(Unit) {
        onDispose {
            val candidate = pending
            pending = null
            if (candidate != null) CoroutineScope(Dispatchers.IO).launch { candidate.close() }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        session?.vitureSdkPickerOpen = false
        if (uri != null && !busy) {
            busy = true
            error = null
            scope.launch {
                var candidate: VitureSdkImport.Prepared? = null
                try {
                    runInterruptible(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            candidate = VitureSdkImport.prepare(context.applicationContext, input)
                        } ?: throw IllegalStateException(context.getString(R.string.viture_sdk_unreadable))
                    }
                    pending = candidate
                    candidate = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.localizedMessage ?: fallbackError
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { candidate?.close() }
                    busy = false
                }
            }
        }
    }
    val removed = glasses.vitureSdkRestartRequired
    if (visible && (glasses.vitureDetected || glasses.vitureSdkSaved || removed)) {
        SettingsGroup(stringResource(R.string.viture_sdk_title), key = "vr-viture-sdk") {
            if (removed) {
                SettingsRow(stringResource(R.string.viture_sdk_title), stringResource(R.string.gpu_ubwc_restart)) {}
                return@SettingsGroup
            }
            if (glasses.vitureSdkSaved && !busy && pending == null) {
                val loaded = glasses.vitureSdkAvailable
                SettingsRow(stringResource(if (loaded) R.string.viture_sdk_ready else R.string.viture_sdk_title),
                    if (loaded) stringResource(R.string.viture_sdk_ready_hint) else null) {
                    SecondaryButton(stringResource(R.string.common_delete), modifier = Modifier.testTag("viture-sdk-remove")) {
                        val grant = AgentAccess.requireCommandsForUiAction()
                        busy = true
                        scope.launch {
                            try {
                                Glasses.removeVitureSdk(grant)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                errorTitle = R.string.viture_sdk_title
                                error = context.getString(R.string.gfiles_remove_failed, context.getString(R.string.viture_sdk_title))
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
                if (loaded) return@SettingsGroup
            }
            VitureSdkImportRow(glasses.vitureDetected, glasses.vitureSdkAvailable, busy, installing, glasses.vitureSdkSessionOnly, onGetSdk = {
                error = null
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.viture.com/developer"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    errorTitle = R.string.viture_sdk_download_failed
                    error = context.getString(R.string.viture_sdk_download_fallback)
                }
            }) {
                AgentAccess.requireCommandsForUiAction()
                error = null
                errorTitle = R.string.viture_sdk_import_failed
                session?.vitureSdkPickerOpen = true
                runCatching { picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
                    .onFailure {
                        session?.vitureSdkPickerOpen = false
                        error = it.localizedMessage ?: fallbackError
                    }
            }
        }
    }
    pending?.let { candidate ->
        VitureSdkConfirmation(candidate.version, Formatter.formatShortFileSize(context, candidate.libraryBytes),
            onDismiss = ::discard,
            onConfirm = {
                if (pending === candidate && !busy) {
                    pending = null
                    busy = true
                    installing = true
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            Glasses.installVitureSdk(candidate)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.localizedMessage ?: fallbackError
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { candidate.close() }
                            busy = false
                            installing = false
                        }
                    }
                }
            })
    }
    error?.let { message ->
        GlideAlertDialog(
            onDismissRequest = { error = null },
            title = { Text(stringResource(errorTitle)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { error = null }, modifier = Modifier.focusGlide(CircleShape)) {
                    Text(stringResource(R.string.common_ok))
                }
            },
        )
    }
}

@Composable
internal fun VitureSdkImportRow(detected: Boolean, available: Boolean, busy: Boolean, installing: Boolean = false,
    sessionOnly: Boolean = false, onGetSdk: () -> Unit, onImport: () -> Unit) {
    if (!detected) return
    when {
        busy -> SettingsRow(stringResource(R.string.viture_sdk_title),
            stringResource(if (installing) R.string.viture_sdk_installing else R.string.viture_sdk_checking)) {
            LinearProgressIndicator(Modifier.testTag("viture-sdk-progress"))
        }
        available -> SettingsRow(stringResource(R.string.viture_sdk_ready),
            stringResource(if (sessionOnly) R.string.viture_sdk_session_only else R.string.viture_sdk_ready_hint)) {}
        else -> SettingsRow(stringResource(R.string.viture_sdk_title), stringResource(R.string.viture_sdk_import_hint), stacked = true) {
            Actions {
                SecondaryButton(stringResource(R.string.viture_sdk_get), modifier = Modifier.testTag("viture-sdk-get"), onClick = onGetSdk)
                SecondaryButton(stringResource(R.string.viture_sdk_import), modifier = Modifier.testTag("viture-sdk-import"), onClick = onImport)
            }
        }
    }
}

@Composable
internal fun VitureSdkConfirmation(version: String, size: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    GlideAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.viture_sdk_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.viture_sdk_confirm_details, version, size))
                Text(stringResource(R.string.viture_sdk_confirm_trust))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                AgentAccess.requireWearerApproval()
                onConfirm()
            }, modifier = Modifier.focusGlide(CircleShape).testTag("viture-sdk-confirm")) {
                Text(stringResource(R.string.viture_sdk_install))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.focusGlide(CircleShape)) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}
