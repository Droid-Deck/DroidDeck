package com.droiddeck.launcher.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.core.GameUpscaler
import com.droiddeck.launcher.session.GameEnvironmentStore
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.UpscaleComponent
import com.droiddeck.launcher.session.UpscaleNpuCache
import com.droiddeck.launcher.session.UpscaleRunner

/** The engine a game gets when its upscaler is switched on: FSR 4 Lite on the NPU where an NPU engine can run (DroidDeck-Bionic). */
internal fun defaultUpscaleEngine(npuDefault: Boolean): GameUpscaler.Engine =
    if (npuDefault) GameUpscaler.Engine.FSR4_LITE_NPU else GameUpscaler.DEFAULT_ENGINE

/** NPU engines can be the default: the chip has an NPU (on, or switched off for now) and DroidDeck-Bionic is offered. */
internal fun npuDefaultHere(context: Context, npuHere: Boolean, npuOff: Boolean): Boolean =
    (npuHere || npuOff) && com.droiddeck.launcher.runtime.NativeGuest.enabled(context)

/**
 * Saves [choice] for [scope] through [save] (null switches the upscaler off) and fetches the files it needs. Picking an
 * NPU engine where the last choice was not one also moves the game to DroidDeck-Bionic ([moveToBionicForNpu]).
 */
internal fun saveUpscaleChoice(
    appContext: Context, scope: String, previous: GameUpscaler.Choice?, choice: GameUpscaler.Choice?,
    npuHere: Boolean, npuOff: Boolean, save: ((Context) -> GameEnvironment.Config?) -> Unit,
) {
    val toNpu = choice != null && choice.engine.npu && (npuHere || npuOff) && previous?.engine?.npu != true
    // The move re-reads the saved choice: it starts after the save, from what was committed (a failed guest copy
    // after the private commit still keeps the NPU choice).
    save { ctx ->
        try {
            GameEnvironmentStore.setGameUpscaler(ctx, scope, choice)
        } finally {
            if (toNpu && UpscaleRunner.wantsNpu(ctx, scope)) moveToBionicForNpu(appContext, scope)
        }
    }
    if (choice != null) UpscaleComponent.ensure(appContext, UpscaleComponent.groups(choice.engine, npuHere)) { ok ->
        if (ok) UpscaleNpuCache.afterFiles(appContext, prep = choice.engine.npu && npuHere)
    }
}

/** What the NPU scaling filter waits for: the download of its files, or why that failed. */
@Composable
internal fun scalingFilterHint(mode: Int): String? {
    if (mode != SessionPrefs.UPSCALER_NPU) return null
    val files by UpscaleComponent.filterState.collectAsState()
    return when (val f = files) {
        is UpscaleComponent.State.Downloading ->
            stringResource(R.string.game_upscaler_files_downloading, (f.progress * 100).toInt())
        is UpscaleComponent.State.Failed -> stringResource(R.string.game_upscaler_files_failed, f.message)
        else -> null
    }
}
