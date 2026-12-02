package com.droiddeck.launcher.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.droiddeck.launcher.assistant.*
import kotlin.math.roundToInt

@Composable
fun AssistantOverlay(
    controller: AssistantController,
    onCapture: suspend (gameId: String) -> CapturedGameFrame?,
    modifier: Modifier = Modifier,
    onPanelWidthChanged: (Int) -> Unit = {},
    onInputBoundsChanged: (List<Rect>) -> Unit = {},
) {
    val state by controller.state.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    var confirmCapture by remember { mutableStateOf(false) }
    var pinnedOffset by remember { mutableStateOf(Offset.Zero) }
    var pinnedHeightPx by remember { mutableIntStateOf(0) }
    var collapsed by remember { mutableStateOf(false) }
    LaunchedEffect(state.visible, state.pinned, state.mapPreview) {
        if (!state.visible || state.mapPreview != null) onPanelWidthChanged(0)
        if (!state.visible && state.pinned == null && state.mapPreview == null) onInputBoundsChanged(emptyList())
    }
    DisposableEffect(Unit) { onDispose { onPanelWidthChanged(0); onInputBoundsChanged(emptyList()) } }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val availableWidthPx = constraints.maxWidth.toFloat()
        val availableHeightPx = constraints.maxHeight.toFloat()
        val pinnedMaxHeight = maxHeight * 0.7f
        val pinnedWidth = minOf(320.dp, maxWidth * 0.65f)
        val pinnedWidthPx = with(LocalDensity.current) { pinnedWidth.toPx() }
        val minPinnedX = -(availableWidthPx - pinnedWidthPx).coerceAtLeast(0f)
        val maxPinnedY = (availableHeightPx - pinnedHeightPx).coerceAtLeast(0f)
        LaunchedEffect(minPinnedX, maxPinnedY) {
            pinnedOffset = Offset(pinnedOffset.x.coerceIn(minPinnedX, 0f), pinnedOffset.y.coerceIn(0f, maxPinnedY))
        }
        val panelWidth = minOf(360.dp, maxWidth * 0.48f)
        if (state.visible && state.mapPreview == null) {
            Surface(Modifier.align(Alignment.CenterEnd).width(panelWidth).fillMaxHeight()
                .onSizeChanged { onPanelWidthChanged(it.width) }
                .onGloballyPositioned { onInputBoundsChanged(listOf(it.boundsInRoot())) }.consumeGameTouches(),
                color = MaterialTheme.colorScheme.surface, tonalElevation = 6.dp) {
                Column(Modifier.fillMaxSize().imePadding().padding(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("AIアシスタント", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = { showSettings = true }) { Text("接続") }
                        TextButton(onClick = controller::close) { Text("閉じる") }
                    }
                    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                    LaunchedEffect(state.messages.size) {
                        if (state.messages.isNotEmpty()) listState.animateScrollToItem(state.messages.size + 1)
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState,
                        verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                        item {
                            Text(state.gameName.ifBlank { "対象ゲーム未識別" }, style = MaterialTheme.typography.labelMedium)
                            Text(state.status, style = MaterialTheme.typography.bodySmall)
                            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        }
                        items(state.messages) { message ->
                            Column(Modifier.fillMaxWidth().background(if (message.role == "user") MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant).padding(10.dp)) {
                                Text(if (message.role == "user") "あなた" else "AI", style = MaterialTheme.typography.labelSmall)
                                Text(message.content, style = MaterialTheme.typography.bodyMedium)
                                message.reply?.let { reply -> AnswerActions(reply, controller) }
                            }
                        }
                        item {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(state.allowSearch, controller::setSearch, enabled = state.pendingId == null)
                                    Text("必要に応じてWeb検索", style = MaterialTheme.typography.bodySmall)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(state.captureRequested, controller::requestCapture, enabled = state.pendingId == null)
                                    Text("この質問にゲーム画面1枚を添付", style = MaterialTheme.typography.bodySmall)
                                }
                                OutlinedTextField(state.draft, controller::updateDraft, Modifier.fillMaxWidth(), label = { Text("ゲームについて質問") },
                                    maxLines = 4, enabled = state.pendingId == null)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    if (state.unresolvedId != null) TextButton(controller::reconcile) { Text("状態を確認") }
                                    if (state.pendingId != null || state.unresolvedId != null) TextButton(controller::cancel) { Text("取消") }
                                    else Button(onClick = { if (state.captureRequested) confirmCapture = true else controller.send(onCapture) },
                                        enabled = state.draft.isNotBlank()) { Text("送信") }
                                }
                                TextButton(onClick = controller::revokeCapture) { Text("画面参照を取消") }
                            }
                        }
                    }

                }
            }
        }
        if (!state.visible && state.pinned != null && state.mapPreview == null) {
            val reply = state.pinned!!
            Surface(Modifier.align(Alignment.TopEnd).offset { IntOffset(pinnedOffset.x.roundToInt(), pinnedOffset.y.roundToInt()) }
                .width(pinnedWidth).padding(12.dp).onSizeChanged { pinnedHeightPx = it.height }
                .onGloballyPositioned { onInputBoundsChanged(listOf(it.boundsInRoot())) }.consumeGameTouches(),
                shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f), tonalElevation = 6.dp) {
                Column(Modifier.heightIn(max = pinnedMaxHeight).verticalScroll(rememberScrollState()).padding(10.dp)) {
                    Row(Modifier.fillMaxWidth().pointerInput(minPinnedX, maxPinnedY) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            pinnedOffset = Offset((pinnedOffset.x + drag.x).coerceIn(minPinnedX, 0f),
                                (pinnedOffset.y + drag.y).coerceIn(0f, maxPinnedY))
                        }
                    }) {
                        TextButton({ collapsed = !collapsed }) { Text(if (collapsed) "回答を開く" else "回答を畳む") }
                        TextButton({ controller.pin(null) }) { Text("解除") }
                    }
                    if (!collapsed) {
                        Text(reply.answer, maxLines = 6, style = MaterialTheme.typography.bodySmall)
                        AnswerActions(reply, controller, showPin = false)
                        TextButton(controller::open) { Text("チャットへ") }
                    }
                }
            }
        }
        state.mapPreview?.let { map ->
            Surface(Modifier.fillMaxSize().onGloballyPositioned { onInputBoundsChanged(listOf(it.boundsInRoot())) }.consumeGameTouches()) {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(map.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton({ controller.showMap(null) }) { Text("戻る") }
                    }
                    Text("元地図に根拠付き地点を表示。経路や現在地の正確さは保証しない。", style = MaterialTheme.typography.bodySmall)
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        val mapRatio = map.width.toFloat() / map.height
                        val imageWidth = minOf(maxWidth, maxHeight * mapRatio)
                        val labelPaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            color = android.graphics.Color.BLACK
                            textAlign = android.graphics.Paint.Align.CENTER
                        } }
                        Box(Modifier.width(imageWidth).height(imageWidth / mapRatio)) {
                            var imageFailed by remember(map.imageUrl) { mutableStateOf(false) }
                            var imageLoaded by remember(map.imageUrl) { mutableStateOf(false) }
                            AsyncImage(model = map.imageUrl, contentDescription = map.title, contentScale = ContentScale.Fit,
                                onSuccess = { imageLoaded = true }, onError = { imageFailed = true; imageLoaded = false }, modifier = Modifier.fillMaxSize())
                            if (imageFailed) Text("元地図を表示できない。接続と出典を確認して。", Modifier.align(Alignment.Center))
                            else if (!imageLoaded) CircularProgressIndicator(Modifier.align(Alignment.Center))
                            else Canvas(Modifier.fillMaxSize()) {
                                labelPaint.textSize = 12.dp.toPx()
                                map.pins.forEachIndexed { index, pin ->
                                    val color = when(pin.kind) {
                                        "estimated" -> Color(0xFFFFC857)
                                        "candidate" -> Color(0xFF7CB9FF)
                                        else -> Color(0xFF55D9A1)
                                    }
                                    val x = pin.x * size.width
                                    val y = pin.y * size.height
                                    drawCircle(color, 11.dp.toPx(), Offset(x, y))
                                    drawContext.canvas.nativeCanvas.drawText("${index + 1}", x, y + 4.dp.toPx(), labelPaint)
                                }
                            }
                        }
                    }
                    Column(Modifier.heightIn(max = 100.dp).verticalScroll(rememberScrollState())) {
                        map.pins.forEachIndexed { index, pin ->
                            val kind = when(pin.kind) { "listed" -> "出典記載"; "candidate" -> "候補"; else -> "推定" }
                            SourceLink("${index + 1}. ${pin.label} ($kind)", pin.sourceUrl)
                        }
                    }
                    SourceLink("地図の出典", map.sourceUrl)
                }
            }
        }
    }
    state.captureReason?.let { reason ->
        AlertDialog(onDismissRequest = controller::cancel, title = { Text("AIがゲーム画面を要求") },
            text = { Text("$reason\n現在のゲーム映像1枚をAIサーバーへ送信し、同じ質問を継続する。チャットやAndroid画面は含めない。") },
            confirmButton = { TextButton({ controller.allowRequestedCapture(onCapture) }) { Text("取得して継続") } },
            dismissButton = { TextButton(controller::cancel) { Text("送信せず取消") } })
    }
    if (confirmCapture) AlertDialog(onDismissRequest = { confirmCapture = false }, title = { Text("ゲーム画面を1枚送る") },
        text = { Text("現在のゲーム映像をAIサーバーへ送信する。チャットやAndroidの画面は含めない。この質問だけに適用する。") },
        confirmButton = { TextButton({ confirmCapture = false; controller.send(onCapture) }) { Text("取得して送信") } },
        dismissButton = { TextButton({ confirmCapture = false; controller.requestCapture(false) }) { Text("画面なし") } })
    if (showSettings) ConnectionSettings(state.settings, onDismiss = { showSettings = false }, onSave = { endpoint, token ->
        controller.configure(endpoint, token); showSettings = false
    })
}

