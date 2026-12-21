package com.droiddeck.launcher.session

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Programs started in this session that cannot use the chosen phone folders: the hook is not in them
 * (static programs, 32-bit ARM ones), so they see the folders' names but cannot open or save files there.
 * SessionActivity tells the user about each, once.
 */
object PhoneFolderLimits {
    private val waiting = MutableStateFlow<List<String>>(emptyList())
    private val told = HashSet<String>()

    val programs: StateFlow<List<String>> = waiting

    fun started(context: Context, program: String) = synchronized(told) {
        if (SessionPrefs.storageAccess(context) != SessionPrefs.STORAGE_FOLDERS || !told.add(program)) return
        waiting.value = waiting.value + program
    }

    fun shown(program: String) = synchronized(told) { waiting.value = waiting.value - program }

    /** A new session: its programs are told about again. */
    fun reset() = synchronized(told) {
        told.clear()
        waiting.value = emptyList()
    }
}
