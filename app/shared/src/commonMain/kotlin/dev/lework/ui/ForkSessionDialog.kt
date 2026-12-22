package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.platform.copyTextToClipboard
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.SessionForkMemorySource
import dev.lework.protocol.SessionForkStrategy
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.ForkSessionPanel
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ForkSessionDialog(
    store: ConsoleStore,
    state: ConsoleUiState,
) {
    val controller = store.sessionFork
    val panel = controller.panel.collectAsState().value ?: return
    val dismiss: () -> Unit = {
        val busyCreating = (panel as? ForkSessionPanel.Ready)?.creating == true
        if (!busyCreating) controller.dismiss()
    }
    ModalEscapeEffect(onDismiss = dismiss)

    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .then(
                    if (panel is ForkSessionPanel.Ready) Modifier.heightIn(max = 760.dp)
                    else Modifier,
                )
                .dialogEscapeDismiss(dismiss)
                .testTag("fork_session_dialog"),
            color = Everforest.Bg0,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Everforest.BgBlue.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.35f)),
                    ) {
                        Box(
                            modifier = Modifier.size(34.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AccountTree,
                                contentDescription = null,
                                tint = Everforest.Aqua,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "分叉新会话",
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldFg,
                        )
                        val hostLabel = state.hostDisplayNameFor(panel.hostId)?.takeIf {
                            state.isMultiHostActive && it.isNotBlank()
                        }
                        Text(
                            text = buildString {
                                append("源会话：")
                                append(panel.sourceTitle)
                                if (hostLabel != null) {
                                    append(" · ")
                                    append(hostLabel)
                                }
                            },
                            fontSize = 12.sp,
                            color = Everforest.Grey2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = dismiss,
                        enabled = (panel as? ForkSessionPanel.Ready)?.creating != true,
                        modifier = Modifier.size(32.dp).testTag("fork_dialog_close"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                when (panel) {
                    is ForkSessionPanel.Loading -> ForkLoadingView(panel)
                    is ForkSessionPanel.Error -> ForkErrorView(
                        message = panel.message,
                        onRetry = controller::retry,
                        onDismiss = dismiss,
                    )
                    is ForkSessionPanel.Ready -> ForkReadyContent(
                        panel = panel,
                        state = state,
                        onRegenerate = controller::regenerate,
                        onSubmit = controller::submit,
                        onDismiss = dismiss,
                    )
                }
            }
        }
    }
}

@Composable
private fun ForkLoadingView(panel: ForkSessionPanel.Loading) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = Modifier.fillMaxWidth().testTag("fork_dialog_loading"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = Everforest.Aqua,
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "正在提炼并压缩当前会话记忆…",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Fg,
                )
                Text(
                    text = if (panel.focus.isNotBlank()) {
                        "将围绕「${panel.focus}」提取关键结论、变更文件与待办事项"
                    } else {
                        "正在提炼核心目标、关键决策、涉及文件与未决问题"
                    },
                    fontSize = 12.sp,
                    color = Everforest.Grey2,
                )
            }
        }
    }
}