@Composable
private fun AnswerActions(reply: AssistantReply, controller: AssistantController, showPin: Boolean = true) {
    reply.sources.forEach { SourceLink(it.title, it.url) }
    Row {
        if (showPin) TextButton({ controller.pin(reply) }) { Text("回答を固定") }
        reply.map?.let { map -> TextButton({ controller.showMap(map) }) { Text("地図を開く") } }
    }
}

@Composable
private fun SourceLink(title: String, url: String) {
    val handler = LocalUriHandler.current
    TextButton(onClick = { runCatching { handler.openUri(url) } }) { Text(title.ifBlank { "出典を見る" }, maxLines = 2) }
}

@Composable
private fun ConnectionSettings(settings: AssistantSettings, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var endpoint by remember { mutableStateOf(settings.endpoint) }
    var token by remember { mutableStateOf(settings.token) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("AI接続設定", style = MaterialTheme.typography.titleMedium)
                Text("別ホストのAgent SDKサーバーへHTTPSで接続。トークンはアプリ内メモリのみ。保存しても自動通信しない。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(endpoint, { endpoint = it }, label = { Text("https://server.example") }, singleLine = true)
                OutlinedTextField(token, { token = it }, label = { Text("接続トークン") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation())
                Text("地図はPC側の登録ツールで、ゲームID・地域・元地図URL・出典・画像寸法を登録する。未登録ならAIは地図を作らず確認を返す。tools/assistant/README.md を参照。", style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton(onDismiss) { Text("取消") }
                    Button({ onSave(endpoint, token) }) { Text("設定") }
                }
            }
        }
    }
}

private fun Modifier.consumeGameTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent() }
}
