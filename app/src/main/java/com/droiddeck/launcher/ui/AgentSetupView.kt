package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.PairingGuideActivity
import com.droiddeck.launcher.R
import com.droiddeck.launcher.agent.AgentHarness
import com.droiddeck.launcher.agent.AgentHost
import com.droiddeck.launcher.agent.AgentSetup
import com.droiddeck.launcher.agent.AgentStorage
import android.text.format.Formatter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import com.droiddeck.launcher.agent.AgentSetup.Status
import com.droiddeck.launcher.agent.AgentSetup.Step
import com.droiddeck.launcher.core.WirelessAdbPairingService
import com.droiddeck.launcher.session.QuestExperimental

@Composable
internal fun AgentSetupView(modifier: Modifier, firstControl: Modifier = Modifier, onDone: () -> Unit = {}) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    var signOutTarget by remember { mutableStateOf<AgentHarness?>(null) }
    LaunchedEffect(AgentHost.harness) {
        AgentSetup.check(context)
        AgentStorage.measure(context)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        var left = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) left = true
            if (event == Lifecycle.Event.ON_RESUME && left) {
                left = false
                AgentSetup.check(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(stringResource(R.string.agent_setup_title), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
        if (!AgentSetup.runtimeInstalled) {
            Note(stringResource(R.string.agent_setup_runtime))
            return@Column
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (harness in AgentHarness.all) {
                val chosen = harness == AgentHost.harness
                if (chosen) PrimaryButton(harness.name, compact = true, modifier = firstControl) {} else SecondaryButton(harness.name, enabled = !AgentSetup.busy, compact = true) { AgentHost.choose(context, harness) }
            }
        }
        val steps = Step.entries
        val done = steps.count { AgentSetup.status[it] == Status.DONE }
        val busy = steps.any { AgentSetup.status[it] == Status.WORKING }
        var details by rememberSaveable { mutableStateOf(false) }
        val summary = if (AgentSetup.ready) buildList {
            add(stringResource(R.string.agent_summary_signed_in, AgentHost.harness.name))
            if (AgentSetup.status[Step.GITHUB] == Status.DONE) add(stringResource(R.string.agent_step_github))
            if (AgentSetup.status[Step.BUILD_TOOLS] == Status.DONE) add(stringResource(R.string.agent_summary_lab))
            if (AgentSetup.status[Step.PREPARE] == Status.DONE) add(stringResource(R.string.agent_summary_fast))
        }.joinToString(" · ") else steps.firstOrNull { it.required && AgentSetup.status[it] != Status.DONE }?.let { labels(it, AgentHost.harness.name).first }.orEmpty()
        ReadinessCard(
            done, steps.size, summary, details || !AgentSetup.ready || busy, { details = !details },
            title = stringResource(if (AgentSetup.ready) R.string.agent_summary_ready else R.string.agent_summary_not_ready),
            ready = AgentSetup.ready,
        ) {
            steps.forEachIndexed { index, step ->
                val status = AgentSetup.status[step] ?: Status.UNKNOWN
                val harness = AgentHost.harness
                // A harness that signs in with pasted keys: this row picks the provider and takes its key.
                val keyed = step == Step.SIGN_IN && harness.providers.isNotEmpty()
                var keyOpen by rememberSaveable(harness.id) { mutableStateOf(false) }
                val (title, hint) = labels(step, harness.name, keyed)
                val lab = AgentHost.lab?.takeIf { it.prepare && it.running }
                val questConnection = step == Step.CONNECTION && status != Status.DONE && QuestExperimental.isSupported()
                val detail = when {
                    step == Step.PREPARE && lab != null ->
                        stringResource(R.string.agent_prepare_progress, lab.permille / 10, clock(lab.etaSeconds.toLong().coerceAtLeast(0)))
                    keyed && status == Status.DONE && AgentSetup.detail[step] == null ->
                        harness.providers.filter { it.id in AgentSetup.keys }.joinToString(" · ") { it.name }.ifEmpty { stringResource(R.string.agent_step_free_models) }
                    // The Quest hint holds the one-time commands, so it stays under the status until the step passes.
                    questConnection -> AgentSetup.detail[step]?.let { "$it\n$hint" } ?: hint
                    // The Quest hint is setup instructions; once connected, the row says what it is for.
                    step == Step.CONNECTION && QuestExperimental.isSupported() -> AgentSetup.detail[step] ?: stringResource(R.string.agent_step_connection_hint)
                    else -> AgentSetup.detail[step] ?: hint
                }
                // Shown while the sign-in is pending, so it is still there after a trip to the browser for the key.
                val pending = (status == Status.TODO || status == Status.FAILED) && AgentSetup.status[Step.INSTALL] == Status.DONE
                val showKey = keyed && (keyOpen || pending) && status != Status.WORKING
                CheckRow(
                    when (status) {
                        Status.DONE -> CheckState.OK
                        Status.WORKING, Status.UNKNOWN -> CheckState.BUSY
                        Status.TODO, Status.FAILED -> CheckState.WARN
                    },
                    title, detail, divider = index < steps.lastIndex && !showKey,
                    detailLines = if (questConnection) Int.MAX_VALUE else 2,
                ) {
                    val blocked = (step in setOf(Step.SIGN_IN, Step.GITHUB, Step.BUILD_TOOLS) && AgentSetup.status[Step.INSTALL] != Status.DONE) ||
                        (step == Step.PREPARE && AgentSetup.status[Step.BUILD_TOOLS] != Status.DONE)
                    if (keyed) {
                        if (pending && harness.free) SecondaryButton(stringResource(R.string.agent_action_free), compact = true) { AgentSetup.useFree(context) }
                        else if (status == Status.DONE) {
                            val keyAction = when {
                                keyOpen -> R.string.common_hide
                                AgentSetup.keys.isNotEmpty() -> R.string.agent_action_manage_keys
                                else -> R.string.agent_action_add_key
                            }
                            SecondaryButton(stringResource(keyAction), compact = true) { keyOpen = !keyOpen }
                        }
                    } else if (step == Step.SIGN_IN && status == Status.DONE && harness.signOut != null) {
                        SecondaryButton(stringResource(R.string.agent_action_sign_out), enabled = AgentSetup.canSignOut(harness), compact = true) {
                            signOutTarget = harness
                        }
                    } else if ((status == Status.TODO || status == Status.FAILED) && !blocked) {
                        val label = stringResource(if (status == Status.FAILED) R.string.agent_setup_retry else action(step))
                        val run = { if (step == Step.CONNECTION) pair(context) else AgentSetup.run(context, step) }
                        // With root or the handheld's firmware service, the user picks root or Wireless debugging pairing.
                        if (step == Step.CONNECTION && AgentSetup.privileged == true && !QuestExperimental.isSupported()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                PrimaryButton(stringResource(R.string.agent_action_root), compact = true) { AgentSetup.connectWithPrivilege(context) }
                                SecondaryButton(stringResource(R.string.agent_action_pair), compact = true, onClick = run)
                            }
                        } else if (step.required) PrimaryButton(label, compact = true, onClick = run) else SecondaryButton(label, compact = true, onClick = run)
                    }
                }
                if (showKey) {
                    KeyPanel(harness) { keyOpen = false }
                    if (index < steps.lastIndex) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.agent_drawer_inline), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
                Text(stringResource(R.string.agent_drawer_inline_hint), fontSize = 12.5.sp, color = pal.onSurfaceVariant)
            }
            ToggleSwitch(AgentDrawerLayout.inline, label = stringResource(R.string.agent_drawer_inline), modifier = Modifier.testTag("setting-agent-drawer-inline")) {
                AgentDrawerLayout.set(context, it)
            }
        }
        if (AgentSetup.ready || AgentSetup.completed(context)) PrimaryButton(stringResource(R.string.agent_setup_done), main = true, onClick = onDone)
        StorageCard()
    }
    signOutTarget?.let { harness ->
        ConfirmDialog(
            title = stringResource(R.string.agent_sign_out_title, harness.name),
            text = stringResource(R.string.agent_sign_out_message),
            confirm = stringResource(R.string.agent_action_sign_out),
            onConfirm = {
                signOutTarget = null
                AgentSetup.signOut(context, harness)
            },
            onDismiss = { signOutTarget = null },
        )
    }
}

