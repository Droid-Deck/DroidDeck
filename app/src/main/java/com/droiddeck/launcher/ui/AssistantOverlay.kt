package com.droiddeck.launcher.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.droiddeck.launcher.assistant.*
import kotlin.math.roundToInt

private val CardShape = RoundedCornerShape(16.dp)
private val ControlShape = RoundedCornerShape(12.dp)

private val suggestions = listOf("この素材はどこで手に入る？", "次はどこへ行けばいい？", "このボスの攻略のコツは？")

@Composable
fun AssistantOverlay(
    controller: AssistantController,
    onCapture: suspend (gameId: String) -> CapturedGameFrame?,
    modifier: Modifier = Modifier,
    onPanelWidthChanged: (Int) -> Unit = {},
    onInputBoundsChanged: (List<Rect>) -> Unit = {},
) {
    val state by controller.state.collectAsState()
    AssistantOverlayContent(state, controller, onCapture, modifier, onPanelWidthChanged, onInputBoundsChanged)
}

@Composable
internal fun AssistantOverlayContent(
    state: AssistantState,
    controller: AssistantController,
    onCapture: suspend (gameId: String) -> CapturedGameFrame?,
    modifier: Modifier = Modifier,
    onPanelWidthChanged: (Int) -> Unit = {},
    onInputBoundsChanged: (List<Rect>) -> Unit = {},
) {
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
        val pinnedWidth = minOf(340.dp, maxWidth * 0.65f)
        val pinnedWidthPx = with(LocalDensity.current) { pinnedWidth.toPx() }
        val minPinnedX = -(availableWidthPx - pinnedWidthPx).coerceAtLeast(0f)
        val maxPinnedY = (availableHeightPx - pinnedHeightPx).coerceAtLeast(0f)
        LaunchedEffect(minPinnedX, maxPinnedY) {
            pinnedOffset = Offset(pinnedOffset.x.coerceIn(minPinnedX, 0f), pinnedOffset.y.coerceIn(0f, maxPinnedY))
        }
        val panelWidth = if (maxWidth < maxHeight) minOf(400.dp, maxWidth * 0.8f) else minOf(380.dp, maxWidth * 0.46f)
        if (state.visible && state.mapPreview == null) {
            ChatPanel(
                state, controller,
                onSubmit = { if (state.captureRequested) confirmCapture = true else controller.send(onCapture) },
                onSettings = { showSettings = true },
                modifier = Modifier.align(Alignment.CenterEnd).width(panelWidth).fillMaxHeight()
                    .onSizeChanged { onPanelWidthChanged(it.width) }
                    .onGloballyPositioned { onInputBoundsChanged(listOf(it.boundsInRoot())) }.consumeGameTouches(),
            )
        }
        if (!state.visible && state.pinned != null && state.mapPreview == null) {
            PinnedAnswer(
                state.pinned, controller, collapsed, onToggle = { collapsed = !collapsed },
                maxHeight = pinnedMaxHeight,
                dragHandle = Modifier.pointerInput(minPinnedX, maxPinnedY) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        pinnedOffset = Offset((pinnedOffset.x + drag.x).coerceIn(minPinnedX, 0f),
                            (pinnedOffset.y + drag.y).coerceIn(0f, maxPinnedY))
                    }
                },
                modifier = Modifier.align(Alignment.TopEnd).offset { IntOffset(pinnedOffset.x.roundToInt(), pinnedOffset.y.roundToInt()) }
                    .width(pinnedWidth).padding(12.dp).onSizeChanged { pinnedHeightPx = it.height }
                    .onGloballyPositioned { onInputBoundsChanged(listOf(it.boundsInRoot())) }.consumeGameTouches(),
            )
        }
        state.mapPreview?.let { map ->
            MapViewer(map, onBack = { controller.showMap(null) },
                modifier = Modifier.fillMaxSize().onGloballyPositioned { onInputBoundsChanged(listOf(it.boundsInRoot())) }.consumeGameTouches())
        }
    }
    state.captureReason?.let { reason ->
        AlertDialog(onDismissRequest = controller::cancel,
            icon = { Icon(Icons.Outlined.Screenshot, contentDescription = null) },
            title = { Text("AIがゲーム画面を見たがっています") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(reason, style = MaterialTheme.typography.bodyMedium)
                    Text("許可すると、いまのゲーム映像を1枚だけAIサーバーへ送り、同じ質問の回答を続けます。チャットやAndroidの画面は含みません。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { PadTextButton({ controller.allowRequestedCapture(onCapture) }) { Text("1枚送って続ける") } },
            dismissButton = { PadTextButton(controller::cancel) { Text("送らずに取り消す") } })
    }
    if (confirmCapture) AlertDialog(onDismissRequest = { confirmCapture = false },
        icon = { Icon(Icons.Outlined.Screenshot, contentDescription = null) },
        title = { Text("ゲーム画面を1枚添付しますか？") },
        text = {
            Text("いまのゲーム映像を1枚だけAIサーバーへ送ります。チャットやAndroidの画面は含みません。この質問にだけ使います。",
                style = MaterialTheme.typography.bodyMedium)
        },
        confirmButton = { PadTextButton({ confirmCapture = false; controller.send(onCapture) }) { Text("添付して送信") } },
        dismissButton = { PadTextButton({ confirmCapture = false; controller.requestCapture(false) }) { Text("画面なしにする") } })
    if (showSettings) ConnectionSettings(state.settings, onDismiss = { showSettings = false }, onSave = { endpoint, token ->
        controller.configure(endpoint, token); showSettings = false
    })
}

@Composable
private fun ChatPanel(
    state: AssistantState,
    controller: AssistantController,
    onSubmit: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier,
) {
    val pal = LocalPalette.current
    Surface(modifier, color = pal.surface, contentColor = pal.onBackground) {
        Row {
            Box(Modifier.fillMaxHeight().width(1.dp).background(pal.line))
            Column(Modifier.fillMaxSize().imePadding()) {
                PanelHeader(state, controller, onSettings)
                HorizontalDivider(color = pal.line)
                val empty = state.messages.isEmpty() && state.pendingId == null
                Notices(state, controller, onSettings, setup = !empty)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (empty) EmptyConversation(state, controller, onSettings)
                    else Conversation(state, controller)
                }
                Composer(state, controller, onSubmit)
            }
        }
    }
}

