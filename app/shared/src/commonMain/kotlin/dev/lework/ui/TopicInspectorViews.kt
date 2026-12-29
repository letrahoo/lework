package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.desktop.LeworkPinIcon

private enum class TopicInspectorSection(val label: String) {
    ITEMS("待跟进"),
    DECISIONS("决策"),
    SESSIONS("会话与产物"),
}

/**
 * Unified Topic Overview Inspector rendered inside Desktop's right-docked pane
 * (`DesktopInspectorTab.TOPIC`) and Mobile's `ModalBottomSheet`.
 */
@Composable
internal fun TopicInspectorSheet(
    topicsUi: TopicsUiState,
    activeSession: SessionMeta?,
    onRefresh: () -> Unit,
    onNewSessionInTopic: (TopicSummary, TopicIntent) -> Unit,
    onOpenSession: (String) -> Unit,
    onUnbindSession: (String) -> Unit,
    onOpenDistillSession: (String, String) -> Unit,
    onSyncToActiveSession: ((topicId: String, sessionId: String) -> Unit)? = null,
    onOpenBriefFile: (String) -> Unit,
    onEditTopic: (TopicDetail) -> Unit,
    onTogglePin: (TopicDetail) -> Unit,
    onToggleArchive: (TopicDetail) -> Unit,
    onRequestDeleteTopic: (TopicDetail) -> Unit,
    onUpsertItem: (String, TopicItemInput) -> Unit,
    onDeleteItem: (String, String) -> Unit,
    onUpsertDecision: (String, TopicDecisionInput) -> Unit,
    onDeleteDecision: (String, String) -> Unit,
    onDismissFeedback: () -> Unit,
    showHeaderTitle: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val detail = topicsUi.inspectedTopic
    var selectedSection by remember(topicsUi.inspectedTopicId) { mutableStateOf(TopicInspectorSection.ITEMS) }
    var showAddItemForm by remember(topicsUi.inspectedTopicId) { mutableStateOf(false) }
    var showAddDecisionForm by remember(topicsUi.inspectedTopicId) { mutableStateOf(false) }
    var showDoneItems by remember(topicsUi.inspectedTopicId) { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .testTag("topic_inspector_sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showHeaderTitle) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(
                        imageVector = LeworkTopicIcon,
                        contentDescription = null,
                        tint = Everforest.Aqua,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = detail?.title ?: "专题概览",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.HeadingWarm,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onRefresh, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Refresh, "刷新专题", tint = Everforest.Grey1, modifier = Modifier.size(16.dp))
                }
            }
        }

        if (!topicsUi.noticeText.isNullOrBlank()) {
            TopicFeedbackBanner(
                text = topicsUi.noticeText,
                isError = false,
                onDismiss = onDismissFeedback,
            )
        }
        if (!topicsUi.errorText.isNullOrBlank() || !topicsUi.inspectedTopicError.isNullOrBlank()) {
            TopicFeedbackBanner(
                text = topicsUi.errorText ?: topicsUi.inspectedTopicError.orEmpty(),
                isError = true,
                onDismiss = onDismissFeedback,
            )
        }

        if (detail == null) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                if (topicsUi.inspectedTopicLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.dp,
                        color = Everforest.Aqua,
                    )
                } else {
                    Text(
                        text = "选择一个专题以查看简报、决策与待跟进事项",
                        fontSize = 12.5.sp,
                        color = Everforest.CommentGrey,
                    )
                }
            }
            return
        }

        val summary = detail.toTopicSummary()

        // Topic Overview Card
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = detail.title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.HeadingWarm,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (detail.status == TopicStatus.ARCHIVED) {
                        Surface(shape = RoundedCornerShape(5.dp), color = Everforest.Bg2) {
                            Text(
                                text = "已归档",
                                fontSize = 10.sp,
                                color = Everforest.Grey1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    TopicSmallIconBtn(
                        icon = LeworkPinIcon,
                        tint = if (detail.pinned) Everforest.BoldGold else Everforest.CommentGrey,
                        contentDescription = if (detail.pinned) "取消置顶" else "置顶专题",
                        onClick = { onTogglePin(detail) },
                    )
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.Edit,
                        tint = Everforest.Grey1,
                        contentDescription = "编辑专题",
                        onClick = { onEditTopic(detail) },
                    )
                    TopicSmallIconBtn(
                        icon = if (detail.status == TopicStatus.ARCHIVED) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                        tint = Everforest.Grey1,
                        contentDescription = if (detail.status == TopicStatus.ARCHIVED) "恢复活跃" else "归档专题",
                        onClick = { onToggleArchive(detail) },
                    )
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.DeleteOutline,
                        tint = Everforest.SoftRed.copy(alpha = 0.85f),
                        contentDescription = "删除专题",
                        onClick = { onRequestDeleteTopic(detail) },
                    )
                }

                if (!detail.goal.isNullOrBlank()) {
                    Text(
                        text = detail.goal,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = Everforest.Grey2,
                    )
                }

                // Workspace & Brief path chips
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Everforest.Bg2,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Rounded.FolderOpen, null, tint = Everforest.Aqua, modifier = Modifier.size(12.dp))
                            Text(
                                text = projectDirectoryShortLabel(detail.primaryWorkspace),
                                fontSize = 11.sp,
                                color = Everforest.Fg,
                            )
                        }
                    }
                    if (!detail.briefPath.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.BgGreen,
                            border = BorderStroke(0.8.dp, Everforest.Green.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onOpenBriefFile(detail.briefPath) }
                                .testTag("topic_inspector_open_brief"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Rounded.Description, null, tint = Everforest.CodeGreen, modifier = Modifier.size(12.dp))
                                Text(
                                    text = "专题简报 · ${detail.briefPath.substringAfterLast('/')}",
                                    fontSize = 11.sp,
                                    color = Everforest.CodeGreen,
                                )
                            }
                        }
                    }
                    if (detail.linkedWorkspaces.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.Bg2,
                        ) {
                            Text(
                                text = "+${detail.linkedWorkspaces.size} 关联目录",
                                fontSize = 10.5.sp,
                                color = Everforest.Grey1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }
                }

                if (!detail.concurrentWriterWarning.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.BgYellow,
                        border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Rounded.Warning, null, tint = Everforest.BoldGold, modifier = Modifier.size(14.dp))
                            Text(
                                text = detail.concurrentWriterWarning,
                                fontSize = 11.sp,
                                color = Everforest.BoldGold,
                            )
                        }
                    }
                }

                // Primary Actions: New Session in Topic + Distill active session
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.Green.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onNewSessionInTopic(summary, TopicIntent.CODING) }
                            .testTag("topic_inspector_new_session"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Add, null, tint = Everforest.CodeGreen, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "在专题下新建会话",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = Everforest.CodeGreen,
                            )
                        }
                    }
                    if (activeSession != null && onSyncToActiveSession != null) {
                        val isSyncing = topicsUi.syncingSessionId == activeSession.id
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Everforest.Bg2,
                            border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = !isSyncing) {
                                    onSyncToActiveSession(detail.id, activeSession.id)
                                }
                                .testTag("topic_inspector_sync_active"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Rounded.Refresh, null, tint = Everforest.Aqua, modifier = Modifier.size(13.5.dp))
                                Text(
                                    text = if (isSyncing) "同步中…" else "同步上下文",
                                    fontSize = 11.5.sp,
                                    color = Everforest.Aqua,
                                )
                            }
                        }
                    }
                    if (activeSession != null) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Everforest.Bg2,
                            border = BorderStroke(1.dp, Everforest.Bg3),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onOpenDistillSession(activeSession.id, detail.id) }
                                .testTag("topic_inspector_distill_active"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Rounded.AutoAwesome, null, tint = Everforest.BoldGold, modifier = Modifier.size(13.5.dp))
                                Text(
                                    text = "沉淀要点",
                                    fontSize = 11.5.sp,
                                    color = Everforest.Fg,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Segment Switcher
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val openItemsCount = detail.items.count { it.status != TopicItemStatus.DONE }
            TopicSegmentChip(
                label = "待跟进 ($openItemsCount)",
                selected = selectedSection == TopicInspectorSection.ITEMS,
                modifier = Modifier.weight(1f).testTag("topic_tab_items"),
                onClick = { selectedSection = TopicInspectorSection.ITEMS },
            )
            TopicSegmentChip(
                label = "决策 (${detail.decisions.size})",
                selected = selectedSection == TopicInspectorSection.DECISIONS,
                modifier = Modifier.weight(1f).testTag("topic_tab_decisions"),
                onClick = { selectedSection = TopicInspectorSection.DECISIONS },
            )
            TopicSegmentChip(
                label = "会话 (${detail.sessions.size})",
                selected = selectedSection == TopicInspectorSection.SESSIONS,
                modifier = Modifier.weight(1f).testTag("topic_tab_sessions"),
                onClick = { selectedSection = TopicInspectorSection.SESSIONS },
            )
        }

        // Body
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (selectedSection) {
                TopicInspectorSection.ITEMS -> {
                    TopicItemsSection(
                        detail = detail,
                        showAddForm = showAddItemForm,
                        showDoneItems = showDoneItems,
                        onToggleAddForm = { showAddItemForm = !showAddItemForm },
                        onToggleShowDone = { showDoneItems = !showDoneItems },
                        onUpsertItem = { input ->
                            onUpsertItem(detail.id, input)
                            showAddItemForm = false
                        },
                        onDeleteItem = { itemId -> onDeleteItem(detail.id, itemId) },
                    )
                }
                TopicInspectorSection.DECISIONS -> {
                    TopicDecisionsSection(
                        detail = detail,
                        showAddForm = showAddDecisionForm,
                        onToggleAddForm = { showAddDecisionForm = !showAddDecisionForm },
                        onUpsertDecision = { input ->
                            onUpsertDecision(detail.id, input)
                            showAddDecisionForm = false
                        },
                        onDeleteDecision = { decId -> onDeleteDecision(detail.id, decId) },
                    )
                }
                TopicInspectorSection.SESSIONS -> {
                    TopicSessionsAndArtifactsSection(
                        detail = detail,
                        activeSessionId = activeSession?.id,
                        onOpenSession = onOpenSession,
                        onUnbindSession = onUnbindSession,
                        onDistillSession = { sid -> onOpenDistillSession(sid, detail.id) },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun TopicItemsSection(
    detail: TopicDetail,
    showAddForm: Boolean,
    showDoneItems: Boolean,
    onToggleAddForm: () -> Unit,
    onToggleShowDone: () -> Unit,
    onUpsertItem: (TopicItemInput) -> Unit,
    onDeleteItem: (String) -> Unit,
) {
    val activeItems = detail.items.filter { it.status != TopicItemStatus.DONE }
    val doneItems = detail.items.filter { it.status == TopicItemStatus.DONE }
    val itemsById = remember(detail.items) { detail.items.associateBy { it.id } }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "未闭环事项 (${activeItems.size})",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.Grey1,
        )
        Text(
            text = if (showAddForm) "收起表单" else "+ 添加待跟进",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.CodeGreen,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onToggleAddForm)
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .testTag("topic_btn_add_item"),
        )
    }

    if (showAddForm) {
        AddTopicItemCard(
            existingItems = activeItems,
            onSave = onUpsertItem,
            onCancel = onToggleAddForm,
        )
    }

    if (activeItems.isEmpty() && !showAddForm) {
        Text(
            text = "当前没有未闭环待跟进事项。可点击右上角手动添加，或从会话中一键沉淀。",
            fontSize = 12.sp,
            color = Everforest.CommentGrey,
            modifier = Modifier.padding(vertical = 6.dp),
        )
    }

    for (item in activeItems) {
        TopicItemCard(
            item = item,
            itemsById = itemsById,
            onChangeStatus = { nextStatus ->
                onUpsertItem(
                    TopicItemInput(
                        id = item.id,
                        title = item.title,
                        summary = item.summary,
                        kind = item.kind,
                        priority = item.priority,
                        status = nextStatus,
                        waitingFor = item.waitingFor,
                        blockedByIds = item.blockedByIds,
                        acceptanceCriteria = item.acceptanceCriteria,
                        evidence = item.evidence,
                    ),
                )
            },
            onDelete = { onDeleteItem(item.id) },
        )
    }

    if (doneItems.isNotEmpty()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onToggleShowDone)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (showDoneItems) Icons.Rounded.KeyboardArrowDown else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = Everforest.Grey0,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "已完成 (${doneItems.size})",
                fontSize = 11.5.sp,
                color = Everforest.Grey0,
            )
        }
        if (showDoneItems) {
            for (item in doneItems) {
                TopicItemCard(
                    item = item,
                    itemsById = itemsById,
                    onChangeStatus = { nextStatus ->
                        onUpsertItem(
                            TopicItemInput(
                                id = item.id,
                                title = item.title,
                                summary = item.summary,
                                kind = item.kind,
                                priority = item.priority,
                                status = nextStatus,
                                waitingFor = item.waitingFor,
                                blockedByIds = item.blockedByIds,
                                acceptanceCriteria = item.acceptanceCriteria,
                                evidence = item.evidence,
                            ),
                        )
                    },
                    onDelete = { onDeleteItem(item.id) },
                )
            }
        }
    }
}