/** Picks one of [harness]'s providers and saves its key, or a custom server's address. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeyPanel(harness: AgentHarness, onSaved: () -> Unit) {
    val context = LocalContext.current
    val provider = harness.providers.firstOrNull { it.id == AgentSetup.provider } ?: harness.providers.first()
    var key by remember(harness.id, provider.id) { mutableStateOf("") }
    val saved = provider.id in AgentSetup.keys
    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 14.dp, bottom = 12.dp),
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in harness.providers) {
                val name = if (option.id in AgentSetup.keys) "${option.name} ✓" else option.name
                if (option == provider) PrimaryButton(name, compact = true) {} else SecondaryButton(name, compact = true) { AgentSetup.provider = option.id }
            }
        }
        if (provider.custom) ToolsField(AgentSetup.server, { AgentSetup.server = it.trim() }, stringResource(R.string.agent_key_server_hint), "agent-key-server")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.weight(1f)) {
                ToolsField(
                    key, { key = it.trim() },
                    if (provider.custom) stringResource(R.string.agent_key_optional_hint) else stringResource(R.string.agent_key_hint, provider.name),
                    "agent-key",
                )
            }
            provider.keyPage?.let { page -> SecondaryButton(stringResource(R.string.agent_key_get), compact = true) { AgentSetup.openKeyPage(context, page) } }
            if (saved) SecondaryButton(stringResource(R.string.agent_storage_remove), compact = true) { AgentSetup.removeKey(context, provider) }
            PrimaryButton(
                stringResource(R.string.agent_key_save), compact = true,
                enabled = if (provider.custom) AgentSetup.server.isNotBlank() else key.isNotBlank(),
            ) {
                AgentSetup.saveKey(context, provider, key, AgentSetup.server.takeIf { provider.custom })
                key = ""
                onSaved()
            }
        }
    }
}

@Composable
private fun StorageCard() {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val pal = LocalPalette.current
    val items = AgentStorage.Item.entries.filter { (AgentStorage.sizes[it] ?: 0L) > 0L }
    if (items.isEmpty()) return
    val total = items.sumOf { AgentStorage.sizes[it] ?: 0L }
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(Shape14).background(colors.surface).border(1.dp, pal.line, Shape14)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 10.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.agent_storage_title), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
                Text(Formatter.formatShortFileSize(context, total), fontSize = 13.sp, color = pal.onSurfaceVariant)
            }
            SecondaryButton(stringResource(if (open) R.string.common_hide else R.string.setup_details), compact = true) { open = !open }
        }
        if (open) items.forEachIndexed { index, item ->
            if (index == 0) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
            var armed by remember(item) { mutableStateOf(false) }
            val busy = AgentStorage.removing[item] == true
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(agentStorageTitle(item)), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onBackground)
                    Text(
                        if (armed) stringResource(agentStorageWarning(item)) else Formatter.formatShortFileSize(context, AgentStorage.sizes[item] ?: 0L),
                        fontSize = 13.sp, color = if (armed) AttentionAmber else pal.onSurfaceVariant,
                    )
                }
                SecondaryButton(
                    stringResource(if (armed) R.string.agent_storage_confirm else R.string.agent_storage_remove),
                    enabled = !busy && AgentHost.state != AgentHost.State.WORKING, compact = true,
                ) {
                    if (armed) {
                        armed = false
                        AgentStorage.remove(context, item)
                    } else armed = true
                }
            }
            if (index < items.lastIndex) Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
        }
    }
}

internal fun agentStorageTitle(item: AgentStorage.Item) = when (item) {
    AgentStorage.Item.CLAUDE_CODE -> R.string.agent_storage_claude
    AgentStorage.Item.CODEX -> R.string.agent_storage_codex
    AgentStorage.Item.OPENCODE -> R.string.agent_storage_opencode
    AgentStorage.Item.BUILD_TOOLS -> R.string.agent_step_build
    AgentStorage.Item.SOURCE -> R.string.agent_storage_source
    AgentStorage.Item.CACHES -> R.string.agent_storage_caches
}

internal fun agentStorageWarning(item: AgentStorage.Item) = when (item) {
    AgentStorage.Item.SOURCE -> R.string.agent_storage_source_warning
    AgentStorage.Item.CACHES -> R.string.agent_storage_caches_warning
    else -> R.string.agent_storage_reinstall_warning
}

@Composable
private fun labels(step: Step, harness: String, keyed: Boolean = false): Pair<String, String> = when (step) {
    Step.CONNECTION -> stringResource(R.string.agent_step_connection) to when {
        QuestExperimental.isSupported() -> stringResource(R.string.agent_step_connection_quest_hint, LocalContext.current.packageName)
        AgentSetup.privileged == true -> stringResource(R.string.agent_step_connection_root_hint)
        else -> stringResource(R.string.agent_step_connection_hint)
    }
    Step.INSTALL -> stringResource(R.string.agent_step_install, harness) to stringResource(R.string.agent_step_install_hint)
    Step.SIGN_IN -> stringResource(R.string.agent_step_sign_in, harness) to stringResource(if (keyed) R.string.agent_step_sign_in_key_hint else R.string.agent_step_sign_in_hint)
    Step.GITHUB -> stringResource(R.string.agent_step_github) to stringResource(R.string.agent_step_github_hint)
    Step.BUILD_TOOLS -> stringResource(R.string.agent_step_build) to stringResource(R.string.agent_step_build_hint)
    Step.PREPARE -> stringResource(R.string.agent_step_prepare) to stringResource(R.string.agent_step_prepare_hint)
}

private fun action(step: Step): Int = when (step) {
    Step.CONNECTION -> if (QuestExperimental.isSupported()) R.string.agent_action_allow else R.string.agent_action_pair
    Step.INSTALL -> R.string.agent_action_install
    Step.SIGN_IN, Step.GITHUB -> R.string.agent_action_sign_in
    Step.BUILD_TOOLS -> R.string.agent_action_install
    Step.PREPARE -> R.string.agent_action_prepare
}

/** The pairing DroidDeck already uses for the phantom process fix; the agent reuses its key. */
private fun pair(context: android.content.Context) {
    if (QuestExperimental.isSupported()) return AgentSetup.trustOnDevice(context)
    if (!WirelessAdbPairingService.notificationsEnabled(context)) {
        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        return
    }
    WirelessAdbPairingService.start(context)
    PairingGuideActivity.start(context, null, false)
}