@Composable
private fun PanelHeader(state: AssistantState, controller: AssistantController, onSettings: () -> Unit) {
    val pal = LocalPalette.current
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(pal.signal.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = pal.signal, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("AIアシスタント", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                modifier = Modifier.semantics { heading() })
            Row(verticalAlignment = Alignment.CenterVertically) {
                val connected = state.settings.configured
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (connected) pal.good else pal.onSurfaceVariant.copy(alpha = 0.6f)))
                Spacer(Modifier.width(6.dp))
                Text(listOf(state.gameName.ifBlank { "ゲーム未識別" }, if (connected) "接続済み" else "未接続").joinToString(" · "),
                    fontSize = 12.sp, color = pal.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box {
            HeaderIcon(Icons.Outlined.MoreVert, "その他の操作") { menu = true }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("接続設定") }, leadingIcon = { Icon(Icons.Outlined.Settings, null) },
                    onClick = { menu = false; onSettings() })
                DropdownMenuItem(text = { Text("画面参照の許可を取り消す") }, leadingIcon = { Icon(Icons.Outlined.HideImage, null) },
                    onClick = { menu = false; controller.revokeCapture() })
            }
        }
        HeaderIcon(Icons.Outlined.Close, "閉じる", controller::close)
    }
}

@Composable
private fun HeaderIcon(icon: ImageVector, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.controllerConfirm(onClick = onClick).focusGlide(CircleShape)) {
        Icon(icon, contentDescription = description, tint = LocalPalette.current.onSurfaceVariant)
    }
}

@Composable
private fun Notices(state: AssistantState, controller: AssistantController, onSettings: () -> Unit, setup: Boolean) {
    val pal = LocalPalette.current
    if (state.unresolvedId == null && (state.settings.configured || !setup) && state.error == null) return
    Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            state.unresolvedId != null -> Notice(Icons.Outlined.WarningAmber, pal.warning, "回答が届いたか分かりません",
                "自動では送り直しません。状態を確認するか、取り消してください。") {
                PadTextButton(controller::reconcile) { Text("状態を確認") }
                PadTextButton(controller::cancel) { Text("取り消す") }
            }
            setup && !state.settings.configured -> SetupNotice(onSettings)
        }
        state.error?.let { Notice(Icons.Outlined.ErrorOutline, pal.error, null, it) }
    }
}

