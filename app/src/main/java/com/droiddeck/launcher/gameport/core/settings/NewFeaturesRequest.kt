package com.droiddeck.launcher.gameport.core.settings

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/settings/NewFeaturesRequest.kt

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The two pages of the window that shows, with a picture and a few coloured lines, what the Performance and the controller pages bring. */
enum class FeaturePage { PERFORMANCE, CONTROLLERS }

/** The page of that window asked for from elsewhere (Settings > Help, or a debug build): the window of the app shows it, and clears the request when it is closed. */
@Singleton
class NewFeaturesRequest @Inject constructor() {
    private val _page = MutableStateFlow<FeaturePage?>(null)
    val page: StateFlow<FeaturePage?> = _page.asStateFlow()

    fun show(page: FeaturePage?) {
        _page.value = page
    }
}
