package com.droiddeck.launcher.session

internal object TurnipEnvironment {
    const val GAME_TU_DEBUG = "DROIDDECK_GAME_TU_DEBUG"

    fun gameEnvironment(
        tuOverride: String?,
        tuDriver: Boolean,
        extra: List<String>,
    ): List<String> = if (extra.none { it.startsWith("TU_DEBUG=") }) {
        listOf("$GAME_TU_DEBUG=${tuOverride ?: if (tuDriver) "sysmem" else ""}")
    } else {
        emptyList()
    }
}