@Composable
private fun TopicItemCard(
    item: TopicItem,
    itemsById: Map<String, TopicItem>,
    onChangeStatus: (TopicItemStatus) -> Unit,
    onDelete: () -> Unit,
) {
    var statusMenuOpen by remember(item.id) { mutableStateOf(false) }
    val isDone = item.status == TopicItemStatus.DONE
    val (prioBg, prioFg) = when (item.priority) {
        TopicItemPriority.P0 -> Everforest.BgRed to Everforest.SoftRed
        TopicItemPriority.P1 -> Everforest.BgYellow to Everforest.BoldGold
        TopicItemPriority.P2 -> Everforest.Bg2 to Everforest.Grey1
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg1,
        border = BorderStroke(
            0.8.dp,
            if (!isDone && item.priority == TopicItemPriority.P0) {
                Everforest.SoftRed.copy(alpha = 0.45f)
            } else {
                Everforest.Bg3
            },
        ),
        modifier = Modifier.fillMaxWidth().testTag("topic_item_${item.id}"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(shape = RoundedCornerShape(4.dp), color = prioBg) {
                    Text(
                        text = topicItemPriorityLabel(item.priority),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = prioFg,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                Text(
                    text = topicItemKindLabel(item.kind),
                    fontSize = 10.5.sp,
                    color = Everforest.CommentGrey,
                )
                Spacer(Modifier.weight(1f))
                Box {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = statusPillColor(item.status).first,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .clickable { statusMenuOpen = true }
                            .testTag("topic_item_status_${item.id}"),
                    ) {
                        Text(
                            text = topicItemStatusLabel(item.status),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = statusPillColor(item.status).second,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = statusMenuOpen,
                        onDismissRequest = { statusMenuOpen = false },
                        containerColor = Everforest.Bg1,
                    ) {
                        for (st in TopicItemStatus.entries) {
                            DropdownMenuItem(
                                text = { Text(topicItemStatusLabel(st), fontSize = 12.sp, color = Everforest.Fg) },
                                onClick = {
                                    statusMenuOpen = false
                                    if (st != item.status) onChangeStatus(st)
                                },
                            )
                        }
                    }
                }
                TopicSmallIconBtn(
                    icon = Icons.Rounded.Close,
                    tint = Everforest.Grey0,
                    contentDescription = "删除待跟进",
                    onClick = onDelete,
                )
            }

            Text(
                text = item.title,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (isDone) Everforest.CommentGrey else Everforest.Fg,
                textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
            )

            if (!item.summary.isNullOrBlank()) {
                Text(
                    text = item.summary,
                    fontSize = 11.5.sp,
                    color = Everforest.Grey1,
                )
            }

            if (item.blockedByIds.isNotEmpty()) {
                val blockerTitles = item.blockedByIds.map { id ->
                    itemsById[id]?.title ?: id
                }
                Text(
                    text = "依赖前置：${blockerTitles.joinToString("、")}",
                    fontSize = 10.5.sp,
                    color = Everforest.BoldGold,
                )
            } else if (!item.waitingFor.isNullOrBlank()) {
                Text(
                    text = "等待：${item.waitingFor}",
                    fontSize = 10.5.sp,
                    color = Everforest.BoldGold,
                )
            }
        }
    }
}

@Composable
private fun AddTopicItemCard(
    existingItems: List<TopicItem>,
    onSave: (TopicItemInput) -> Unit,
    onCancel: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var priority by remember { mutableStateOf(TopicItemPriority.P1) }
    var kind by remember { mutableStateOf(TopicItemKind.FOLLOWUP) }
    var status by remember { mutableStateOf(TopicItemStatus.IN_PROGRESS) }
    var selectedBlockerIds by remember { mutableStateOf(emptySet<String>()) }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg2.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth().testTag("topic_add_item_form"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                placeholder = { Text("待跟进标题（如：发布前确认权限白名单）", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("topic_add_item_title"),
            )
            OutlinedTextField(
                value = summary,
                onValueChange = { summary = it },
                placeholder = { Text("补充说明或验收标准（可选）", fontSize = 12.sp) },
                maxLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (p in TopicItemPriority.entries) {
                    TopicChoiceChip(
                        label = topicItemPriorityLabel(p),
                        selected = priority == p,
                        onClick = { priority = p },
                    )
                }
                for (k in listOf(TopicItemKind.RISK, TopicItemKind.FOLLOWUP, TopicItemKind.CLEANUP, TopicItemKind.VERIFICATION)) {
                    TopicChoiceChip(
                        label = topicItemKindLabel(k),
                        selected = kind == k,
                        onClick = { kind = k },
                    )
                }
            }
            if (existingItems.isNotEmpty()) {
                Text("前置依赖（可选，前置全完成后自动唤醒）：", fontSize = 10.5.sp, color = Everforest.CommentGrey)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (dep in existingItems.take(6)) {
                        val picked = dep.id in selectedBlockerIds
                        TopicChoiceChip(
                            label = dep.title.take(18),
                            selected = picked,
                            onClick = {
                                selectedBlockerIds = if (picked) {
                                    selectedBlockerIds - dep.id
                                } else {
                                    selectedBlockerIds + dep.id
                                }
                                if (selectedBlockerIds.isNotEmpty()) {
                                    status = TopicItemStatus.WAITING
                                }
                            },
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onCancel) { Text("取消", color = Everforest.Grey1) }
                Button(
                    enabled = title.trim().isNotEmpty(),
                    onClick = {
                        onSave(
                            TopicItemInput(
                                title = title.trim(),
                                summary = summary.trim().takeIf { it.isNotEmpty() },
                                kind = kind,
                                priority = priority,
                                status = if (selectedBlockerIds.isNotEmpty()) TopicItemStatus.WAITING else status,
                                blockedByIds = selectedBlockerIds.toList().takeIf { it.isNotEmpty() },
                            ),
                        )
                    },
                    modifier = Modifier.testTag("topic_add_item_submit"),
                ) {
                    Text("保存")
                }
            }
        }
    }
}

@Composable
private fun TopicDecisionsSection(
    detail: TopicDetail,
    showAddForm: Boolean,
    onToggleAddForm: () -> Unit,
    onUpsertDecision: (TopicDecisionInput) -> Unit,
    onDeleteDecision: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("已记录决策 (${detail.decisions.size})", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = Everforest.Grey1)
        Text(
            text = if (showAddForm) "收起表单" else "+ 记录决策",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.CodeGreen,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onToggleAddForm)
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .testTag("topic_btn_add_decision"),
        )
    }

    if (showAddForm) {
        AddTopicDecisionCard(
            onSave = onUpsertDecision,
            onCancel = onToggleAddForm,
        )
    }

    if (detail.decisions.isEmpty() && !showAddForm) {
        Text(
            text = "还没有记录决策。把已拍板或待确认的关键结论记在这里，新建会话时会自动按意图携带。",
            fontSize = 12.sp,
            color = Everforest.CommentGrey,
            modifier = Modifier.padding(vertical = 6.dp),
        )
    }

    for (dec in detail.decisions) {
        val (stBg, stFg) = when (dec.status) {
            TopicDecisionStatus.ACTIVE -> Everforest.BgGreen to Everforest.CodeGreen
            TopicDecisionStatus.NEEDS_CONFIRMATION -> Everforest.BgYellow to Everforest.BoldGold
            TopicDecisionStatus.SUPERSEDED -> Everforest.Bg2 to Everforest.Grey0
        }
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg1,
            border = BorderStroke(0.8.dp, Everforest.Bg3),
            modifier = Modifier.fillMaxWidth().testTag("topic_decision_${dec.id}"),
        ) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = stBg,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .clickable {
                                val next = when (dec.status) {
                                    TopicDecisionStatus.NEEDS_CONFIRMATION -> TopicDecisionStatus.ACTIVE
                                    TopicDecisionStatus.ACTIVE -> TopicDecisionStatus.SUPERSEDED
                                    TopicDecisionStatus.SUPERSEDED -> TopicDecisionStatus.ACTIVE
                                }
                                onUpsertDecision(
                                    TopicDecisionInput(
                                        id = dec.id,
                                        title = dec.title,
                                        summary = dec.summary,
                                        status = next,
                                        rationale = dec.rationale,
                                        evidence = dec.evidence,
                                    ),
                                )
                            },
                    ) {
                        Text(
                            text = topicDecisionStatusLabel(dec.status),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = stFg,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = dec.title,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.Close,
                        tint = Everforest.Grey0,
                        contentDescription = "删除决策",
                        onClick = { onDeleteDecision(dec.id) },
                    )
                }
                Text(text = dec.summary, fontSize = 12.sp, color = Everforest.Grey2)
                if (!dec.rationale.isNullOrBlank()) {
                    Text(text = "依据：${dec.rationale}", fontSize = 11.sp, color = Everforest.CommentGrey)
                }
            }
        }
    }
}

