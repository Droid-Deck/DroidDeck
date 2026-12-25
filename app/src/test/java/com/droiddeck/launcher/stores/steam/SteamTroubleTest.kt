package com.droiddeck.launcher.stores.steam

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamTroubleTest {
    @Test
    fun whatALostConnectionLeavesBehindIsWaitedOut() {
        listOf(
            "appinfo unavailable",
            "appinfo unavailable for shared app 228980",
            "CDN server request failed",
            "depot key unavailable for depot 1",
            "manifest fetch failed for depot 1: http get: error",
            "depot 1: steam depot=1: item 193 failed after 5 attempts: http get: error sending request",
            "logon_failed: connect",
            "logon_failed: connection dropped",
            "logon_failed: eresult=20 ServiceUnavailable",
            "not_signed_in",
            "manifest fetch failed for depot 1: Steam's download servers refused these files (HTTP 403). Servers tried: 2 (Steam did not answer: 2)",
        ).forEach { assertTrue(it, SteamTrouble.isPassing(it)) }
    }

    @Test
    fun whatTryingAgainCannotMendIsNot() {
        listOf(
            "logon_failed: eresult=84 RateLimitExceeded",
            "logon_failed: eresult=5 InvalidPassword",
            "access_denied: depot 1",
            "not_owned",
            "depot 1: steam depot=1: item 3 failed: no space left on device",
            "depot 1: every host refused the download",
            "library_not_in_libraryfolders",
            "manifest fetch failed for depot 1: Steam's download servers refused these files (HTTP 403). Servers tried: 2 (Steam gave no access: 2)",
            "",
        ).forEach { assertFalse(it, SteamTrouble.isPassing(it)) }
    }
}
