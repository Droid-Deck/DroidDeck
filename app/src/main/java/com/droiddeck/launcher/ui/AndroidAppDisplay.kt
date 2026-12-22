package com.droiddeck.launcher.ui

import android.content.Context
import android.view.Display
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.input.SecondScreenDisplay

@Composable
internal fun AndroidAppDisplayRow(host: MenuHost) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(AppUiPrefs.androidAppDisplay(context)) }
    ChoiceRow(
        host, "android-app-display", stringResource(R.string.setup_android_app_display),
        stringResource(R.string.setup_android_app_display_hint),
        AppUiPrefs.androidAppDisplayOptions.map { (value, label) -> value to stringResource(label) }, selected,
        onPick = { value ->
            AppUiPrefs.setAndroidAppDisplay(context, value)
            selected = value
        },
    )
}

internal fun launchAndroidAppOnDisplay(
    context: Context,
    secondaryDisplay: SecondScreenDisplay?,
    onLaunch: (Int?) -> Unit,
    onAsk: () -> Unit,
) {
    when (AppUiPrefs.androidAppDisplay(context)) {
        AppUiPrefs.ANDROID_APP_DISPLAY_PRIMARY -> onLaunch(Display.DEFAULT_DISPLAY)
        AppUiPrefs.ANDROID_APP_DISPLAY_SECONDARY -> onLaunch(secondaryDisplay?.id ?: Display.DEFAULT_DISPLAY)
        else -> if (secondaryDisplay == null) onLaunch(null) else onAsk()
    }
}
