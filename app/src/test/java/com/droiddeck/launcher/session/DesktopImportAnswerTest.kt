package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DesktopImportAnswerTest {
    private val id = "0123456789abcdef"
    private val request = "fedcba9876543210"

    @Test fun theAnswerIsNamedAfterTheRequest() =
        assertEquals(request, SessionService.desktopAnswerId(mapOf("id" to id, "request" to request)))

    @Test fun aHelperFromBeforeRequestsIsAnsweredUnderItsKey() =
        assertEquals(id, SessionService.desktopAnswerId(mapOf("id" to id)))

    @Test fun aNameThatIsNotOneIsRefused() =
        assertNull(SessionService.desktopAnswerId(mapOf("id" to id, "request" to "../x")))
}
