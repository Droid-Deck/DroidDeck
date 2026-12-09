package com.droiddeck.launcher.ui

import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.session.SessionPrefs

internal enum class LauncherTabLayout(val id: String, val label: Int) {
    AUTO("auto", R.string.setup_launcher_tab_auto),
    PORTRAIT("portrait", R.string.setup_launcher_tab_portrait),
    LANDSCAPE("landscape", R.string.setup_launcher_tab_landscape),
    DROPDOWN("dropdown", R.string.setup_launcher_tab_dropdown),
    TABS("tabs", R.string.setup_launcher_tab_row);

    fun usesDropdown(count: Int, orientation: Int, automatic: Boolean): Boolean =
        count > 1 && when (this) {
            AUTO -> automatic
            PORTRAIT -> orientation == Configuration.ORIENTATION_PORTRAIT
            LANDSCAPE -> orientation == Configuration.ORIENTATION_LANDSCAPE
            DROPDOWN -> true
            TABS -> false
        }

    fun usesLiftSheetDropdown(width: Dp, count: Int, orientation: Int): Boolean =
        usesDropdown(count, orientation, automatic =
            orientation != Configuration.ORIENTATION_LANDSCAPE && tabsAsMenu(width, count))

    companion object {
        const val PREF_KEY = "launcherTabLayout"
        fun fromId(id: String?): LauncherTabLayout = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

@Composable
internal fun rememberLauncherTabLayout(): LauncherTabLayout {
    val context = LocalContext.current
    val prefs = remember(context) { SessionPrefs.sessionPrefs(context) }
    fun read() = LauncherTabLayout.fromId(prefs.getString(LauncherTabLayout.PREF_KEY, null))
    var layout by remember(prefs) { mutableStateOf(read()) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == LauncherTabLayout.PREF_KEY) layout = read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        layout = read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return layout
}

@Composable
internal fun LauncherTabLayoutRow(layout: LauncherTabLayout, host: MenuHost) {
    val prefs = SessionPrefs.sessionPrefs(LocalContext.current)
    val key = LauncherTabLayout.PREF_KEY
    val title = stringResource(R.string.setup_launcher_tab_layout)
    SettingsRow(title, stringResource(R.string.setup_launcher_tab_layout_hint)) {
        Box {
            ValueChip(stringResource(layout.label), host.open == key) { host.open = if (host.open == key) null else key }
            AnchoredMenu(host.open == key, onDismiss = { if (host.open == key) host.open = null }, title = title) { firstFocus ->
                LauncherTabLayout.entries.forEach { choice ->
                    MenuItem(stringResource(choice.label), checked = layout == choice,
                        focusRequester = if (layout == choice) firstFocus else null) {
                        prefs.edit().putString(key, choice.id).apply()
                        host.open = null
                    }
                }
            }
        }
    }
}
