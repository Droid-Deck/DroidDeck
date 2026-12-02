package com.droiddeck.launcher.assistant

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AssistantController(private val scope: CoroutineScope, private val transport: AssistantTransport = HttpAssistantTransport()) {
    private val session = AssistantSession()
    private val mutableState = MutableStateFlow(session.state)
    val state: StateFlow<AssistantState> = mutableState.asStateFlow()
    private var pendingJob: Job? = null

    private fun update(transform: (AssistantState) -> AssistantState) {
        session.update(transform)
        mutableState.value = session.state
    }
    fun setGame(gameId: String?, gameName: String) {
        if (gameId != state.value.gameId) cancel()
        session.setGame(gameId, gameName)
        mutableState.value = session.state
    }
    fun open() = update { it.copy(visible = true) }
    fun close() = update { it.copy(visible = false, mapPreview = null) }
    fun updateDraft(text: String) = update { it.copy(draft = text.take(8000)) }
    fun configure(endpoint: String, token: String) {
        cancel()
        val settings = AssistantSettings(endpoint.trim().trimEnd('/'), token.trim())
        update { it.copy(settings = settings, status = if (settings.configured) "接続設定済み。質問を送ると通信を開始する。" else "AIサーバー未接続。HTTPS接続先とトークンが必要。") }
    }
    fun setSearch(enabled: Boolean) = update { it.copy(allowSearch = enabled) }
    fun requestCapture(enabled: Boolean) = update { it.copy(captureRequested = enabled) }
    fun revokeCapture() {
        cancel()
        session.revokeCapture()
        mutableState.value = session.state
        val current = state.value
        if (current.settings.configured && current.gameId != null)
            scope.launch { runCatching { transport.updateContext(current.settings, current) } }
    }
    fun pin(reply: AssistantReply?) = update { it.copy(pinned = reply, visible = if (reply != null) false else it.visible) }
    fun showMap(map: AssistantMap?) = update { it.copy(mapPreview = map) }

    fun send(capture: suspend (gameId: String) -> CapturedGameFrame?) {
        val before = state.value
        if (before.pendingId != null || before.unresolvedId != null || before.draft.isBlank()) return
        if (!before.settings.configured || before.gameId == null) {
            update { it.copy(error = if (it.gameId == null) "対象ゲームを識別できない。ゲームを開いてから質問して。" else "AIサーバー未接続。接続設定を開いて。") }
            return
        }
        val requestId = UUID.randomUUID().toString()
        val question = before.draft.trim()
        if (!session.begin(requestId, question)) return
        mutableState.value = session.state
        pendingJob = scope.launch {
            try {
                val frame = if (before.captureRequested) capture(before.gameId) else null
                if (state.value.pendingId != requestId || state.value.permissionEpoch != before.permissionEpoch) return@launch
                if (before.captureRequested && (frame == null || frame.gameId != before.gameId)) {
                    update { it.copy(pendingId = null, captureRequested = false, error = "ゲーム映像を取得できなかった。画面なしで新しい質問を送れる。", status = "送信していない") }
                    return@launch
                }
                val reply = transport.ask(before.settings, requestId, before, question, frame)
                if (state.value.permissionEpoch != before.permissionEpoch) return@launch
                if (session.accept(reply)) mutableState.value = session.state
                else if (state.value.pendingId == requestId) update { it.copy(pendingId = null, error = "質問またはゲームが一致しない回答を破棄した。") }
            } catch (cancel: CancellationException) { throw cancel }
            catch (required: AssistantCaptureRequired) { acceptCaptureRequest(required) }
            catch (error: Exception) {
                if (state.value.pendingId == requestId) update { it.copy(pendingId = null, captureRequested = false,
                    unresolvedId = if (error is AssistantDeliveryUnknown) requestId else null,
                    status = if (error is AssistantDeliveryUnknown) "処理状態不明・自動再送しない" else "送信失敗",
                    error = error.message ?: "AIへの接続に失敗した") }
            }
        }
    }

    private fun acceptCaptureRequest(required: AssistantCaptureRequired) {
        val current = state.value
        if (required.requestId != (current.pendingId ?: current.unresolvedId) || required.gameId != current.gameId ||
            required.epoch != current.permissionEpoch) return
        update { it.copy(pendingId = required.requestId, unresolvedId = null, captureReason = required.reason,
            status = "AIがゲーム画面の参照を要求している。許可するまで取得・送信しない。") }
    }

    fun allowRequestedCapture(capture: suspend (gameId: String) -> CapturedGameFrame?) {
        val before = state.value
        val requestId = before.pendingId ?: return
        if (before.captureReason == null || before.gameId == null) return
        update { it.copy(captureReason = null, status = "許可されたゲーム画面を1枚取得している…") }
        pendingJob = scope.launch {
            try {
                val frame = capture(before.gameId)
                if (state.value.pendingId != requestId || state.value.permissionEpoch != before.permissionEpoch) return@launch
                if (frame == null || frame.gameId != before.gameId) {
                    cancel()
                    update { it.copy(error = "ゲーム画面を取得できなかった。質問を取消した。") }
                    return@launch
                }
                val reply = transport.resumeCapture(before.settings, requestId, before, frame)
                if (state.value.permissionEpoch == before.permissionEpoch && session.accept(reply)) mutableState.value = session.state
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                if (state.value.pendingId == requestId) update { it.copy(pendingId = null,
                    unresolvedId = if (error is AssistantDeliveryUnknown) requestId else null,
                    error = error.message ?: "ゲーム画面の送信に失敗した。") }
            }
        }
    }

    fun reconcile() {
        val before = state.value
        val requestId = before.unresolvedId ?: return
        if (pendingJob?.isActive == true) return
        pendingJob = scope.launch {
            try {
                val reply = transport.lookup(before.settings, requestId)
                if (state.value.permissionEpoch == before.permissionEpoch && session.accept(reply)) mutableState.value = session.state
            } catch (cancel: CancellationException) { throw cancel }
            catch (required: AssistantCaptureRequired) { acceptCaptureRequest(required) }
            catch (error: Exception) {
                if (state.value.unresolvedId == requestId) update { it.copy(error = error.message ?: "処理状態を確認できない。") }
            }
        }
    }

    fun cancel() {
        val before = state.value
        session.cancel()
        mutableState.value = session.state
        pendingJob?.cancel()
        pendingJob = null
        (before.pendingId ?: before.unresolvedId)?.let { requestId -> scope.launch { runCatching { transport.cancel(before.settings, requestId) } } }
    }
    fun dispose() { cancel(); update { it.copy(settings = AssistantSettings(), captureRequested = false) } }
}