@Composable
private fun SetupNotice(onSettings: () -> Unit) =
    Notice(Icons.Outlined.LinkOff, LocalPalette.current.signal, "AIサーバーに未接続", "接続先とトークンを設定すると質問できます。") {
        PadTextButton(onSettings) { Text("接続を設定") }
    }

@Composable
private fun Notice(icon: ImageVector, tone: Color, title: String?, body: String, actions: (@Composable RowScope.() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().clip(ControlShape).background(tone.copy(alpha = 0.12f))
        .border(1.dp, tone.copy(alpha = 0.35f), ControlShape).padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = if (actions == null) 10.dp else 2.dp)) {
        Icon(icon, contentDescription = null, tint = tone, modifier = Modifier.padding(top = 1.dp).size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            title?.let { Text(it, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
            Text(body, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f))
            actions?.let { Row(Modifier.offset(x = (-12).dp), content = it) }
        }
    }
}

@Composable
private fun EmptyConversation(state: AssistantState, controller: AssistantController, onSettings: () -> Unit) {
    val pal = LocalPalette.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!state.settings.configured) SetupNotice(onSettings)
        Spacer(Modifier.height(4.dp))
        Text(if (state.gameName.isBlank()) "プレイ中のゲームについて質問できます" else "${state.gameName} について質問できます",
            fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text("攻略やアイテムの場所など。画面とWeb検索は、下で選んだときだけ使います。",
            fontSize = 13.sp, color = pal.onSurfaceVariant)
        val enabled = state.pendingId == null && state.unresolvedId == null
        suggestions.forEach { text ->
            val pick = { controller.updateDraft(text) }
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).border(1.dp, pal.line2, ControlShape)
                .focusRow(ControlShape, enabled = enabled, onClick = pick).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.ChatBubbleOutline, contentDescription = null, tint = pal.signal, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(10.dp))
                Text(text, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun Conversation(state: AssistantState, controller: AssistantController) {
    val listState = rememberLazyListState()
    val tail = state.messages.size + if (state.pendingId != null) 1 else 0
    LaunchedEffect(tail) { if (tail > 0) listState.animateScrollToItem(tail - 1) }
    LazyColumn(Modifier.fillMaxSize(), state = listState,
        verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)) {
        items(state.messages) { message ->
            if (message.role == "user") UserBubble(message.content) else AnswerBubble(message, controller)
        }
        if (state.pendingId != null) item { PendingBubble(state.status) }
    }
}

@Composable
private fun UserBubble(text: String) {
    val pal = LocalPalette.current
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(text, fontSize = 14.sp, modifier = Modifier.fillMaxWidth(0.85f).wrapContentWidth(Alignment.End)
            .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp)).background(pal.signal.copy(alpha = 0.2f))
            .padding(horizontal = 12.dp, vertical = 8.dp))
    }
}

@Composable
private fun AnswerBubble(message: AssistantMessage, controller: AssistantController) {
    val pal = LocalPalette.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp)).background(pal.surfaceVariant)
        .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = if (message.reply == null) 10.dp else 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = pal.signal, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text("AI", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = pal.onSurfaceVariant)
        }
        Spacer(Modifier.height(4.dp))
        Text(message.content, fontSize = 14.sp, lineHeight = 21.sp)
        message.reply?.let { reply ->
            Sources(reply.sources)
            Row(Modifier.offset(x = (-8).dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ActionChip(Icons.Outlined.PushPin, "回答を固定") { controller.pin(reply) }
                reply.map?.let { map -> ActionChip(Icons.Outlined.Map, "地図を開く") { controller.showMap(map) } }
            }
        }
    }
}

