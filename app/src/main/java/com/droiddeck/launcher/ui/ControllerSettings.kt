package com.droiddeck.launcher.ui

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.droiddeck.launcher.input.ControllerPrefs
import com.droiddeck.launcher.session.SessionPrefs

class ControllerActions(val onMapping: () -> Unit)

@Composable
internal fun rememberControllerSettings(): ControllerPrefs.Settings {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(ControllerPrefs.read(context)) }
    DisposableEffect(context) {
        val prefs = ControllerPrefs.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> settings = ControllerPrefs.read(context) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return settings
}

@Composable
internal fun rememberDrawerCornerTap(): Boolean {
    val context = LocalContext.current
    val prefs = remember(context) { SessionPrefs.sessionPrefs(context) }
    var enabled by remember(prefs) { mutableStateOf(SessionPrefs.drawerCornerTap(context)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == SessionPrefs.DRAWER_CORNER_TAP) enabled = SessionPrefs.drawerCornerTap(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        enabled = SessionPrefs.drawerCornerTap(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}
