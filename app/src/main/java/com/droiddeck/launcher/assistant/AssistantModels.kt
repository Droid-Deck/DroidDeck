package com.droiddeck.launcher.assistant

data class AssistantSource(val title: String, val url: String)
data class MapPin(val x: Float, val y: Float, val label: String, val kind: String, val sourceUrl: String = "")
data class AssistantMap(val imageUrl: String, val sourceUrl: String, val title: String, val pins: List<MapPin>, val width: Int, val height: Int)
data class AssistantReply(val requestId: String, val gameId: String, val answer: String,
    val sources: List<AssistantSource> = emptyList(), val map: AssistantMap? = null, val permissionEpoch: Long? = null)
data class AssistantMessage(val role: String, val content: String, val reply: AssistantReply? = null)
data class CapturedGameFrame(val gameId: String, val bytes: ByteArray, val width: Int, val height: Int, val capturedAt: Long)
data class AssistantSettings(val endpoint: String = "", val token: String = "") {
    val configured: Boolean get() = runCatching {
        val uri = java.net.URI(endpoint)
        uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null && token.isNotBlank() && token.length <= 4096 && token.none { it == '\r' || it == '\n' }
    }.getOrDefault(false)
}
data class AssistantState(
    val gameId: String? = null,
    val gameName: String = "",
    val visible: Boolean = false,
    val draft: String = "",
    val messages: List<AssistantMessage> = emptyList(),
    val pendingId: String? = null,
    val unresolvedId: String? = null,
    val conversationId: String = java.util.UUID.randomUUID().toString(),
    val status: String = "AIサーバーに未接続です。接続先とトークンを設定すると使えます。",
    val error: String? = null,
    val pinned: AssistantReply? = null,
    val mapPreview: AssistantMap? = null,
    val permissionEpoch: Long = 0,
    val captureRequested: Boolean = false,
    val captureReason: String? = null,
    val allowSearch: Boolean = false,
    val settings: AssistantSettings = AssistantSettings(),
)

class AssistantSession {
    var state = AssistantState()
        private set

    fun update(transform: (AssistantState) -> AssistantState) { state = transform(state) }

    fun setGame(gameId: String?, gameName: String) {
        if (state.gameId == gameId) {
            update { it.copy(gameName = gameName) }
            return
        }
        state = AssistantState(gameId = gameId, gameName = gameName, visible = state.visible,
            settings = state.settings, permissionEpoch = state.permissionEpoch + 1)
    }

    fun begin(requestId: String, question: String): Boolean {
        if (state.gameId == null || (state.pendingId != null || state.unresolvedId != null) || question.isBlank()) return false
        update { it.copy(pendingId = requestId, draft = "", error = null,
            messages = it.messages + AssistantMessage("user", question), status = "回答を待っています…") }
        return true
    }

    fun accept(reply: AssistantReply): Boolean {
        if (reply.requestId != (state.pendingId ?: state.unresolvedId) || reply.gameId != state.gameId ||
            (reply.permissionEpoch != null && reply.permissionEpoch != state.permissionEpoch)) return false
        update { it.copy(pendingId = null, unresolvedId = null, messages = it.messages + AssistantMessage("assistant", reply.answer, reply),
            status = "回答を受け取りました", captureRequested = false) }
        return true
    }

    fun cancel() { update { it.copy(pendingId = null, unresolvedId = null, captureRequested = false, captureReason = null, status = "取り消しました。あとから届く回答は表示しません。") } }
    fun revokeCapture() {
        cancel()
        update { it.copy(permissionEpoch = it.permissionEpoch + 1, status = "画面参照の許可を取り消しました") }
    }
}
