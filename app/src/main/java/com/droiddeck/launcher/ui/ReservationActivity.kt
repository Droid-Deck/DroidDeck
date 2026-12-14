package com.droiddeck.launcher.ui

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.droiddeck.launcher.R
import com.droiddeck.launcher.ui.DeviceReservation.Action
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReservationActivity : ComponentActivity() {
    private var state by mutableStateOf<DeviceReservation?>(null)
    private var failed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (packageName != DeviceReservation.STANDARD) return finish()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val previous = state
                    val latest = withContext(Dispatchers.IO) { runCatching { DeviceReservation.read(this@ReservationActivity) } }
                    if (state === previous) {
                        state = latest.getOrNull()
                        failed = latest.isFailure
                    }
                    delay(1000)
                }
            }
        }
        setContent {
            DroidDeckTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) { Title(stringResource(R.string.reservations_title)) }
                            TextButton(onClick = { finish() }) { Text(stringResource(android.R.string.ok)) }
                        }
                        if (failed) Text(stringResource(R.string.reservations_error))
                        state?.let { Panel(it) }
                    }
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            if (event.action == KeyEvent.ACTION_UP) finish()
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BUTTON_A) {
            return super.dispatchKeyEvent(KeyEvent(event.downTime, event.eventTime, event.action,
                KeyEvent.KEYCODE_DPAD_CENTER, event.repeatCount))
        }
        return super.dispatchKeyEvent(event)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Panel(s: DeviceReservation) {
        fun change(action: Action, minutes: Int = 0) {
            runCatching {
                s.save(this, action, minutes)
                state = DeviceReservation.read(this)
            }.onFailure { Toast.makeText(this, R.string.reservations_error, Toast.LENGTH_LONG).show() }
        }
        val title = when {
            s.pending -> R.string.reservations_pending
            s.agent != null -> R.string.reservations_busy
            s.personal || s.lease != null -> R.string.reservations_mine
            s.blocked -> R.string.reservations_blocked
            else -> R.string.reservations_available
        }
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    if (s.deadline > s.now) Text(BuildWatermark.countdown(s.deadline - s.now),
                        style = MaterialTheme.typography.titleLarge)
                    else if (s.personal) Text(stringResource(R.string.reservations_forever))
                }
                s.agent?.let {
                    Text(it.optString("owner"), style = MaterialTheme.typography.titleMedium)
                    if (it.has("beat")) Text(stringResource(R.string.reservations_activity,
                        (s.now - it.optLong("beat")).coerceAtLeast(0), s.waiting))
                    Text(stringResource(if (s.pending) R.string.reservations_wait_hint else R.string.reservations_take_hint))
                }
                if (s.agent == null && s.waiting > 0) Text(stringResource(R.string.reservations_queue, s.waiting))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    when {
                        s.agent != null -> {
                            if (s.claim.isNotEmpty()) Button(onClick = { change(if (s.pending) Action.CANCEL else Action.REQUEST) }) {
                                Text(stringResource(if (s.pending) R.string.reservations_cancel else R.string.reservations_request))
                            }
                            OutlinedButton(onClick = { change(Action.RESERVE) }) { Text(stringResource(R.string.reservations_take)) }
                        }
                        s.personal || s.lease != null -> {
                            if (s.deadline > s.now) {
                                Button(onClick = { change(Action.EXTEND) }) { Text(stringResource(R.string.reservations_extend)) }
                                OutlinedButton(onClick = { change(Action.RESERVE) }) { Text(stringResource(R.string.reservations_keep)) }
                            }
                            OutlinedButton(onClick = { change(Action.RELEASE) }) { Text(stringResource(R.string.reservations_release)) }
                        }
                        !s.blocked -> {
                            for (duration in listOf(15, 30, 60, 120)) {
                                Button(onClick = { change(Action.RESERVE, duration) }) {
                                    Text(stringResource(R.string.reservations_minutes, duration))
                                }
                            }
                            OutlinedButton(onClick = { change(Action.RESERVE) }) { Text(stringResource(R.string.reservations_forever)) }
                        }
                    }
                }
            }
        }
        Option(R.string.reservations_allow, !s.blocked) { change(Action.ALLOW) }
        Option(R.string.reservations_indicator, s.indicator) { change(Action.INDICATOR) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { change(Action.HIDE) }) {
                Text(stringResource(if (s.hidden > s.now) R.string.reservations_show else R.string.reservations_hide))
            }
            val notifications = getSystemService(NotificationManager::class.java)
            if (!notifications.areNotificationsEnabled() ||
                notifications.getNotificationChannel(ReservationRefresh.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
                TextButton(onClick = {
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                }) { Text(stringResource(R.string.reservations_notifications)) }
            }
        }
    }

    @Composable
    private fun Option(label: Int, enabled: Boolean, toggle: () -> Unit) {
        Row(Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch) { toggle() },
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f))
            Switch(enabled, onCheckedChange = null)
        }
    }
}