@Composable
private fun PendingBubble(status: String) {
    val pal = LocalPalette.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp)).background(pal.surfaceVariant)
        .padding(horizontal = 12.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), color = pal.signal, strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(status, fontSize = 13.sp, color = pal.onSurfaceVariant, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Sources(sources: List<AssistantSource>) {
    if (sources.isEmpty()) return
    val pal = LocalPalette.current
    Spacer(Modifier.height(8.dp))
    Text("出典", fontSize = 12.sp, color = pal.onSurfaceVariant)
    sources.forEachIndexed { index, source -> SourceLink("${index + 1}. ${source.title.ifBlank { "出典を見る" }}", source.url) }
}

@Composable
private fun SourceLink(title: String, url: String, modifier: Modifier = Modifier) {
    val handler = LocalUriHandler.current
    val pal = LocalPalette.current
    val open = { if (https(url)) runCatching { handler.openUri(url) }; Unit }
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp).focusRow(RoundedCornerShape(8.dp), enabled = https(url), onClick = open)
        .padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 13.sp, color = pal.signal, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (https(url)) Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, tint = pal.signal,
            modifier = Modifier.padding(start = 6.dp).size(14.dp))
    }
}

@Composable
private fun ActionChip(icon: ImageVector, label: String, onClick: () -> Unit) {
    TextButton(onClick, modifier = Modifier.controllerConfirm(onClick = onClick), contentPadding = PaddingValues(horizontal = 8.dp)) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 13.sp)
    }
}

@Composable
private fun Composer(state: AssistantState, controller: AssistantController, onSubmit: () -> Unit) {
    val pal = LocalPalette.current
    val busy = state.pendingId != null || state.unresolvedId != null
    val canSend = !busy && state.draft.isNotBlank()
    Column(Modifier.fillMaxWidth().background(pal.surface)) {
        HorizontalDivider(color = pal.line)
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToggleChip(Icons.Outlined.TravelExplore, "Web検索", state.allowSearch, enabled = !busy) { controller.setSearch(!state.allowSearch) }
            ToggleChip(Icons.Outlined.AddPhotoAlternate, "画面を添付", state.captureRequested, enabled = !busy) { controller.requestCapture(!state.captureRequested) }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(state.draft, controller::updateDraft, Modifier.weight(1f),
                placeholder = { Text("ゲームについて質問…") }, maxLines = 4, enabled = !busy, shape = ControlShape,
                textStyle = MaterialTheme.typography.bodyMedium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSend) onSubmit() }),
                colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = pal.line2, focusedBorderColor = pal.signal))
            Spacer(Modifier.width(8.dp))
            if (state.pendingId != null) {
                FilledTonalIconButton(onClick = controller::cancel, modifier = Modifier.size(52.dp)
                    .controllerConfirm(onClick = controller::cancel).focusGlide(CircleShape),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = pal.surfaceVariant, contentColor = pal.onBackground)) {
                    Icon(Icons.Outlined.Stop, contentDescription = "回答を取り消す")
                }
            } else {
                FilledIconButton(onClick = onSubmit, enabled = canSend, modifier = Modifier.size(52.dp)
                    .controllerConfirm(enabled = canSend, onClick = onSubmit).focusGlide(CircleShape),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = pal.primary, contentColor = pal.onPrimary)) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "送信")
                }
            }
        }
    }
}

@Composable
private fun ToggleChip(icon: ImageVector, label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val pal = LocalPalette.current
    FilterChip(selected = selected, onClick = onClick, enabled = enabled,
        label = { Text(label, fontSize = 13.sp) },
        leadingIcon = { Icon(if (selected) Icons.Outlined.Check else icon, contentDescription = null, modifier = Modifier.size(16.dp)) },
        shape = RoundedCornerShape(10.dp),
        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = pal.signal.copy(alpha = 0.2f),
            selectedLabelColor = MaterialTheme.colorScheme.onSurface, selectedLeadingIconColor = pal.signal),
        modifier = Modifier.heightIn(min = 36.dp).controllerConfirm(enabled = enabled, onClick = onClick).focusGlide(RoundedCornerShape(10.dp)))
}

