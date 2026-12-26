package com.droiddeck.launcher.session

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SessionPageOpenedTest {
    @After fun reset() = SessionState.pageClosed()

    @Test fun aPageThatOpensIsRemembered() {
        SessionState.openPage(100) {}
        assertEquals(100, SessionState.pageOpenedAt)
        SessionState.pageClosed()
        assertEquals(0, SessionState.pageOpenedAt)
    }

    @Test fun aPageThatFailsToOpenIsForgotten() {
        assertThrows(IllegalStateException::class.java) { SessionState.openPage(100) { error("no browser") } }
        assertEquals(0, SessionState.pageOpenedAt)
    }

    @Test fun aFailedPageKeepsAnotherRequestsPage() {
        assertThrows(IllegalStateException::class.java) {
            SessionState.openPage(100) {
                SessionState.openPage(110) {}
                error("no browser")
            }
        }
        assertEquals(110, SessionState.pageOpenedAt)
    }
}
