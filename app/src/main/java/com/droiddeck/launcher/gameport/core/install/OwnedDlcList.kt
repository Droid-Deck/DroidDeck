package com.droiddeck.launcher.gameport.core.install

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/install/OwnedDlcList.kt

/**
 * The extra content (DLC) of a game that the shim is told the account has. It is written into the APK at every patch, so a patch made while the shop or the library did not answer
 * must not take away what an earlier, complete patch had said.
 */
internal object OwnedDlcList {
    /**
     * [withFiles] are the owned DLC that have files for Android. [shop] is what the shop lists for the game (null when it could not be asked) and [account] the apps the account owns
     * (empty when the library is not loaded yet). When both answered, the list is exactly what they say, so a DLC that was refunded goes. When one did not, the DLC of the last
     * complete answer ([last]) stay: no answer is not a refund.
     */
    fun of(withFiles: List<Int>, shop: List<Int>?, account: Set<Int>, last: List<Int>?): Result {
        val answered = shop != null && account.isNotEmpty()
        val unlocks = if (answered) shop!!.filter { it in account } else last.orEmpty()
        return Result((withFiles + unlocks).distinct(), complete = answered)
    }

    /** [ids] to tell the shim; [complete] when both sources answered, the only time the list is kept as the new reference. */
    class Result(val ids: List<Int>, val complete: Boolean)
}
