package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.MAX_ATTACHED_FILES
import dev.lework.platform.canPickFiles
import dev.lework.platform.canPickImages
import dev.lework.protocol.SessionForkStrategy
import dev.lework.protocol.SessionMode
import dev.lework.protocol.SessionState
import dev.lework.protocol.TopicIntent
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.externalProviderLabel
import dev.lework.ui.*

internal fun insertNewlineAtSelection(current: TextFieldValue): TextFieldValue {
    val start = current.selection.min.coerceIn(0, current.text.length)
    val end = current.selection.max.coerceIn(start, current.text.length)
    val nextText = buildString(current.text.length - (end - start) + 1) {
        append(current.text, 0, start)
        append('\n')
        append(current.text, end, current.text.length)
    }
    return TextFieldValue(text = nextText, selection = TextRange(start + 1))
}

@Composable
internal fun DesktopComposer(
    state: ConsoleUiState,
    lastTurnCancelled: Boolean = state.activeTranscript.endsWithCancelledTurn,
    draftKey: String = "",
    composerFocusRequester: FocusRequester = remember { FocusRequester() },
    text: String,
    onTextChange: (String) -> Unit,
    onOpenWorkspaceDialog: () -> Unit,
    onSwitchDraftTargetHost: (String) -> Unit = {},
    onOpenModelPicker: () -> Unit,
    onSelectMode: (SessionMode) -> Unit,
    onRestartWithMode: ((SessionMode) -> Unit)? = null,
    onSend: () -> Unit,
    onCancel: () -> Unit,
    onClearQueuedPrompts: () -> Unit = {},
    onSendFirstQueuedNow: () -> Unit = {},
    onPickImage: () -> Unit,
    onPickFiles: () -> Unit = {},
    onPasteClipboardImages: () -> Boolean = { false },
    onRemoveImage: (Int) -> Unit,
    onRemoveFile: (Int) -> Unit = {},
    onSelectMentionFile: (String) -> Unit,
    onDismissMention: () -> Unit,
    onSelectSlashCommand: (ResolvedSlashCommand) -> Unit = {},
    onToggleTurnGrant: (String) -> Unit = {},
    onUpdateTurnGrantSelections: (String, List<String>) -> Unit = { _, _ -> },
    onOpenForkParent: () -> Unit = {},
    onClearForkOrigin: () -> Unit = {},
    onToggleForkStrategy: (SessionForkStrategy) -> Unit = {},
    onPreviewForkMemory: () -> Unit = {},
    onSelectDraftTopicIntent: (TopicIntent) -> Unit = {},
    onToggleDraftTopicIncludeContext: (Boolean) -> Unit = {},
    onOpenDraftTopicInspector: () -> Unit = {},
    onClearDraftTopicBinding: () -> Unit = {},
    onOpenPendingTopicSyncInspector: () -> Unit = {},
    onClearPendingTopicSync: () -> Unit = {},
    onApplyTopicChanges: () -> Unit = {},
    onDismissTopicChanges: () -> Unit = {},
) {
    val activeSess = state.activeSession?.takeIf { it.id == state.activeSessionId }
    val isSessionRunning = activeSess != null &&
        (activeSess.state == SessionState.RUNNING || activeSess.state == SessionState.WAITING_PERMISSION)
    val queuedCount = activeSess?.queuedPrompts?.size ?: 0
    val imageSupported = remember { canPickImages() } && (state.selectedEngine?.capabilities?.images != false)
    val fileSupported = remember { canPickFiles() }
    var lightboxIndex by remember { mutableStateOf<Int?>(null) }

    val fieldSync = rememberImeSafeTextFieldSync(
        externalText = text,
        key = draftKey,
    )
    val fieldValue = fieldSync.fieldValue
    val liveText = fieldValue.text

    var browseSlashManually by remember(draftKey) { mutableStateOf(false) }
    var dismissedSlashForText by remember(draftKey) { mutableStateOf<String?>(null) }
    var slashInsertedByButton by remember(draftKey) { mutableStateOf(false) }
    var mentionInsertedByButton by remember(draftKey) { mutableStateOf(false) }
    var showModeMenu by remember(draftKey) { mutableStateOf(false) }
    var showDraftHostMenu by remember(draftKey) { mutableStateOf(false) }
    val typedSlashQuery = remember(liveText) { extractSlashCommandQuery(liveText) }
    val effectiveSlashQuery = typedSlashQuery ?: if (browseSlashManually) "" else null
    val availableSlashCommands = remember(
        state.selectedEngineId,
        activeSess?.id,
        activeSess?.slashCommands,
        state.selectedEngine?.slashCommands,
        state.availableEfforts,
        state.availableModes,
    ) {
        buildAvailableSlashCommands(state, includeDesktopOnly = true)
    }
    val filteredSlashCommands = remember(availableSlashCommands, effectiveSlashQuery) {
        effectiveSlashQuery?.let { filterSlashCommands(availableSlashCommands, it) }.orEmpty()
    }
    val slashPopupVisible =
        effectiveSlashQuery != null && dismissedSlashForText != liveText && filteredSlashCommands.isNotEmpty()
    var slashSelectedIndex by remember(draftKey) { mutableIntStateOf(0) }
    LaunchedEffect(effectiveSlashQuery, filteredSlashCommands.size) {
        slashSelectedIndex = 0
    }

    val visibleMentions = remember(state.workspaceFileSuggestions) {
        state.workspaceFileSuggestions.take(6)
    }
    val mentionPopupVisible = !slashPopupVisible && state.mentionQuery != null && visibleMentions.isNotEmpty()
    LaunchedEffect(slashPopupVisible, mentionPopupVisible) {
        if (slashPopupVisible || mentionPopupVisible) {
            showModeMenu = false
        }
    }
    var mentionSelectedIndex by remember(draftKey) { mutableIntStateOf(0) }
    LaunchedEffect(state.mentionQuery, visibleMentions.size) {
        mentionSelectedIndex = 0
    }

    val applyLocalDraftEdit: (TextFieldValue) -> Unit = { next ->
        if (fieldSync.applyProgrammaticEdit(next)) {
            onTextChange(next.text)
        }
    }
    val submitDraft = {
        if (!state.draftForkingInProgress) {
            val currentLive = fieldSync.fieldValue.text
            if (currentLive != text) {
                onTextChange(currentLive)
            }
            fieldSync.expectExternalSync()
            onSend()
        }
    }
    val selectSlashCommand: (ResolvedSlashCommand) -> Unit = { cmd ->
        browseSlashManually = false
        dismissedSlashForText = null
        slashInsertedByButton = false
        fieldSync.expectExternalSync()
        onSelectSlashCommand(cmd)
    }
    val selectMentionFile: (String) -> Unit = { relPath ->
        mentionInsertedByButton = false
        fieldSync.expectExternalSync()
        onSelectMentionFile(relPath)
    }

    val dismissSlashPopup = {
        browseSlashManually = false
        if (slashInsertedByButton && fieldSync.fieldValue.text == "/") {
            slashInsertedByButton = false
            dismissedSlashForText = null
            applyLocalDraftEdit(TextFieldValue(""))
        } else {
            slashInsertedByButton = false
            dismissedSlashForText = fieldSync.fieldValue.text
        }
    }
    val dismissMentionPopup = {
        onDismissMention()
        if (mentionInsertedByButton && fieldSync.fieldValue.text == "@") {
            mentionInsertedByButton = false
            applyLocalDraftEdit(TextFieldValue(""))
        } else {
            mentionInsertedByButton = false
        }
    }

    ModalEscapeEffect(
        enabled = (slashPopupVisible || mentionPopupVisible) && fieldValue.composition == null,
        blocksComposerFocus = false,
        onDismiss = {
            if (slashPopupVisible) {
                dismissSlashPopup()
            } else if (mentionPopupVisible) {
                dismissMentionPopup()
            }
        },
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (slashPopupVisible) {
            SlashCommandPopup(
                commands = filteredSlashCommands,
                selectedIndex = slashSelectedIndex,
                isDesktop = true,
                onSelect = selectSlashCommand,
                onDismiss = dismissSlashPopup,
            )
        } else if (mentionPopupVisible) {
            val safeMentionIdx = mentionSelectedIndex.coerceIn(0, (visibleMentions.size - 1).coerceAtLeast(0))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("composer_mention_popup"),
            ) {
                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "选择要引用的工作区文件（↑↓ 选择 · ↩ 确认 · Esc 关闭）",
                            fontSize = 11.sp,
                            color = Everforest.CommentGrey,
                        )
                        Text(
                            text = "关闭",
                            fontSize = 11.sp,
                            color = Everforest.Grey1,
                            modifier = Modifier.clickable { onDismissMention() },
                        )
                    }
                    visibleMentions.forEachIndexed { idx, relPath ->
                        val itemHover = remember { MutableInteractionSource() }
                        val hovered by itemHover.collectIsHoveredAsState()
                        val highlighted = idx == safeMentionIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    when {
                                        highlighted -> Everforest.Bg2
                                        hovered -> Everforest.Bg2.copy(alpha = 0.65f)
                                        else -> Color.Transparent
                                    },
                                )
                                .hoverable(itemHover)
                                .clickable(interactionSource = itemHover, indication = null) {
                                    selectMentionFile(relPath)
                                }
                                .padding(horizontal = 12.dp, vertical = 6.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.InsertDriveFile,
                                contentDescription = null,
                                tint = Everforest.Green,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = relPath,
                                fontSize = 12.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (highlighted) Everforest.CodeGreen else Everforest.Fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                state.activeDraftForkOrigin?.let { forkOrigin ->
                    ForkDraftComposerStrip(
                        origin = forkOrigin,
                        selectedEngineId = state.selectedEngineId,
                        isForkingInProgress = state.draftForkingInProgress,
                        onOpenParent = onOpenForkParent,
                        onToggleStrategy = onToggleForkStrategy,
                        onPreviewMemory = onPreviewForkMemory,
                        onClear = onClearForkOrigin,
                    )
                }
                state.activeDraftTopicBinding?.let { topicBinding ->
                    TopicDraftComposerStrip(
                        binding = topicBinding,
                        onSelectIntent = onSelectDraftTopicIntent,
                        onToggleIncludeContext = onToggleDraftTopicIncludeContext,
                        onOpenTopicInspector = onOpenDraftTopicInspector,
                        onClear = onClearDraftTopicBinding,
                    )
                }
                state.activeSuggestedTopicSync?.let { suggestion ->
                    TopicSyncComposerStrip(
                        syncState = suggestion,
                        onOpenTopicInspector = onOpenPendingTopicSyncInspector,
                        onClear = onDismissTopicChanges,
                        onApply = onApplyTopicChanges,
                    )
                }
                state.activePendingTopicSync?.let { syncState ->
                    TopicSyncComposerStrip(
                        syncState = syncState,
                        onOpenTopicInspector = onOpenPendingTopicSyncInspector,
                        onClear = onClearPendingTopicSync,
                    )
                }
                if (queuedCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Schedule,
                            contentDescription = null,
                            tint = Everforest.BoldGold,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = "已加入待发队列 ($queuedCount 条)，当前轮次结束后自动继续",
                            fontSize = 11.5.sp,
                            color = Everforest.BoldGold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (activeSess?.queuedPromptsEditable != false) {
                            val isSendingNow = state.sendingQueuedPromptSessionId == activeSess?.id
                            Text(
                                text = if (isSendingNow) "发送中…" else "立即发送",
                                fontSize = 11.sp,
                                color = Everforest.Green,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = !isSendingNow) { onSendFirstQueuedNow() }
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                                    .testTag("composer_send_queued_now_btn"),
                            )
                        }
                        Text(
                            text = "取消排队",
                            fontSize = 11.sp,
                            color = Everforest.SoftRed,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onClearQueuedPrompts() }
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                                .testTag("composer_clear_queued_btn"),
                        )
                    }
                }

                if (state.composerHasAttachments) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        state.composerAttachedImages.forEachIndexed { idx, img ->
                            val bmp = rememberBase64ImageBitmap(img.thumbnailBase64 ?: img.dataBase64)
                            Box(
                                modifier = Modifier
                                    .size(60.dp)
                                    .testTag("composer_thumb_$idx"),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = Everforest.Bg2,
                                    border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.45f)),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { lightboxIndex = idx },
                                ) {
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp,
                                            contentDescription = img.fileName ?: "图片 ${idx + 1}",
                                            contentScale = ContentScale.Crop,
                                            filterQuality = FilterQuality.Medium,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Rounded.Image,
                                                contentDescription = null,
                                                tint = Everforest.Green,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                                Surface(
                                    shape = CircleShape,
                                    color = Everforest.BgDim.copy(alpha = 0.88f),
                                    border = BorderStroke(0.8.dp, Everforest.Bg3),
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(3.dp)
                                        .size(18.dp)
                                        .clip(CircleShape)
                                        .clickable { onRemoveImage(idx) }
                                        .testTag("composer_remove_img_$idx"),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "移除图片",
                                            tint = Everforest.Fg,
                                            modifier = Modifier.size(11.dp),
                                        )
                                    }
                                }
                            }
                        }
                        state.composerAttachedFiles.forEachIndexed { idx, file ->
                            ComposerAttachedFileChip(
                                file = file,
                                index = idx,
                                onRemove = { onRemoveFile(idx) },
                            )
                        }
                    }
                }

                if (state.activeGrantSpecs.isNotEmpty()) {
                    ComposerTurnGrantBar(
                        grantSpecs = state.activeGrantSpecs,
                        enabledGrants = state.effectiveEnabledTurnGrants,
                        grantSelections = state.activeTurnGrantSelections,
                        onToggleGrant = onToggleTurnGrant,
                        onUpdateGrantSelections = onUpdateTurnGrantSelections,
                    )
                }

                val hasDraft = liveText.isNotBlank() || state.composerHasAttachments
                val canSubmitNow =
                    hasDraft && (!isSessionRunning || activeSess?.state == SessionState.RUNNING)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 28.dp, max = 180.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (liveText.isEmpty()) {
                        val imageHint = if (imageSupported) " · ⌘V 贴图" else ""
                        val mentionHint = if (state.selectedEngineRequiresWorkspace) " · @ 文件" else ""
                        val showCancelledHint = !isSessionRunning && lastTurnCancelled && !state.composerHasAttachments
                        Text(
                            text = if (showCancelledHint) {
                                "上一轮任务已手动取消，输入新指令（/ 命令$mentionHint$imageHint · Enter 发送）…"
                            } else {
                                "发消息给 ${shortEngineLabel(state.selectedEngineId)}（/ 命令$mentionHint$imageHint · Enter 发送）…"
                            },
                            color = if (showCancelledHint) Everforest.SoftSand.copy(alpha = 0.82f) else Everforest.CommentGrey,
                            fontSize = 14.5.sp,
                            lineHeight = 20.sp,
                            modifier = Modifier.testTag("desktop_composer_placeholder"),
                        )
                    }
                    key(draftKey) {
                    BasicTextField(
                        value = fieldValue,
                        onValueChange = { next ->
                            if (fieldSync.onLocalValueChange(next)) {
                                browseSlashManually = false
                                dismissedSlashForText = null
                                if (next.text != "/") slashInsertedByButton = false
                                if (next.text != "@") mentionInsertedByButton = false
                                onTextChange(next.text)
                            }
                        },
                        textStyle = TextStyle(
                            color = Everforest.Fg,
                            fontSize = 14.5.sp,
                            lineHeight = 20.sp,
                        ),
                        cursorBrush = SolidColor(Everforest.CodeGreen),
                        maxLines = 8,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(composerFocusRequester)
                            .onPreviewKeyEvent { keyEvent ->
                                if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                val isPasteShortcut =
                                    keyEvent.key == Key.V &&
                                        (keyEvent.isMetaPressed || keyEvent.isCtrlPressed) &&
                                        !keyEvent.isShiftPressed &&
                                        !keyEvent.isAltPressed
                                if (isPasteShortcut) {
                                    return@onPreviewKeyEvent onPasteClipboardImages()
                                }
                                val noMods = !keyEvent.isMetaPressed &&
                                    !keyEvent.isCtrlPressed &&
                                    !keyEvent.isAltPressed &&
                                    !keyEvent.isShiftPressed
                                if (fieldValue.composition == null) {
                                    if (slashPopupVisible) {
                                        val count = filteredSlashCommands.size
                                        if (keyEvent.key == Key.DirectionUp && noMods) {
                                            if (count > 0) slashSelectedIndex = (slashSelectedIndex - 1 + count) % count
                                            return@onPreviewKeyEvent true
                                        }
                                        if (keyEvent.key == Key.DirectionDown && noMods) {
                                            if (count > 0) slashSelectedIndex = (slashSelectedIndex + 1) % count
                                            return@onPreviewKeyEvent true
                                        }
                                        if (keyEvent.key == Key.Escape) {
                                            dismissSlashPopup()
                                            return@onPreviewKeyEvent true
                                        }
                                        if (keyEvent.key == Key.Tab && noMods) {
                                            val chosen = filteredSlashCommands.getOrNull(
                                                slashSelectedIndex.coerceIn(0, (count - 1).coerceAtLeast(0)),
                                            )
                                            if (chosen != null) {
                                                selectSlashCommand(chosen)
                                                return@onPreviewKeyEvent true
                                            }
                                        }
                                    } else if (mentionPopupVisible) {
                                        val count = visibleMentions.size
                                        if (keyEvent.key == Key.DirectionUp && noMods) {
                                            if (count > 0) mentionSelectedIndex = (mentionSelectedIndex - 1 + count) % count
                                            return@onPreviewKeyEvent true
                                        }
                                        if (keyEvent.key == Key.DirectionDown && noMods) {
                                            if (count > 0) mentionSelectedIndex = (mentionSelectedIndex + 1) % count
                                            return@onPreviewKeyEvent true
                                        }
                                        if (keyEvent.key == Key.Escape) {
                                            dismissMentionPopup()
                                            return@onPreviewKeyEvent true
                                        }
                                        if (keyEvent.key == Key.Tab && noMods) {
                                            val chosen = visibleMentions.getOrNull(
                                                mentionSelectedIndex.coerceIn(0, (count - 1).coerceAtLeast(0)),
                                            )
                                            if (chosen != null) {
                                                selectMentionFile(chosen)
                                                return@onPreviewKeyEvent true
                                            }
                                        }
                                    }
                                }
                                val isEnter = keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter
                                if (!isEnter) return@onPreviewKeyEvent false
                                // Let active IME composition (e.g. Chinese Pinyin) confirm characters first.
                                if (fieldValue.composition != null) return@onPreviewKeyEvent false
                                if (keyEvent.isMetaPressed || keyEvent.isCtrlPressed) {
                                    if (canSubmitNow) submitDraft()
                                    return@onPreviewKeyEvent true
                                }
                                if (keyEvent.isShiftPressed || keyEvent.isAltPressed) {
                                    val inserted = insertNewlineAtSelection(fieldSync.fieldValue)
                                    applyLocalDraftEdit(inserted)
                                    return@onPreviewKeyEvent true
                                }
                                if (slashPopupVisible) {
                                    val chosen = filteredSlashCommands.getOrNull(
                                        slashSelectedIndex.coerceIn(0, (filteredSlashCommands.size - 1).coerceAtLeast(0)),
                                    )
                                    if (chosen != null) {
                                        selectSlashCommand(chosen)
                                    }
                                } else if (mentionPopupVisible) {
                                    val chosen = visibleMentions.getOrNull(
                                        mentionSelectedIndex.coerceIn(0, (visibleMentions.size - 1).coerceAtLeast(0)),
                                    )
                                    if (chosen != null) {
                                        selectMentionFile(chosen)
                                    }
                                } else if (canSubmitNow) {
                                    submitDraft()
                                }
                                true
                            }
                            .testTag("composer_input"),
                    )
                    }
                }

                // Bottom Controls Bar (Attachments + `/` Commands + `@` Files + Workspace + Model/Effort + Mode)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val effectiveImageSupported = imageSupported && state.selectedEngineSupportsImages
                        if (effectiveImageSupported) {
                            val remainingSlots = (4 - state.composerAttachedImages.size).coerceAtLeast(0)
                            if (state.composerAttachedImages.isEmpty()) {
                                LeworkIconActionButton(
                                    icon = Icons.Rounded.AddPhotoAlternate,
                                    tooltip = "添加图片",
                                    subtitle = "支持多选或 ⌘V 粘贴 PNG / JPG / WebP（最多 4 张）",
                                    idleTint = Everforest.Green,
                                    hoverTint = Everforest.Green,
                                    size = 28.dp,
                                    iconSize = 16.5.dp,
                                    testTag = "composer_add_image_btn",
                                    onClick = onPickImage,
                                )
                            } else {
                                LeworkTooltip(
                                    label = if (remainingSlots > 0) "继续添加图片" else "已达图片上限 (4/4)",
                                    subtitle = if (remainingSlots > 0) "点击选择或直接 ⌘V 粘贴（还可添加 $remainingSlots 张）" else null,
                                ) {
                                    DesktopComposerPill(
                                        icon = Icons.Rounded.AddPhotoAlternate,
                                        label = "${state.composerAttachedImages.size}/4",
                                        tint = if (remainingSlots > 0) Everforest.Green else Everforest.CommentGrey,
                                        labelColor = if (remainingSlots > 0) Everforest.Fg else Everforest.CommentGrey,
                                        testTag = "composer_add_image_btn",
                                        onClick = { if (remainingSlots > 0) onPickImage() },
                                    )
                                }
                            }
                        }

                        if (fileSupported) {
                            val remainingFileSlots =
                                (MAX_ATTACHED_FILES - state.composerAttachedFiles.size).coerceAtLeast(0)
                            if (state.composerAttachedFiles.isEmpty()) {
                                LeworkIconActionButton(
                                    icon = Icons.Rounded.AttachFile,
                                    tooltip = "添加本地文件",
                                    subtitle = "支持 PDF / 代码 / 文档 / 日志等（单个 ≤ 5 MB，最多 $MAX_ATTACHED_FILES 个）",
                                    idleTint = Everforest.Aqua,
                                    hoverTint = Everforest.Aqua,
                                    size = 28.dp,
                                    iconSize = 16.dp,
                                    testTag = "composer_add_file_btn",
                                    onClick = onPickFiles,
                                )
                            } else {
                                LeworkTooltip(
                                    label = if (remainingFileSlots > 0) "继续添加文件" else "已达文件上限 ($MAX_ATTACHED_FILES/$MAX_ATTACHED_FILES)",
                                    subtitle = if (remainingFileSlots > 0) "还可添加 $remainingFileSlots 个文件（单个 ≤ 5 MB）" else null,
                                ) {
                                    DesktopComposerPill(
                                        icon = Icons.Rounded.AttachFile,
                                        label = "${state.composerAttachedFiles.size}/$MAX_ATTACHED_FILES",
                                        tint = if (remainingFileSlots > 0) Everforest.Aqua else Everforest.CommentGrey,
                                        labelColor = if (remainingFileSlots > 0) Everforest.Fg else Everforest.CommentGrey,
                                        testTag = "composer_add_file_btn",
                                        onClick = { if (remainingFileSlots > 0) onPickFiles() },
                                    )
                                }
                            }
                        }

                        LeworkIconActionButton(
                            icon = Icons.Rounded.Terminal,
                            tooltip = if (slashPopupVisible) "收起命令面板" else "命令与技能",
                            shortcut = "/",
                            subtitle = "查看 ${shortEngineLabel(state.selectedEngineId)} 内置命令、协作指令与快捷操作",
                            active = slashPopupVisible,
                            activeTint = Everforest.CodeGreen,
                            size = 28.dp,
                            iconSize = 15.5.dp,
                            testTag = "composer_slash_btn",
                            onClick = {
                                if (slashPopupVisible) {
                                    dismissSlashPopup()
                                } else {
                                    if (mentionPopupVisible) onDismissMention()
                                    dismissedSlashForText = null
                                    if (fieldSync.fieldValue.text.isEmpty()) {
                                        slashInsertedByButton = true
                                        applyLocalDraftEdit(TextFieldValue("/", TextRange(1)))
                                    } else {
                                        slashInsertedByButton = false
                                        browseSlashManually = true
                                    }
                                    runCatching { composerFocusRequester.requestFocus() }
                                }
                            },
                        )

                        if (state.selectedEngineRequiresWorkspace) {
                            LeworkIconActionButton(
                                icon = Icons.Rounded.AlternateEmail,
                                tooltip = if (mentionPopupVisible) "收起文件引用" else "引用工作区文件",
                                shortcut = "@",
                                subtitle = "插入 @ 搜索并引用项目内文件",
                                active = mentionPopupVisible,
                                activeTint = Everforest.Green,
                                size = 28.dp,
                                iconSize = 16.dp,
                                testTag = "composer_mention_btn",
                                onClick = {
                                    if (mentionPopupVisible) {
                                        dismissMentionPopup()
                                    } else {
                                        browseSlashManually = false
                                        slashInsertedByButton = false
                                        val curText = fieldSync.fieldValue.text
                                        mentionInsertedByButton = curText.isEmpty()
                                        val next = if (curText.isEmpty() || curText.last().isWhitespace()) "$curText@" else "$curText @"
                                        applyLocalDraftEdit(TextFieldValue(next, TextRange(next.length)))
                                        runCatching { composerFocusRequester.requestFocus() }
                                    }
                                },
                            )
                        }

                        Box(
                            modifier = Modifier
                                .padding(horizontal = 2.dp)
                                .width(1.dp)
                                .height(14.dp)
                                .background(Everforest.Bg3),
                        )

                        if (state.isMultiHostActive && activeSess == null) {
                            Box {
                                LeworkTooltip(
                                    label = "新会话目标主机",
                                    subtitle = "当前将发送至 ${state.activeHostDisplayName}（点击 0ms 切换主机）",
                                ) {
                                    DesktopComposerPill(
                                        icon = Icons.Rounded.Computer,
                                        label = state.activeHostDisplayName,
                                        tint = Everforest.Green,
                                        labelColor = Everforest.Green,
                                        testTag = "composer_draft_host_chip",
                                        onClick = { showDraftHostMenu = !showDraftHostMenu },
                                    )
                                }
                                DropdownMenu(
                                    expanded = showDraftHostMenu,
                                    onDismissRequest = { showDraftHostMenu = false },
                                    containerColor = Everforest.Bg1,
                                ) {
                                    for (host in state.orderedConnectedHosts) {
                                        val isTarget = host.hubId == state.effectiveActiveHostId
                                        val statusColor = when (host.phase) {
                                            HostConnectionPhase.CONNECTED -> Everforest.Green
                                            HostConnectionPhase.CONNECTING, HostConnectionPhase.RECONNECTING -> Everforest.BoldGold
                                            HostConnectionPhase.OFFLINE -> Everforest.Grey0
                                        }
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = host.displayName,
                                                    fontSize = 12.5.sp,
                                                    fontWeight = if (isTarget) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = if (isTarget) Everforest.Green else Everforest.Fg,
                                                )
                                            },
                                            leadingIcon = {
                                                Box(
                                                    modifier = Modifier
                                                        .size(7.dp)
                                                        .clip(CircleShape)
                                                        .background(statusColor),
                                                )
                                            },
                                            trailingIcon = if (isTarget) {
                                                {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Check,
                                                        contentDescription = null,
                                                        tint = Everforest.Green,
                                                        modifier = Modifier.size(14.dp),
                                                    )
                                                }
                                            } else {
                                                null
                                            },
                                            onClick = {
                                                showDraftHostMenu = false
                                                if (!isTarget) onSwitchDraftTargetHost(host.hubId)
                                            },
                                            modifier = Modifier.testTag("composer_draft_host_option_${host.hubId}"),
                                        )
                                    }
                                }
                            }
                        }

                        if (state.selectedEngineRequiresWorkspace) {
                            val isWorktreeActive =
                                activeSess?.worktree != null || (activeSess == null && state.draftUseWorktree)
                            LeworkTooltip(
                                label = if (isWorktreeActive) "独立分支工作区" else "当前工作区目录",
                                subtitle = "${state.selectedWorkspacePath.ifBlank { "默认工作区" }}（点击切换目录或开启独立分支）",
                            ) {
                                DesktopComposerPill(
                                    icon = if (isWorktreeActive) Icons.Rounded.AccountTree else Icons.Rounded.Folder,
                                    label = state.workspaceDisplayName,
                                    tint = if (isWorktreeActive) Everforest.Aqua else Everforest.CommentGrey,
                                    labelColor = if (isWorktreeActive) Everforest.Aqua else Everforest.Fg,
                                    testTag = "composer_workspace_chip",
                                    onClick = onOpenWorkspaceDialog,
                                )
                            }
                        }

                        // Unified Engine + Model + Reasoning Level Trigger (⌘K)
                        val modelHover = remember { MutableInteractionSource() }
                        val isModelHovered by modelHover.collectIsHoveredAsState()
                        val activeModelSpec = state.selectedModelSpec
                        val displayModelName = activeModelSpec?.name
                            ?.removeSuffix(" (Proxy)")
                            ?.let { if (it.length > 22) it.take(21) + "…" else it }
                            ?: shortEngineLabel(state.selectedEngineId)
                        val externalSourceLabel = activeModelSpec?.externalProviderLabel(state.providers)
                        val hasMultipleEfforts = state.availableEfforts.size > 1

                        LeworkTooltip(
                            label = if (hasMultipleEfforts) "切换引擎、模型与推理等级" else "切换引擎与模型",
                            shortcut = "⌘K",
                            subtitle = buildString {
                                append(shortEngineLabel(state.selectedEngineId))
                                append(" · ")
                                append(displayModelName)
                                if (!externalSourceLabel.isNullOrBlank()) {
                                    append(" [$externalSourceLabel]")
                                }
                                if (hasMultipleEfforts) {
                                    append(" · ")
                                    append(effortDisplayLabel(state.selectedEffort))
                                }
                            },
                        ) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (isModelHovered) Everforest.Bg3.copy(alpha = 0.78f) else Everforest.Bg2,
                                modifier = Modifier
                                    .height(28.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .hoverable(modelHover)
                                    .clickable(interactionSource = modelHover, indication = null) {
                                        onOpenModelPicker()
                                    }
                                    .testTag("composer_model_picker_btn"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    EngineGlyphIcon(
                                        engineId = state.selectedEngineId,
                                        engineFamily = state.selectedEngineFamily,
                                        size = 13.5.dp,
                                    )
                                    Text(
                                        text = displayModelName,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Everforest.Fg,
                                        maxLines = 1,
                                    )
                                    if (!externalSourceLabel.isNullOrBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = Everforest.Bg0,
                                            modifier = Modifier.testTag("composer_model_provider_badge"),
                                        ) {
                                            Text(
                                                text = externalSourceLabel,
                                                fontSize = 9.5.sp,
                                                color = Everforest.Aqua,
                                                maxLines = 1,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 0.5.dp),
                                            )
                                        }
                                    }
                                    if (hasMultipleEfforts) {
                                        Text(
                                            text = "· ${effortDisplayLabel(state.selectedEffort)}",
                                            fontSize = 11.sp,
                                            color = Everforest.Grey1,
                                            maxLines = 1,
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.Rounded.KeyboardArrowDown,
                                        contentDescription = null,
                                        tint = Everforest.Grey1,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                        }

                        if (state.selectedEngineSupportsModes) {
                            val modeColor = modeAccentColor(state.selectedMode)
                            val hasMultipleModes = state.availableModes.size > 1
                            val modeHover = remember { MutableInteractionSource() }
                            val isModeHovered by modeHover.collectIsHoveredAsState()

                            Box {
                                val modeDesc = modeDescription(
                                    state.selectedMode,
                                    state.selectedEngineId,
                                    state.selectedEngineFamily,
                                    isIsolated = state.selectedEngine?.isPlugin == true,
                                )
                                LeworkTooltip(
                                    label = "执行模式：${state.composerModeLabel()}",
                                    subtitle = if (hasMultipleModes) "$modeDesc（点击选择）" else modeDesc,
                                    enabled = !showModeMenu,
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = when {
                                            showModeMenu -> Everforest.Bg3
                                            isModeHovered && hasMultipleModes -> Everforest.Bg3.copy(alpha = 0.78f)
                                            else -> Everforest.Bg2
                                        },
                                        border = if (showModeMenu) {
                                            BorderStroke(1.dp, modeColor.copy(alpha = 0.45f))
                                        } else {
                                            null
                                        },
                                        modifier = Modifier
                                            .height(28.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .hoverable(modeHover)
                                            .clickable(
                                                enabled = hasMultipleModes,
                                                interactionSource = modeHover,
                                                indication = null,
                                            ) {
                                                showModeMenu = !showModeMenu
                                            }
                                            .testTag("composer_mode_btn"),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.5.dp),
                                        ) {
                                            Icon(
                                                imageVector = modeIcon(state.selectedMode),
                                                contentDescription = null,
                                                tint = modeColor,
                                                modifier = Modifier.size(13.5.dp),
                                            )
                                            Text(
                                                text = state.composerModeLabel(),
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = modeColor,
                                                maxLines = 1,
                                            )
                                            if (hasMultipleModes) {
                                                Icon(
                                                    imageVector = if (showModeMenu) {
                                                        Icons.Rounded.KeyboardArrowUp
                                                    } else {
                                                        Icons.Rounded.KeyboardArrowDown
                                                    },
                                                    contentDescription = null,
                                                    tint = Everforest.Grey1,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            }
                                        }
                                    }
                                }

                                ExecutionModeDropdownMenu(
                                    expanded = showModeMenu && hasMultipleModes,
                                    state = state,
                                    onRestartWithMode = onRestartWithMode,
                                    onSelectMode = onSelectMode,
                                    onDismiss = { showModeMenu = false },
                                )
                            }
                        }
                    }

                    Spacer(Modifier.width(8.dp))

                    val canQueueWhileRunning =
                        isSessionRunning && hasDraft && activeSess?.state == SessionState.RUNNING
                    val isCancelling =
                        state.cancellingSessionId != null && state.cancellingSessionId == state.activeSessionId

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isSessionRunning) {
                            LeworkTooltip(label = if (isCancelling) "正在停止当前生成…" else "停止当前生成") {
                                Surface(
                                    shape = CircleShape,
                                    color = if (isCancelling) Everforest.Red.copy(alpha = 0.65f) else Everforest.Red,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .clickable(enabled = !isCancelling) { onCancel() }
                                        .testTag("composer_stop_btn"),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        if (isCancelling) {
                                            CircularProgressIndicator(
                                                color = Everforest.BgDim,
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Rounded.Stop,
                                                contentDescription = "停止",
                                                tint = Everforest.BgDim,
                                                modifier = Modifier.size(17.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (!isSessionRunning || canQueueWhileRunning) {
                            val sendEnabled = hasDraft && !state.draftForkingInProgress
                            LeworkTooltip(
                                label = when {
                                    state.draftForkingInProgress -> "正在按需压缩记忆并发送…"
                                    canQueueWhileRunning -> "加入待发队列"
                                    else -> "发送消息"
                                },
                                shortcut = if (sendEnabled) "Enter" else null,
                                subtitle = if (!hasDraft && !state.draftForkingInProgress) "输入内容或添加附件后发送" else null,
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (sendEnabled || state.draftForkingInProgress) Everforest.Green else Everforest.Bg2,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .clickable(enabled = sendEnabled) { submitDraft() }
                                        .testTag("composer_send_btn"),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        if (state.draftForkingInProgress) {
                                            CircularProgressIndicator(
                                                color = Everforest.BgDim,
                                                strokeWidth = 2.dp,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Rounded.ArrowUpward,
                                                contentDescription = if (canQueueWhileRunning) "排队发送" else "发送",
                                                tint = if (sendEnabled) Everforest.BgDim else Everforest.Grey0,
                                                modifier = Modifier.size(17.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (lightboxIndex != null && state.composerAttachedImages.isNotEmpty()) {
            ImageLightboxDialog(
                imagesBase64 = state.composerAttachedImages.map { it.dataBase64 },
                initialIndex = lightboxIndex ?: 0,
                onDismiss = { lightboxIndex = null },
            )
        }
    }
}

@Composable
private fun DesktopComposerPill(
    icon: ImageVector,
    label: String,
    tint: Color,
    labelColor: Color,
    testTag: String? = null,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val isHovered by hoverSource.collectIsHoveredAsState()
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (isHovered) Everforest.Bg3.copy(alpha = 0.78f) else Everforest.Bg2,
        modifier = Modifier
            .height(28.dp)
            .let { mod -> if (testTag != null) mod.testTag(testTag) else mod }
            .clip(RoundedCornerShape(999.dp))
            .hoverable(hoverSource)
            .clickable(interactionSource = hoverSource, indication = null) { onClick() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.5.dp),
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
            Text(
                text = label,
                fontSize = 11.5.sp,
                color = labelColor,
                fontWeight = if (labelColor != Everforest.Fg && labelColor != Everforest.Grey2) {
                    FontWeight.Medium
                } else {
                    FontWeight.Normal
                },
                maxLines = 1,
            )
        }
    }
}
