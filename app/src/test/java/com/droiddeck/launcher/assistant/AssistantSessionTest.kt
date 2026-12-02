package com.droiddeck.launcher.assistant

import org.junit.Assert.*
import org.junit.Test

class AssistantSessionTest {
    @Test fun cancellationRejectsLateResponse() {
        val session = AssistantSession()
        session.setGame("steam:10", "First")
        session.begin("req-1", "Where?")
        session.cancel()
        assertFalse(session.accept(AssistantReply("req-1", "steam:10", "Late")))
        assertEquals(1, session.state.messages.size)
    }

    @Test fun switchingGameRejectsOldResponseAndClearsSharedAnswer() {
        val session = AssistantSession()
        session.setGame("steam:10", "First")
        session.begin("req-1", "Where?")
        session.setGame("steam:20", "Second")
        assertFalse(session.accept(AssistantReply("req-1", "steam:10", "Wrong game")))
        assertTrue(session.state.messages.isEmpty())
        assertNull(session.state.pinned)
    }

    @Test fun duplicateReplyDoesNotAppendTwice() {
        val session = AssistantSession()
        session.setGame("steam:10", "First")
        session.begin("req-1", "Where?")
        val reply = AssistantReply("req-1", "steam:10", "North")
        assertTrue(session.accept(reply))
        assertFalse(session.accept(reply))
        assertEquals(listOf("Where?", "North"), session.state.messages.map { it.content })
    }

    @Test fun closingChatKeepsDraftAndHistory() {
        val session = AssistantSession()
        session.setGame("steam:10", "First")
        session.begin("req-1", "Where?")
        session.accept(AssistantReply("req-1", "steam:10", "North"))
        session.update { it.copy(visible = true, draft = "Next") }
        session.update { it.copy(visible = false) }
        assertEquals("Next", session.state.draft)
        assertEquals(2, session.state.messages.size)
    }

    @Test fun revokeInvalidatesInFlightScreenshotReply() {
        val session = AssistantSession()
        session.setGame("steam:10", "First")
        session.begin("req-1", "Where?")
        session.revokeCapture()
        assertFalse(session.accept(AssistantReply("req-1", "steam:10", "Late")))
        assertNull(session.state.pendingId)
    }
    @Test fun unknownRequestCanOnlyBeResolvedByTheSameId() {
        val session = AssistantSession()
        session.setGame("steam:10", "First")
        session.begin("req-1", "Where?")
        session.update { it.copy(pendingId = null, unresolvedId = "req-1") }
        assertFalse(session.begin("req-2", "Duplicate?"))
        assertFalse(session.accept(AssistantReply("req-2", "steam:10", "Wrong")))
        assertTrue(session.accept(AssistantReply("req-1", "steam:10", "North")))
        assertNull(session.state.unresolvedId)
    }

    @Test fun wrongPermissionEpochDoesNotAcceptAResponse() {
        val session = AssistantSession()
        session.setGame("steam:10", "First")
        session.begin("req-1", "Where?")
        assertFalse(session.accept(AssistantReply("req-1", "steam:10", "Old", permissionEpoch = 0)))
        assertTrue(session.accept(AssistantReply("req-1", "steam:10", "Current", permissionEpoch = 1)))
    }

    @Test fun onlySecureConfiguredEndpointsAreAccepted() {
        assertFalse(AssistantSettings("http://server.example", "token").configured)
        assertFalse(AssistantSettings("https://user:pass@server.example", "token").configured)
        assertFalse(AssistantSettings("https://server.example?secret=x", "token").configured)
        assertFalse(AssistantSettings("https://server.example", "").configured)
        assertTrue(AssistantSettings("https://server.example/assistant", "token").configured)
    }
}
