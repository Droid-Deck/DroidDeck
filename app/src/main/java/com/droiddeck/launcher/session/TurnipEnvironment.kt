package com.droiddeck.launcher.session

internal object TurnipEnvironment {
    const val GAME_TU_DEBUG = "DROIDDECK_GAME_TU_DEBUG"

    fun gameEnvironment(
        tuOverride: String?,
        extra: List<String>,
    ): List<String> = if (extra.none { it.startsWith("TU_DEBUG=") }) {
        tuOverride?.let { listOf("$GAME_TU_DEBUG=$it") }.orEmpty()
    } else {
        emptyList()
    }
}
