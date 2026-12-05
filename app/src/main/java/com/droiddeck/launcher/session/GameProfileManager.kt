package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.GameEnvironment

object GameProfileManager {
    @Synchronized
    fun reset(context: Context, scope: String) {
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
        clear("controls") {
            if (com.droiddeck.launcher.input.InputLibraries.read(context).games.containsKey(scope))
                com.droiddeck.launcher.input.InputLibraries.update(context) { it.resetGame(scope) }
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