@Composable
private fun AddTopicDecisionCard(
    onSave: (TopicDecisionInput) -> Unit,
    onCancel: () -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(TopicDecisionStatus.ACTIVE) }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg2.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth().testTag("topic_add_decision_form"),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                placeholder = { Text("决策标题（如：权限校验统一走新角色）", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("topic_add_decision_title"),
            )
            OutlinedTextField(
                value = summary,
                onValueChange = { summary = it },
                placeholder = { Text("决策内容与边界", fontSize = 12.sp) },
                maxLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("topic_add_decision_summary"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TopicChoiceChip(
                    label = "已拍板",
                    selected = status == TopicDecisionStatus.ACTIVE,
                    onClick = { status = TopicDecisionStatus.ACTIVE },
                )
                TopicChoiceChip(
                    label = "待确认",
                    selected = status == TopicDecisionStatus.NEEDS_CONFIRMATION,
                    onClick = { status = TopicDecisionStatus.NEEDS_CONFIRMATION },
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel) { Text("取消", color = Everforest.Grey1) }
                Button(
                    enabled = title.trim().isNotEmpty() && summary.trim().isNotEmpty(),
                    onClick = {
                        onSave(
                            TopicDecisionInput(
                                title = title.trim(),
                                summary = summary.trim(),
                                status = status,
                            ),
                        )
                    },
                    modifier = Modifier.testTag("topic_add_decision_submit"),
                ) {
                    Text("保存")
                }
            }
        }
    }
}

