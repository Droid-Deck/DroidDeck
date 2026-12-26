package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.core.GameEnvironment

object GameProfileManager {
    @Synchronized
    fun reset(context: Context, scope: String, hintKey: String = scope) {
        require(scope.isNotEmpty() && GameEnvironment.validScope(scope))
        val failures = mutableListOf<Pair<String, Throwable>>()
        fun clear(name: String, action: () -> Unit) {
            runCatching(action).onFailure { failures += name to it }
        }

        clear("environment") {
            GameEnvironmentStore.save(
                context,
                GameEnvironmentStore.read(context).withEntries(scope, emptyMap()),
            )
        }
        clear("Proton") { ProtonDefault.requestGame(context, scope, null) }
        clear("component packages") { ComponentsManager.clearGameComponents(context, scope) }
        clear("texture filtering") { SessionPrefs.clearGameTextureFiltering(context, scope) }
        clear("Windows components") { WinComponents.setPicks(context, scope, emptyList()) }
        clear("bottom screen") { SessionPrefs.clearGameBottomScreen(context, scope) }
        clear("companion package") {
            scope.toLongOrNull()?.takeIf { com.droiddeck.launcher.companion.CompanionStore.needsCleanup(context, it) }
                ?.let { com.droiddeck.launcher.companion.CompanionStore.setEnabled(context, it, null) }
        }
        clear("performance mode") { com.droiddeck.launcher.core.RedmagicPerformance.setForGame(context, scope, null) }
        clear("game hints") { SessionHealthRecorder.reset(context, hintKey) }
        clear("controls") {
            val keys = listOf(scope, "game:$scope")
            if (InputLibraries.read(context).games.keys.any { it in keys }) {
                InputLibraries.update(context) { library ->
                    keys.fold(library) { current, key -> current.resetGame(key) }
                }
            }
        }
        clear("guides") {
            SteamGuides.clear(context, scope)
            GuideLibrary.clear(context, scope)
        }

        if (failures.isNotEmpty()) {
            val names = failures.joinToString { it.first }
            throw IllegalStateException("Could not clear: $names", failures.first().second)
        }
    }
}
