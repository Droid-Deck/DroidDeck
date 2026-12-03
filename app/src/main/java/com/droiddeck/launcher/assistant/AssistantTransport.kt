package com.droiddeck.launcher.assistant

import android.util.Base64
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

interface AssistantTransport {
    suspend fun ask(settings: AssistantSettings, requestId: String, state: AssistantState, question: String, frame: CapturedGameFrame?): AssistantReply
    suspend fun resumeCapture(settings: AssistantSettings, requestId: String, state: AssistantState, frame: CapturedGameFrame): AssistantReply = error("画面要求の継続に対応していません")
    suspend fun cancel(settings: AssistantSettings, requestId: String)
    suspend fun lookup(settings: AssistantSettings, requestId: String): AssistantReply
    suspend fun updateContext(settings: AssistantSettings, state: AssistantState)
}

class AssistantCaptureRequired(val requestId: String, val gameId: String, val epoch: Long, val reason: String) : Exception(reason)

class AssistantDeliveryUnknown : Exception("通信が途切れたため、処理されたか分かりません。自動では送り直しません。")

class HttpAssistantTransport : AssistantTransport {
    private val active = ConcurrentHashMap<String, HttpURLConnection>()

    override suspend fun ask(settings: AssistantSettings, requestId: String, state: AssistantState, question: String,
        frame: CapturedGameFrame?): AssistantReply = withContext(Dispatchers.IO) {
        require(settings.configured) { "HTTPSの接続先とトークンが必要です" }
        updateContext(settings, state)
        val body = JSONObject().put("request_id", requestId).put("game_id", state.gameId)
            .put("conversation_id", state.conversationId).put("permission_epoch", state.permissionEpoch)
            .put("question", question).put("game_name", state.gameName).put("allow_search", state.allowSearch)
            .put("history", JSONArray().apply {
                state.messages.takeLast(20).forEach { put(JSONObject().put("role", it.role).put("content", it.content.take(8000))) }
            })
        frame?.let {
            require(it.gameId == state.gameId && it.bytes.size <= 2_000_000)
            body.put("screenshot", JSONObject().put("game_id", it.gameId).put("capture_id", requestId)
                .put("permission_epoch", state.permissionEpoch).put("mime_type", "image/jpeg")
                .put("data_base64", Base64.encodeToString(it.bytes, Base64.NO_WRAP))
                .put("captured_at", it.capturedAt).put("width", it.width).put("height", it.height))
        }
        currentCoroutineContext().ensureActive()
        val connection = open(settings, "/v1/chat", "POST")
        active[requestId] = connection
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            currentCoroutineContext().ensureActive()
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            check(code in 200..299) { when(code) {
                401, 403 -> "認証に失敗しました。トークンとアクセス権を確認してください。"
                409 -> "この質問は処理済みか、ゲームの状態が変わりました。"
                429 -> "AIサーバーが混雑しています。少し待ってから送ってください。"
                else -> "AIサーバーがエラーを返しました（$code）"
            } }
            val bytes = connection.inputStream.use { it.readBytesLimited(2_000_000) }
            parseReply(JSONObject(bytes.toString(Charsets.UTF_8)))
        } catch (e: SocketTimeoutException) {
            throw AssistantDeliveryUnknown()
        } catch (e: java.io.IOException) {
            throw AssistantDeliveryUnknown()
        } finally {
            active.remove(requestId, connection)
            connection.disconnect()
        }
    }

    override suspend fun resumeCapture(settings: AssistantSettings, requestId: String, state: AssistantState,
        frame: CapturedGameFrame): AssistantReply = withContext(Dispatchers.IO) {
        require(settings.configured && frame.gameId == state.gameId && frame.bytes.size <= 2_000_000)
        currentCoroutineContext().ensureActive()
        val connection = open(settings, "/v1/requests/$requestId/capture", "POST")
        active[requestId] = connection
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val screenshot = JSONObject().put("game_id", frame.gameId).put("capture_id", requestId)
                .put("permission_epoch", state.permissionEpoch).put("mime_type", "image/jpeg")
                .put("data_base64", Base64.encodeToString(frame.bytes, Base64.NO_WRAP))
                .put("captured_at", frame.capturedAt).put("width", frame.width).put("height", frame.height)
            connection.outputStream.use { it.write(JSONObject().put("screenshot", screenshot).toString().toByteArray(Charsets.UTF_8)) }
            check(connection.responseCode in 200..299) { "ゲーム画面の送信を続けられません。質問を取り消して接続を確認してください。" }
            parseReply(JSONObject(connection.inputStream.use { it.readBytesLimited(2_000_000) }.toString(Charsets.UTF_8)))
        } catch (error: java.io.IOException) {
            throw AssistantDeliveryUnknown()
        } finally {
            active.remove(requestId, connection)
            connection.disconnect()
        }
    }

    override suspend fun updateContext(settings: AssistantSettings, state: AssistantState) = withContext(Dispatchers.IO) {
        require(settings.configured)
        val connection = open(settings, "/v1/conversations/${state.conversationId}/context", "POST")
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val payload = JSONObject().put("game_id", state.gameId).put("permission_epoch", state.permissionEpoch)
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            check(connection.responseCode in 200..299) { "ゲームと画面許可の同期に失敗しました。" }
        } finally { connection.disconnect() }
    }

    override suspend fun lookup(settings: AssistantSettings, requestId: String): AssistantReply = withContext(Dispatchers.IO) {
        require(settings.configured)
        val connection = open(settings, "/v1/requests/$requestId", "GET")
        try {
            check(connection.responseCode in 200..299) { "質問の状態を確認できませんでした。" }
            parseReply(JSONObject(connection.inputStream.use { it.readBytesLimited(2_000_000) }.toString(Charsets.UTF_8)))
        } finally { connection.disconnect() }
    }

    override suspend fun cancel(settings: AssistantSettings, requestId: String) = withContext(Dispatchers.IO) {
        active.remove(requestId)?.disconnect()
        if (settings.configured) {
            val connection = open(settings, "/v1/requests/$requestId/cancel", "POST")
            try { connection.doOutput = true; connection.setRequestProperty("Content-Type", "application/json"); connection.outputStream.use { it.write("{}".toByteArray()) }; connection.responseCode; Unit }
            finally { connection.disconnect() }
        }
    }

    private fun open(settings: AssistantSettings, path: String, method: String): HttpURLConnection =
        (URL(settings.endpoint.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 90_000
            instanceFollowRedirects = false
            setRequestProperty("Authorization", "Bearer ${settings.token}")
            setRequestProperty("Accept", "application/json")
        }

    private fun parseReply(json: JSONObject): AssistantReply {
        when (json.optString("status")) {
            "awaiting_capture" -> throw AssistantCaptureRequired(json.getString("request_id"), json.getString("game_id"),
                json.getLong("permission_epoch"), json.getString("capture_reason").take(500))
            "completed" -> Unit
            "running", "queued", "pending" -> throw AssistantDeliveryUnknown()
            "cancelled" -> error("この質問は取り消し済みです。")
            else -> error("AIサーバーでの処理に失敗しました。")
        }
        val sources = json.optJSONArray("sources") ?: JSONArray()
        val map = json.optJSONObject("map")?.let { value ->
            val image = value.optString("image_url")
            val source = value.optString("source_url")
            val width = value.optInt("width")
            val height = value.optInt("height")
            if (!https(image) || !https(source) || width <= 0 || height <= 0) null
            else AssistantMap(image, source, value.optString("title", "地図"), buildList {
                val pins = value.optJSONArray("pins") ?: JSONArray()
                for (index in 0 until minOf(pins.length(), 30)) {
                    val pin = pins.optJSONObject(index) ?: continue
                    val x = pin.optDouble("x", Double.NaN).toFloat()
                    val y = pin.optDouble("y", Double.NaN).toFloat()
                    val kind = pin.optString("kind")
                    val sourceUrl = pin.optString("source_url")
                    if (x.isFinite() && y.isFinite() && x in 0f..1f && y in 0f..1f && kind in setOf("listed", "candidate", "estimated") && https(sourceUrl))
                        add(MapPin(x, y, pin.optString("label").take(200), kind, sourceUrl))
                }
            }, width, height)
        }
        return AssistantReply(json.getString("request_id"), json.getString("game_id"), json.getString("answer"),
            buildList {
                for (index in 0 until minOf(sources.length(), 30)) {
                    val source = sources.optJSONObject(index) ?: continue
                    val url = source.optString("url")
                    if (https(url)) add(AssistantSource(source.optString("title").take(200), url))
                }
            }, map, json.getLong("permission_epoch"))
    }
}

internal fun https(value: String): Boolean = runCatching {
    val uri = java.net.URI(value)
    uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null
}.getOrDefault(false)

private fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count == -1) return output.toByteArray()
        require(output.size() + count <= limit) { "AIの応答が大きすぎます" }
        output.write(buffer, 0, count)
    }
}
