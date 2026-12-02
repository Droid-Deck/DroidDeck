package com.droiddeck.launcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.assistant.*

private val sampleReply = AssistantReply(
    requestId = "r1", gameId = "steam:1145360",
    answer = "冥界の鉱石はエレボスとアスフォデルの採掘ポイントで手に入ります。つるはしを持っていれば、部屋の隅で光っている岩を叩いてください。",
    sources = listOf(AssistantSource("Hades Wiki: 冥界の鉱石", "https://example.com/ore"), AssistantSource("攻略メモ", "https://example.com/notes")),
    map = AssistantMap("https://example.invalid/map.png", "https://example.com/map", "アスフォデル", listOf(
        MapPin(0.3f, 0.4f, "採掘ポイント A", "listed", "https://example.com/a"),
        MapPin(0.6f, 0.55f, "採掘ポイント B", "candidate"),
        MapPin(0.5f, 0.7f, "現在地（推定）", "estimated"),
    ), 1600, 900),
)

private val configured = AssistantSettings("https://server.example", "token")

private val conversation = AssistantState(gameId = "steam:1145360", gameName = "Hades", visible = true, settings = configured,
    messages = listOf(AssistantMessage("user", "冥界の鉱石はどこで手に入る？"), AssistantMessage("assistant", sampleReply.answer, sampleReply)))

@Composable
private fun AssistantScene(state: AssistantState) {
    val scope = rememberCoroutineScope()
    val controller = remember { AssistantController(scope) }
    PreviewHost {
        Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF3B1F4A), Color(0xFF8A3B2A), Color(0xFF1E2A3A))))) {
            if (!state.visible && state.pinned == null && state.mapPreview == null)
                AssistantLauncherButton({}, Modifier.align(Alignment.TopEnd).padding(8.dp))
            AssistantOverlayContent(state, controller, onCapture = { null })
        }
    }
}

@DroidDeckPreviews @Composable private fun AssistantEmptyPreview() =
    AssistantScene(AssistantState(gameId = "steam:1145360", gameName = "Hades", visible = true))

@DroidDeckPreviews @Composable private fun AssistantConversationPreview() = AssistantScene(conversation)

internal val assistantPreviewCases: List<PreviewCase> = listOf(
    PreviewCase("assistant-launcher") { AssistantScene(AssistantState(gameId = "steam:1145360", gameName = "Hades")) },
    PreviewCase("assistant-empty") { AssistantScene(AssistantState(gameId = "steam:1145360", gameName = "Hades", visible = true)) },
    PreviewCase("assistant-conversation") { AssistantScene(conversation) },
    PreviewCase("assistant-pending") {
        AssistantScene(conversation.copy(messages = conversation.messages + AssistantMessage("user", "ボスの攻略は？"),
            pendingId = "r2", status = "回答を待っています…"))
    },
    PreviewCase("assistant-unresolved") {
        AssistantScene(conversation.copy(unresolvedId = "r2", error = "通信が途中で切れました。"))
    },
    PreviewCase("assistant-pinned") { AssistantScene(conversation.copy(visible = false, pinned = sampleReply)) },
    PreviewCase("assistant-map") { AssistantScene(conversation.copy(mapPreview = sampleReply.map)) },
)
