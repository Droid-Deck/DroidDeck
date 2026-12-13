package com.droiddeck.launcher.gameport.core.settings

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/settings/ControllerProfilesStore.kt

import android.content.Context
import com.droiddeck.launcher.gameport.core.model.SavedControllerProfile
import com.droiddeck.launcher.gameport.core.model.SavedControllerProfiles
import com.droiddeck.launcher.gameport.di.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/** The controller profiles the player saved for each game: named copies of the mapping, to go back to one after trying another. */
@Singleton
class ControllerProfilesStore @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences("gameport_controller_profiles", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(readAll())

    fun observe(appId: Int): Flow<List<SavedControllerProfile>> = state.map { it[appId].orEmpty() }

    fun get(appId: Int): List<SavedControllerProfile> = state.value[appId].orEmpty()

    /** Saves [profile] for the game; a profile of the same name is replaced. */
    fun save(appId: Int, profile: SavedControllerProfile) = update(appId) { SavedControllerProfiles.with(it, profile) }

    fun delete(appId: Int, name: String) = update(appId) { SavedControllerProfiles.without(it, name) }

    private fun update(appId: Int, change: (List<SavedControllerProfile>) -> List<SavedControllerProfile>) {
        val updated = change(get(appId))
        prefs.edit().putString(appId.toString(), SavedControllerProfiles.encode(updated)).apply()
        state.value = state.value + (appId to updated)
    }

    private fun readAll(): Map<Int, List<SavedControllerProfile>> = prefs.all.mapNotNull { (key, value) ->
        key.toIntOrNull()?.let { it to SavedControllerProfiles.decode(value.toString()) }
    }.toMap()
}