@Composable
private fun PinnedAnswer(
    reply: AssistantReply,
    controller: AssistantController,
    collapsed: Boolean,
    onToggle: () -> Unit,
    maxHeight: Dp,
    dragHandle: Modifier,
    modifier: Modifier,
) {
    val pal = LocalPalette.current
    Surface(modifier, shape = CardShape, color = pal.surface.copy(alpha = 0.95f), contentColor = pal.onBackground, border = BorderStroke(1.dp, pal.line2), shadowElevation = 8.dp) {
        Column(Modifier.heightIn(max = maxHeight)) {
            Row(dragHandle.fillMaxWidth().padding(start = 8.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.DragIndicator, contentDescription = null, tint = pal.onSurfaceVariant, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Icon(Icons.Outlined.PushPin, contentDescription = null, tint = pal.signal, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("固定した回答", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                HeaderIcon(if (collapsed) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess, if (collapsed) "回答を開く" else "回答を畳む", onToggle)
                HeaderIcon(Icons.AutoMirrored.Outlined.Chat, "チャットへ", controller::open)
                HeaderIcon(Icons.Outlined.Close, "固定を解除") { controller.pin(null) }
            }
            AnimatedVisibility(!collapsed) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 14.dp, end = 14.dp, bottom = 8.dp)) {
                    Text(reply.answer, fontSize = 13.sp, lineHeight = 19.sp, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    Sources(reply.sources)
                    reply.map?.let { map -> Row(Modifier.offset(x = (-8).dp)) { ActionChip(Icons.Outlined.Map, "地図を開く") { controller.showMap(map) } } }
                }
            }
        }
    }
}

private class PinKind(val label: String, val color: Color)

private fun pinKind(kind: String) = when (kind) {
    "listed" -> PinKind("出典記載", Color(0xFF55D9A1))
    "candidate" -> PinKind("候補", Color(0xFF7CB9FF))
    else -> PinKind("推定", Color(0xFFFFC857))
}

@Composable
private fun MapViewer(map: AssistantMap, onBack: () -> Unit, modifier: Modifier) {
    val pal = LocalPalette.current
    Surface(modifier, color = pal.background, contentColor = pal.onBackground) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                HeaderIcon(Icons.AutoMirrored.Outlined.ArrowBack, "戻る", onBack)
                Spacer(Modifier.width(4.dp))
                Column(Modifier.weight(1f)) {
                    Text(map.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() })
                    Text("元の地図に、根拠のある地点だけを重ねています。経路や現在地の正確さは保証しません。",
                        fontSize = 12.sp, color = pal.onSurfaceVariant, maxLines = 2)
                }
            }
            HorizontalDivider(color = pal.line)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val areaWidth = maxWidth
                val areaHeight = maxHeight
                if (areaWidth > areaHeight) Row(Modifier.fillMaxSize()) {
                    MapImage(map, Modifier.weight(1f).fillMaxHeight().padding(12.dp))
                    Box(Modifier.fillMaxHeight().width(1.dp).background(pal.line))
                    PinList(map, Modifier.width(minOf(300.dp, areaWidth * 0.36f)).fillMaxHeight())
                } else Column(Modifier.fillMaxSize()) {
                    MapImage(map, Modifier.weight(1f).fillMaxWidth().padding(12.dp))
                    HorizontalDivider(color = pal.line)
                    PinList(map, Modifier.fillMaxWidth().heightIn(max = areaHeight * 0.4f))
                }
            }
        }
    }
}

@Composable
private fun MapImage(map: AssistantMap, modifier: Modifier) {
    val pal = LocalPalette.current
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val mapRatio = map.width.toFloat() / map.height
        val imageWidth = minOf(maxWidth, maxHeight * mapRatio)
        val labelPaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK
            textAlign = android.graphics.Paint.Align.CENTER
            isFakeBoldText = true
        } }
        Box(Modifier.width(imageWidth).height(imageWidth / mapRatio).clip(ControlShape).background(pal.surfaceVariant)) {
            var imageFailed by remember(map.imageUrl) { mutableStateOf(false) }
            var imageLoaded by remember(map.imageUrl) { mutableStateOf(false) }
            AsyncImage(model = map.imageUrl, contentDescription = map.title, contentScale = ContentScale.Fit,
                onSuccess = { imageLoaded = true }, onError = { imageFailed = true; imageLoaded = false }, modifier = Modifier.fillMaxSize())
            if (imageFailed) Column(Modifier.align(Alignment.Center).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Outlined.BrokenImage, contentDescription = null, tint = pal.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text("元の地図を表示できません。接続と出典を確認してください。", fontSize = 13.sp, color = pal.onSurfaceVariant)
            }
            else if (!imageLoaded) CircularProgressIndicator(Modifier.align(Alignment.Center), color = pal.signal)
            else Canvas(Modifier.fillMaxSize()) {
                labelPaint.textSize = 12.dp.toPx()
                map.pins.forEachIndexed { index, pin ->
                    val center = Offset(pin.x * size.width, pin.y * size.height)
                    drawCircle(Color.Black.copy(alpha = 0.45f), 13.dp.toPx(), center)
                    drawCircle(pinKind(pin.kind).color, 11.dp.toPx(), center)
                    drawCircle(Color.White, 11.dp.toPx(), center, style = Stroke(1.5.dp.toPx()))
                    drawContext.canvas.nativeCanvas.drawText("${index + 1}", center.x, center.y + 4.dp.toPx(), labelPaint)
                }
            }
        }
    }
}

