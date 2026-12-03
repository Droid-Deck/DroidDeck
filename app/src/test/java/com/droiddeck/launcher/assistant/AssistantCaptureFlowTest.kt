package com.droiddeck.launcher.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

class AssistantCaptureFlowTest {
    @Test fun requestedCaptureNeedsExplicitConsentAndResumesSameQuestion() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val transport = CaptureTransport()
            val controller = configured(scope, transport)
            var captures = 0
            controller.send { captures++; null }
            val id = controller.state.value.pendingId!!
            assertEquals(0, captures)
            assertEquals("地域名を確認", controller.state.value.captureReason)
            controller.allowRequestedCapture { captures++; CapturedGameFrame(it, byteArrayOf(1), 1, 1, 1) }
            assertEquals(1, captures)
            assertEquals(id, transport.resumedId)
            assertEquals(1, transport.asks)
            assertEquals("北の入口", controller.state.value.messages.last().content)
            assertNull(controller.state.value.pendingId)
            controller.allowRequestedCapture { captures++; null }
            assertEquals(1, captures)
        } finally { scope.cancel() }
    }

    @Test fun revokeWhileApprovedCaptureWaitsPreventsContinuation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val transport = CaptureTransport()
            val controller = configured(scope, transport)
            controller.send { null }
            val frame = CompletableDeferred<CapturedGameFrame?>()
            controller.allowRequestedCapture { frame.await() }
            controller.revokeCapture()
            frame.complete(CapturedGameFrame("steam:10", byteArrayOf(1), 1, 1, 1))
            assertNull(transport.resumedId)
            assertNull(controller.state.value.captureReason)
            assertNull(controller.state.value.pendingId)
        } finally { scope.cancel() }
    }

    @Test fun gameChangeDismissesScreenPermissionRequest() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = configured(scope, CaptureTransport())
            controller.send { null }
            controller.setGame("steam:20", "Next")
            var captures = 0
            controller.allowRequestedCapture { captures++; null }
            assertEquals(0, captures)
            assertNull(controller.state.value.captureReason)
        } finally { scope.cancel() }
    }

    private fun configured(scope: CoroutineScope, transport: CaptureTransport) = AssistantController(scope, transport).apply {
        setGame("steam:10", "Game")
        configure("https://example.invalid", "test-token")
        updateDraft("Where?")
    }

    private class CaptureTransport : AssistantTransport {
        var asks = 0
        var resumedId: String? = null
        override suspend fun ask(settings: AssistantSettings, requestId: String, state: AssistantState, question: String, frame: CapturedGameFrame?): AssistantReply {
            asks++
            throw AssistantCaptureRequired(requestId, state.gameId!!, state.permissionEpoch, "地域名を確認")
        }
        override suspend fun resumeCapture(settings: AssistantSettings, requestId: String, state: AssistantState, frame: CapturedGameFrame): AssistantReply {
            resumedId = requestId
            return AssistantReply(requestId, state.gameId!!, "北の入口", permissionEpoch = state.permissionEpoch)
        }
        override suspend fun cancel(settings: AssistantSettings, requestId: String) {}
        override suspend fun lookup(settings: AssistantSettings, requestId: String): AssistantReply = error("unused")
        override suspend fun updateContext(settings: AssistantSettings, state: AssistantState) {}
    }
}
