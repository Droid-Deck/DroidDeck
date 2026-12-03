package com.droiddeck.launcher.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class AssistantControllerTest {
    @Test fun unconfiguredSendNeverCapturesOrCallsTransport() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val transport = PendingTransport()
            val controller = AssistantController(scope, transport)
            controller.setGame("steam:10", "Example")
            controller.updateDraft("Where?")
            var captures = 0
            controller.send { captures++; null }
            assertEquals(0, captures)
            assertEquals(0, transport.asks)
            assertEquals("Where?", controller.state.value.draft)
        } finally { scope.cancel() }
    }

    @Test fun cancellationWhileCaptureWaitsPreventsUpload() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val transport = PendingTransport()
            val controller = configured(scope, transport)
            val capture = CompletableDeferred<CapturedGameFrame?>()
            controller.requestCapture(true)
            controller.send { capture.await() }
            assertNotNull(controller.state.value.pendingId)
            controller.cancel()
            capture.complete(CapturedGameFrame("steam:10", byteArrayOf(1), 1, 1, 0))
            assertEquals(0, transport.asks)
            assertEquals(1, transport.cancels)
            assertNull(controller.state.value.pendingId)
        } finally { scope.cancel() }
    }

    @Test fun lateResponseAfterGameSwitchCannotReachNewGame() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val transport = PendingTransport()
            val controller = configured(scope, transport)
            controller.send { null }
            val oldId = controller.state.value.pendingId!!
            controller.setGame("steam:20", "Next")
            transport.response.complete(AssistantReply(oldId, "steam:10", "Old answer"))
            assertEquals("steam:20", controller.state.value.gameId)
            assertTrue(controller.state.value.messages.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun unknownDeliveryIsLookedUpWithoutPostingAgain() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val transport = PendingTransport(unknown = true)
            val controller = configured(scope, transport)
            controller.send { null }
            val requestId = controller.state.value.unresolvedId!!
            controller.updateDraft("Where?")
            controller.send { null }
            assertEquals(1, transport.asks)
            controller.reconcile()
            assertEquals(requestId, transport.lookupId)
            assertEquals(1, transport.asks)
            assertNull(controller.state.value.unresolvedId)
            assertEquals("Found", controller.state.value.messages.last().content)
        } finally { scope.cancel() }
    }

    private fun configured(scope: CoroutineScope, transport: PendingTransport) = AssistantController(scope, transport).apply {
        setGame("steam:10", "Example")
        configure("https://example.invalid", "test-only-placeholder")
        updateDraft("Where?")
    }

    private class PendingTransport(private val unknown: Boolean = false) : AssistantTransport {
        var asks = 0
        var cancels = 0
        var lookupId: String? = null
        val response = CompletableDeferred<AssistantReply>()
        override suspend fun ask(settings: AssistantSettings, requestId: String, state: AssistantState, question: String,
            frame: CapturedGameFrame?): AssistantReply {
            asks++
            if (unknown) throw AssistantDeliveryUnknown()
            return withContext(NonCancellable) { response.await() }
        }
        override suspend fun cancel(settings: AssistantSettings, requestId: String) { cancels++ }
        override suspend fun updateContext(settings: AssistantSettings, state: AssistantState) {}
        override suspend fun lookup(settings: AssistantSettings, requestId: String): AssistantReply {
            lookupId = requestId
            return AssistantReply(requestId, "steam:10", "Found")
        }
    }
}