@Composable
private fun PinList(map: AssistantMap, modifier: Modifier) {
    val pal = LocalPalette.current
    Column(modifier.verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) {
            listOf("listed", "candidate", "estimated").forEach { kind ->
                val k = pinKind(kind)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(k.color))
                    Spacer(Modifier.width(4.dp))
                    Text(k.label, fontSize = 12.sp, color = pal.onSurfaceVariant)
                }
            }
        }
        val handler = LocalUriHandler.current
        map.pins.forEachIndexed { index, pin ->
            val k = pinKind(pin.kind)
            val open = { if (https(pin.sourceUrl)) runCatching { handler.openUri(pin.sourceUrl) }; Unit }
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).focusRow(RoundedCornerShape(8.dp), enabled = https(pin.sourceUrl), onClick = open)
                .padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(24.dp).clip(CircleShape).background(k.color), contentAlignment = Alignment.Center) {
                    Text("${index + 1}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(pin.label, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(k.label, fontSize = 12.sp, color = pal.onSurfaceVariant)
                }
                if (https(pin.sourceUrl)) Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, tint = pal.signal,
                    modifier = Modifier.size(16.dp))
            }
        }
        if (https(map.sourceUrl)) {
            HorizontalDivider(color = pal.line, modifier = Modifier.padding(vertical = 4.dp))
            SourceLink("地図の出典", map.sourceUrl)
        }
    }
}

@Composable
private fun ConnectionSettings(settings: AssistantSettings, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    val pal = LocalPalette.current
    var endpoint by remember { mutableStateOf(settings.endpoint) }
    var token by remember { mutableStateOf(settings.token) }
    var reveal by remember { mutableStateOf(false) }
    val endpointInvalid = endpoint.isNotBlank() && !endpoint.trim().startsWith("https://")
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(20.dp), color = pal.surface, contentColor = pal.onBackground) {
            Column(Modifier.widthIn(max = 480.dp).heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("AIサーバーの接続設定", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                Text("別のPCで動かすAgent SDKサーバーへHTTPSで接続します。トークンはアプリのメモリにだけ置き、保存しても自動では通信しません。",
                    fontSize = 13.sp, color = pal.onSurfaceVariant)
                OutlinedTextField(endpoint, { endpoint = it }, Modifier.fillMaxWidth(), label = { Text("接続先URL") },
                    placeholder = { Text("https://server.example") }, singleLine = true, isError = endpointInvalid,
                    supportingText = if (endpointInvalid) ({ Text("https:// で始まるURLを入力してください") }) else null)
                OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("接続トークン") }, singleLine = true,
                    visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton({ reveal = !reveal }) {
                            Icon(if (reveal) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (reveal) "トークンを隠す" else "トークンを表示")
                        }
                    })
                Text("地図は、PC側の登録ツールでゲームID・地域・元地図URL・出典・画像寸法を登録したものだけを使います。手順は tools/assistant/README.md にあります。",
                    fontSize = 12.sp, color = pal.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    PadTextButton(onDismiss) { Text("キャンセル") }
                    val save = { onSave(endpoint, token) }
                    Button(onClick = save, modifier = Modifier.controllerConfirm(onClick = save),
                        colors = ButtonDefaults.buttonColors(containerColor = pal.primary, contentColor = pal.onPrimary)) { Text("保存") }
                }
            }
        }
    }
}

/** The in-game entry point to the assistant, drawn over the game while the chat is closed. */
@Composable
fun AssistantLauncherButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    Surface(onClick = onClick, shape = CircleShape, color = Color.Black.copy(alpha = 0.55f), contentColor = Color.White,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
        modifier = modifier.heightIn(min = 40.dp).semantics { contentDescription = "AIアシスタントを開く" }
            .controllerConfirm(onClick = onClick).focusGlide(CircleShape)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = pal.signal, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("AI", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun Modifier.consumeGameTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent() }
}