@Composable
private fun TopicSessionsAndArtifactsSection(
    detail: TopicDetail,
    activeSessionId: String?,
    onOpenSession: (String) -> Unit,
    onUnbindSession: (String) -> Unit,
    onDistillSession: (String) -> Unit,
) {
    Text("关联会话 (${detail.sessions.size})", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = Everforest.Grey1)
    if (detail.sessions.isEmpty()) {
        Text(
            text = "还没有关联会话，点击上方「在专题下新建会话」，或从侧边栏右键任意会话「归入专题」。",
            fontSize = 12.sp,
            color = Everforest.CommentGrey,
        )
    } else {
        for (sess in detail.sessions) {
            val isCurrent = sess.id == activeSessionId
            Surface(
                shape = RoundedCornerShape(9.dp),
                color = if (isCurrent) Everforest.Bg2 else Everforest.Bg1,
                border = BorderStroke(0.8.dp, if (isCurrent) Everforest.BoldGold.copy(alpha = 0.45f) else Everforest.Bg3),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .clickable { onOpenSession(sess.id) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    EngineGlyphIcon(engineId = sess.engineId, size = 14.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            TopicRoleBadgePill(role = sess.topicRole)
                            Text(
                                text = sess.title,
                                fontSize = 12.5.sp,
                                color = if (isCurrent) Everforest.BoldGold else Everforest.Fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = projectDirectoryShortLabel(sess.cwd),
                            fontSize = 10.5.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.AutoAwesome,
                        tint = Everforest.BoldGold,
                        contentDescription = "从该会话沉淀要点",
                        onClick = { onDistillSession(sess.id) },
                    )
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.Close,
                        tint = Everforest.Grey0,
                        contentDescription = "移出专题（恢复为独立会话）",
                        onClick = { onUnbindSession(sess.id) },
                    )
                }
            }
        }
    }

    if (detail.artifacts.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text("聚合产物 (${detail.artifacts.size})", fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = Everforest.Grey1)
        for (art in detail.artifacts.take(12)) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.Bg1,
                border = BorderStroke(0.7.dp, Everforest.Bg3),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(Icons.Rounded.Description, null, tint = Everforest.BoldGold, modifier = Modifier.size(14.dp))
                    Text(
                        text = art.title,
                        fontSize = 12.sp,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun TopicFeedbackBanner(
    text: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isError) Everforest.BgRed else Everforest.BgGreen,
        border = BorderStroke(
            0.8.dp,
            if (isError) Everforest.SoftRed.copy(alpha = 0.45f) else Everforest.Green.copy(alpha = 0.4f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = text,
                fontSize = 11.5.sp,
                color = if (isError) Everforest.SoftRed else Everforest.CodeGreen,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "关闭提示",
                tint = Everforest.Grey1,
                modifier = Modifier.size(14.dp).clickable(onClick = onDismiss),
            )
        }
    }
}

@Composable
private fun TopicSegmentChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) Everforest.Bg2 else Everforest.Bg1,
        border = BorderStroke(
            width = if (selected) 1.dp else 0.7.dp,
            color = if (selected) Everforest.Aqua.copy(alpha = 0.55f) else Everforest.Bg3,
        ),
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) Everforest.Fg else Everforest.Grey1,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun TopicChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = if (selected) Everforest.BgGreen else Everforest.Bg1,
        border = BorderStroke(
            0.8.dp,
            if (selected) Everforest.Green.copy(alpha = 0.6f) else Everforest.Bg3,
        ),
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) Everforest.CodeGreen else Everforest.Grey1,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun TopicSmallIconBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    contentDescription: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(14.5.dp),
        )
    }
}

private fun statusPillColor(status: TopicItemStatus): Pair<Color, Color> = when (status) {
    TopicItemStatus.NEEDS_CONFIRMATION -> Everforest.BgYellow to Everforest.BoldGold
    TopicItemStatus.IN_PROGRESS -> Everforest.BgBlue to Everforest.Aqua
    TopicItemStatus.WAITING -> Everforest.Bg2 to Everforest.Orange
    TopicItemStatus.PENDING_VERIFY -> Everforest.Bg2 to Everforest.Purple
    TopicItemStatus.DONE -> Everforest.BgGreen to Everforest.CodeGreen
}

internal fun TopicDetail.toTopicSummary(): TopicSummary = TopicSummary(
    id = id,
    title = title,
    goal = goal,
    primaryWorkspace = primaryWorkspace,
    linkedWorkspaces = linkedWorkspaces,
    briefPath = briefPath,
    status = status,
    pinned = pinned,
    activeWriterSessionId = activeWriterSessionId,
    sessionCount = sessionCount,
    openItemCount = openItemCount,
    needsConfirmationCount = needsConfirmationCount,
    p0Count = p0Count,
    waitingCount = waitingCount,
    decisionCount = decisionCount,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