@Composable
private fun ForkErrorView(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Everforest.BgRed.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth().testTag("fork_dialog_error"),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = Everforest.Red,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = message,
                    fontSize = 13.sp,
                    color = Everforest.Fg,
                    lineHeight = 19.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = Everforest.Grey2)
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Everforest.Green,
                    contentColor = Everforest.Bg0,
                ),
                modifier = Modifier.testTag("fork_dialog_retry"),
            ) {
                Text("重试", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ColumnScope.ForkReadyContent(
    panel: ForkSessionPanel.Ready,
    state: ConsoleUiState,
    onRegenerate: (focus: String) -> Unit,
    onSubmit: (
        strategy: SessionForkStrategy,
        title: String?,
        memory: String?,
        focus: String?,
        engineId: String?,
        initialPrompt: String?,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val preview = panel.preview
    val scope = rememberCoroutineScope()

    var strategy by remember(panel.sessionId) { mutableStateOf(SessionForkStrategy.MEMORY) }
    var focusField by remember(panel.sessionId) { mutableStateOf(TextFieldValue(panel.focus)) }
    var memoryField by remember(panel.sessionId) { mutableStateOf(TextFieldValue(preview.memory)) }
    var titleField by remember(panel.sessionId) { mutableStateOf(TextFieldValue(preview.suggestedTitle)) }
    var titleEditedByUser by remember(panel.sessionId) { mutableStateOf(false) }
    var selectedEngineId by remember(panel.sessionId) { mutableStateOf(panel.sourceEngineId) }
    var sendFocusImmediately by remember(panel.sessionId) { mutableStateOf(false) }
    var copiedMemory by remember(panel.sessionId) { mutableStateOf(false) }

    // Sync refreshed memory and suggested title after user triggers "重新提炼".
    LaunchedEffect(preview) {
        memoryField = TextFieldValue(preview.memory)
        if (!titleEditedByUser) {
            val defaultTitle = if (strategy == SessionForkStrategy.NATIVE) {
                buildNativeForkTitle(panel.sourceTitle)
            } else {
                preview.suggestedTitle
            }
            titleField = TextFieldValue(defaultTitle)
        }
    }

    val availableTargetEngines: List<EngineInfo> = remember(state, panel.hostId, panel.sourceEngineId) {
        val all = state.enginesForHost(panel.hostId).filter { it.status.ready || it.id == panel.sourceEngineId }
        if (state.isFamilyMemberRole) {
            all.filter { it.isPlugin == true || it.id == panel.sourceEngineId }
        } else {
            all
        }
    }

    val busy = panel.creating || panel.regenerating
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .weight(1f, fill = false)
            .verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Strategy toggle: ONLY shown when engine natively supports full-history fork (UX Principle #2).
        if (preview.nativeForkSupported) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Everforest.Bg1)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StrategyChip(
                    selected = strategy == SessionForkStrategy.MEMORY,
                    label = "压缩记忆后新建",
                    subtitle = "轻装新上下文",
                    enabled = !busy,
                    testTag = "fork_strategy_memory",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        strategy = SessionForkStrategy.MEMORY
                        if (!titleEditedByUser) {
                            titleField = TextFieldValue(preview.suggestedTitle)
                        }
                    },
                )
                StrategyChip(
                    selected = strategy == SessionForkStrategy.NATIVE,
                    label = "保留完整原历史",
                    subtitle = "引擎原生分支",
                    enabled = !busy,
                    testTag = "fork_strategy_native",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        strategy = SessionForkStrategy.NATIVE
                        selectedEngineId = panel.sourceEngineId
                        if (!titleEditedByUser) {
                            titleField = TextFieldValue(buildNativeForkTitle(panel.sourceTitle))
                        }
                    },
                )
            }
        } else {
            Text(
                text = "提炼原会话的核心结论、涉及文件与待办事项，携带精简记忆开启干净的新上下文窗口。",
                fontSize = 12.5.sp,
                color = Everforest.Grey2,
                lineHeight = 18.sp,
            )
        }

        if (strategy == SessionForkStrategy.MEMORY) {
            // Focus / goal steering row
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "侧重方向 / 下一步目标（可选）",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Grey2,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg3),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 11.dp, vertical = 9.dp),
                        ) {
                            if (focusField.text.isEmpty()) {
                                Text(
                                    text = "如：聚焦修复断连问题，忽略早期调研讨论",
                                    fontSize = 12.5.sp,
                                    color = Everforest.Grey0,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = focusField,
                                onValueChange = { if (!busy) focusField = it },
                                singleLine = true,
                                enabled = !busy,
                                textStyle = TextStyle(
                                    color = Everforest.Fg,
                                    fontSize = 12.5.sp,
                                ),
                                cursorBrush = SolidColor(Everforest.Aqua),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("fork_focus_input")
                                    .onPreviewKeyEvent { ev ->
                                        if (
                                            ev.type == KeyEventType.KeyDown &&
                                            ev.key == Key.Enter &&
                                            focusField.composition == null &&
                                            !busy
                                        ) {
                                            onRegenerate(focusField.text)
                                            true
                                        } else {
                                            false
                                        }
                                    },
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = { onRegenerate(focusField.text) },
                        enabled = !busy,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.45f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.height(36.dp).testTag("fork_regenerate_btn"),
                    ) {
                        if (panel.regenerating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 1.8.dp,
                                color = Everforest.Aqua,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("提炼中…", fontSize = 12.sp, color = Everforest.Aqua)
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = Everforest.Aqua,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("重新提炼", fontSize = 12.sp, color = Everforest.Aqua)
                        }
                    }
                }
            }

            // Compressed memory editor section
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "压缩后的上下文记忆（可编辑）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Grey2,
                    )
                    Spacer(Modifier.weight(1f))
                    val statsText = formatCompressionStats(
                        sourceMessages = preview.sourceMessageCount,
                        sourceChars = preview.sourceCharCount,
                        compressedChars = memoryField.text.length,
                    )
                    if (statsText != null) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.Bg2,
                        ) {
                            Text(
                                text = statsText,
                                fontSize = 11.sp,
                                color = Everforest.Aqua,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (preview.source == SessionForkMemorySource.LLM) {
                            Everforest.BgGreen
                        } else {
                            Everforest.Bg2
                        },
                    ) {
                        Text(
                            text = if (preview.source == SessionForkMemorySource.LLM) {
                                "AI 提炼"
                            } else {
                                "结构化提炼"
                            },
                            fontSize = 11.sp,
                            color = if (preview.source == SessionForkMemorySource.LLM) {
                                Everforest.CodeGreen
                            } else {
                                Everforest.Grey2
                            },
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    if (memoryField.text.isNotBlank()) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    if (copyTextToClipboard(memoryField.text)) {
                                        copiedMemory = true
                                        scope.launch {
                                            delay(1600)
                                            copiedMemory = false
                                        }
                                    }
                                }
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                                .testTag("fork_copy_memory_btn"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = if (copiedMemory) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                contentDescription = "复制记忆",
                                tint = if (copiedMemory) Everforest.CodeGreen else Everforest.Grey2,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = if (copiedMemory) "已复制" else "复制",
                                fontSize = 11.sp,
                                color = if (copiedMemory) Everforest.CodeGreen else Everforest.Grey2,
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Everforest.Bg1,
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 260.dp),
                ) {
                    val editorScroll = rememberScrollState()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(editorScroll)
                            .padding(12.dp),
                    ) {
                        if (memoryField.text.isEmpty()) {
                            Text(
                                text = "当前会话暂无可压缩的历史消息；你可以直接写下希望新会话记住的背景与约束，或点击创建开启干净新会话。",
                                fontSize = 12.5.sp,
                                color = Everforest.Grey0,
                                lineHeight = 19.sp,
                            )
                        }
                        BasicTextField(
                            value = memoryField,
                            onValueChange = { if (!busy) memoryField = it },
                            enabled = !busy,
                            textStyle = TextStyle(
                                color = Everforest.Fg,
                                fontSize = 12.5.sp,
                                lineHeight = 19.sp,
                                fontFamily = FontFamily.Default,
                            ),
                            cursorBrush = SolidColor(Everforest.Aqua),
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 136.dp)
                                .testTag("fork_memory_editor"),
                        )
                    }
                }
            }

            // Touched files anchor strip (only when non-empty)
            if (preview.touchedFiles.isNotEmpty()) {
                val visibleFiles = preview.touchedFiles.take(6)
                val extraCount = (preview.touchedFiles.size - visibleFiles.size).coerceAtLeast(0)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "保留文件锚点：",
                        fontSize = 11.5.sp,
                        color = Everforest.Grey1,
                    )
                    for (file in visibleFiles) {
                        val fileName = file.substringAfterLast('/')
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.Bg2,
                        ) {
                            Text(
                                text = fileName,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.Grey2,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (extraCount > 0) {
                        Text(
                            text = "+$extraCount",
                            fontSize = 11.sp,
                            color = Everforest.Grey1,
                        )
                    }
                }
            }

            // Target engine selector (only shown when >1 ready engines available — UX Principle #2)
            if (availableTargetEngines.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "目标引擎",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Grey2,
                        )
                        if (selectedEngineId != panel.sourceEngineId) {
                            Text(
                                text = "· 跨引擎接续（${shortEngineLabel(panel.sourceEngineId)} → ${shortEngineLabel(selectedEngineId)}）",
                                fontSize = 11.5.sp,
                                color = Everforest.Aqua,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (eng in availableTargetEngines) {
                            val selected = eng.id == selectedEngineId
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (selected) Everforest.BgGreen else Everforest.Bg1,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) Everforest.CodeGreen.copy(alpha = 0.65f) else Everforest.Bg3,
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = !busy) { selectedEngineId = eng.id }
                                    .testTag("fork_target_engine_${eng.id}"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    EngineGlyphIcon(engineId = eng.id, size = 14.dp)
                                    Text(
                                        text = eng.displayName.ifBlank { shortEngineLabel(eng.id) },
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) Everforest.BoldFg else Everforest.Grey2,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Native full-history fork explanation card
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AccountTree,
                        contentDescription = null,
                        tint = Everforest.BoldGold,
                        modifier = Modifier.size(18.dp).padding(top = 1.dp),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "原样克隆完整历史分支",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Fg,
                        )
                        Text(
                            text = "将在 ${shortEngineLabel(panel.sourceEngineId)} 内直接创建包含全部对话上下文的原生分支；原会话记录完全保留，适合并行试错。",
                            fontSize = 12.sp,
                            color = Everforest.Grey2,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }
        }

        // New session title input
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "新会话标题",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.Grey2,
            )
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                ) {
                    if (titleField.text.isEmpty()) {
                        Text(
                            text = preview.suggestedTitle,
                            fontSize = 12.5.sp,
                            color = Everforest.Grey0,
                        )
                    }
                    BasicTextField(
                        value = titleField,
                        onValueChange = {
                            if (!busy) {
                                titleField = it
                                titleEditedByUser = true
                            }
                        },
                        singleLine = true,
                        enabled = !busy,
                        textStyle = TextStyle(
                            color = Everforest.Fg,
                            fontSize = 12.5.sp,
                        ),
                        cursorBrush = SolidColor(Everforest.Aqua),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("fork_title_input"),
                    )
                }
            }
        }

        // Optional immediate-send checkbox (only shown when memory mode + focus entered — UX #2)
        if (strategy == SessionForkStrategy.MEMORY && focusField.text.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !busy) { sendFocusImmediately = !sendFocusImmediately }
                    .padding(vertical = 2.dp)
                    .testTag("fork_send_immediately_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Checkbox(
                    checked = sendFocusImmediately,
                    onCheckedChange = if (!busy) { { sendFocusImmediately = it } } else null,
                    modifier = Modifier.size(20.dp),
                    colors = CheckboxDefaults.colors(
                        checkedColor = Everforest.Green,
                        checkmarkColor = Everforest.Bg0,
                        uncheckedColor = Everforest.Grey1,
                    ),
                )
                Text(
                    text = "创建后立即以「侧重方向」发起首轮对话",
                    fontSize = 12.sp,
                    color = Everforest.Fg,
                )
            }
        }

        // Inline submission error (never wipes user's edited memory)
        panel.errorMessage?.let { err ->
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Everforest.BgRed.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth().testTag("fork_inline_error"),
            ) {
                Text(
                    text = err,
                    fontSize = 12.sp,
                    color = Everforest.Fg,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }

    HorizontalDivider(color = Everforest.Bg2)

    // Action bar
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End,
    ) {
        TextButton(
            onClick = onDismiss,
            enabled = !panel.creating,
            modifier = Modifier.testTag("fork_cancel_btn"),
        ) {
            Text("取消", color = Everforest.Grey2)
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = {
                val cleanFocus = focusField.text.trim().takeIf { it.isNotEmpty() }
                onSubmit(
                    strategy,
                    titleField.text.trim().takeIf { it.isNotEmpty() },
                    if (strategy == SessionForkStrategy.MEMORY) memoryField.text else null,
                    cleanFocus,
                    selectedEngineId,
                    if (strategy == SessionForkStrategy.MEMORY && sendFocusImmediately) cleanFocus else null,
                )
            },
            enabled = !busy,
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Everforest.Green,
                contentColor = Everforest.Bg0,
            ),
            modifier = Modifier.testTag("fork_confirm_btn"),
        ) {
            if (panel.creating) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = Everforest.Bg0,
                )
                Spacer(Modifier.width(6.dp))
                Text("正在创建…", fontWeight = FontWeight.SemiBold)
            } else {
                Icon(
                    imageVector = Icons.Rounded.AccountTree,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (strategy == SessionForkStrategy.MEMORY) {
                        "创建新会话"
                    } else {
                        "创建完整分支"
                    },
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun StrategyChip(
    selected: Boolean,
    label: String,
    subtitle: String,
    enabled: Boolean,
    testTag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) Everforest.Bg2 else Everforest.Bg1,
        border = if (selected) BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.55f)) else null,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(testTag),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) Everforest.BoldFg else Everforest.Grey2,
            )
            Text(
                text = subtitle,
                fontSize = 10.5.sp,
                color = if (selected) Everforest.Aqua else Everforest.Grey0,
            )
        }
    }
}

