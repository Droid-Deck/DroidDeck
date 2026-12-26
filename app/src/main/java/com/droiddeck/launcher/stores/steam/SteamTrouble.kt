package com.droiddeck.launcher.stores.steam

/** Which engine errors a lost or unsteady connection produces, so they are waited out and not shown as they are. */
internal object SteamTrouble {
    private val PASSING = listOf(
        "appinfo unavailable",
        "no license list",
        "package info request failed",
        "app info request failed",
        "access token request failed",
        "CDN server request failed",
        "depot key unavailable",
        "manifest request code unavailable",
        "manifest fetch failed",
    )
    private val DOWNLOAD = Regex("item \\d+ failed after \\d+ attempts")
    private val LOGON = Regex("logon_failed: (connect|CM did not answer|connection dropped|no logon response|eresult=(3|20|48)\\b).*")

    /** Every download server refused; it is only a connection's fault where Steam did not answer for access. */
    private const val REFUSED = "refused these files (HTTP 403)"
    private const val UNANSWERED = "Steam did not answer"

    fun isPassing(error: String): Boolean = if (REFUSED in error) UNANSWERED in error else
        error == "not_signed_in" || LOGON.matches(error) || DOWNLOAD.containsMatchIn(error) || PASSING.any { it in error }

    /** Delays before the retries of an attempt that failed with a network present. */
    val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L)
}