private fun buildNativeForkTitle(sourceTitle: String): String {
    val clean = sourceTitle
        .replace(Regex("""\s*(?:（(?:分支|续|记忆分叉)）|\((?:Fork|Branch)\))\s*$""", RegexOption.IGNORE_CASE), "")
        .trim()
        .ifEmpty { "新会话" }
    return "$clean（分支）"
}

internal fun formatCompressionStats(
    sourceMessages: Int,
    sourceChars: Int,
    compressedChars: Int,
): String? {
    if (sourceMessages <= 0 && compressedChars <= 0) return null
    val parts = mutableListOf<String>()
    if (sourceMessages > 0) {
        parts.add("${sourceMessages} 条对话")
    }
    if (compressedChars > 0) {
        parts.add("约 ${formatCompactCharCount(compressedChars)}")
    }
    if (sourceChars > compressedChars && sourceChars >= 200 && compressedChars > 0) {
        val ratio = (((sourceChars - compressedChars).toDouble() / sourceChars.toDouble()) * 100.0)
            .roundToInt()
            .coerceIn(1, 99)
        parts.add("压缩 $ratio%")
    }
    return parts.joinToString(" · ").takeIf { it.isNotEmpty() }
}

private fun formatCompactCharCount(chars: Int): String =
    if (chars >= 1000) {
        val tenths = ((chars / 100.0).roundToInt())
        val whole = tenths / 10
        val frac = tenths % 10
        if (frac == 0) "${whole}k 字" else "${whole}.${frac}k 字"
    } else {
        "${chars} 字"
    }
