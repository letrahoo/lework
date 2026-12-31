package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.isDesktopPlatform
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.desktop.LeworkPinIcon
import dev.lework.ui.desktop.LeworkTooltip

private enum class TopicInspectorSection(val label: String) {
    BRIEF("专题简报"),
    SESSIONS("关联会话"),
}

/** All entry points route by the inspected topic, even when another host has the active chat. */
@Composable
internal fun TopicInspectorPanel(
    state: ConsoleUiState,
    store: ConsoleStore,
    onNewSessionInTopic: (TopicSummary) -> Unit,
    onEditTopic: (TopicDetail) -> Unit,
    onRequestDeleteTopic: (TopicDetail) -> Unit,
    onNavigate: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onSync: () -> Unit = {},
    showHeaderTitle: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val host = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId
    val controller = store.topicController
    key(host, state.topicsUi.inspectedTopicId) {
        TopicInspectorSheet(
            topicsUi = state.topicsUi,
            activeSession = state.activeSession.takeIf { host == state.effectiveActiveHostId },
            otherHostName = if (host != state.effectiveActiveHostId) state.hostDisplayNameFor(host) else null,
            onRefresh = { controller.refreshInspectedTopic() },
            onNewSessionInTopic = onNewSessionInTopic,
            onOpenSession = { sid ->
                onNavigate()
                store.selectSession(sid, host)
            },
            onOpenEvidence = { source ->
                onNavigate()
                val seq = source.messageSeq
                if (seq == null) {
                    store.selectSession(source.sessionId, host)
                } else {
                    store.jumpToSearchHit(source.sessionId, seq, hostId = host, highlightQuery = "")
                }
            },
            onUnbindSession = { sid -> controller.bindSessionToTopic(sid, topicId = null, hostId = host) },
            onOpenBriefFile = { path ->
                store.openLinkedFilePreview(
                    rawTarget = path,
                    baseDirectory = state.topicsUi.inspectedTopic?.primaryWorkspace,
                    hostId = host,
                )
            },
            onSaveBrief = { tid, content -> controller.saveTopicBrief(tid, content, hostId = host) },
            onConsolidateLegacy = { detail -> controller.consolidateLegacyTrackedToBrief(detail, hostId = host) },
            onEditTopic = onEditTopic,
            onTogglePin = { controller.updateTopic(it.id, pinned = !it.pinned, hostId = host) },
            onToggleArchive = {
                val status = if (it.status == TopicStatus.ARCHIVED) TopicStatus.ACTIVE else TopicStatus.ARCHIVED
                controller.updateTopic(it.id, status = status, hostId = host)
            },
            onRequestDeleteTopic = onRequestDeleteTopic,
            onDismissFeedback = controller::clearFeedback,
            showHeaderTitle = showHeaderTitle,
            modifier = modifier,
        )
    }
}

/**
 * Simplified 2-tab Topic Inspector (`专题简报` + `关联会话`) shared by Desktop right pane and Mobile
 * bottom sheet. Treats the Markdown brief as the single source of truth while preserving any legacy
 * structured records with 1-click consolidation so nothing is ever lost.
 */
@Composable
internal fun TopicInspectorSheet(
    topicsUi: TopicsUiState,
    activeSession: SessionMeta?,
    otherHostName: String? = null,
    onRefresh: () -> Unit,
    onNewSessionInTopic: (TopicSummary) -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenEvidence: (TopicEvidenceRef) -> Unit = { onOpenSession(it.sessionId) },
    onUnbindSession: (String) -> Unit,
    onOpenBriefFile: (String) -> Unit,
    onSaveBrief: (topicId: String, briefContent: String) -> Unit,
    onConsolidateLegacy: (TopicDetail) -> Unit,
    onEditTopic: (TopicDetail) -> Unit,
    onTogglePin: (TopicDetail) -> Unit,
    onToggleArchive: (TopicDetail) -> Unit,
    onRequestDeleteTopic: (TopicDetail) -> Unit,
    onDismissFeedback: () -> Unit,
    showHeaderTitle: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val detail = topicsUi.inspectedTopic
    var selectedSection by remember(topicsUi.inspectedTopicId) { mutableStateOf(TopicInspectorSection.BRIEF) }
    var editingBrief by remember(topicsUi.inspectedTopicId) { mutableStateOf(false) }
    var briefDraft by remember(topicsUi.inspectedTopicId, detail?.briefContent) {
        mutableStateOf(detail?.briefContent.orEmpty())
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .testTag("topic_inspector_sheet")
            .then(if (detail == null) Modifier else Modifier.verticalScroll(rememberScrollState())),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showHeaderTitle) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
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
                        text = "专题简报",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.HeadingWarm,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (detail != null) {
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.Refresh,
                        tint = Everforest.Grey1,
                        contentDescription = "刷新专题",
                        onClick = onRefresh,
                    )
                }
            }
        }

        if (!topicsUi.errorText.isNullOrBlank()) {
            TopicFeedbackBanner(
                text = topicsUi.errorText,
                isError = true,
                onDismiss = onDismissFeedback,
            )
        } else if (!topicsUi.noticeText.isNullOrBlank()) {
            TopicFeedbackBanner(
                text = topicsUi.noticeText,
                isError = false,
                onDismiss = onDismissFeedback,
            )
        }

        if (topicsUi.inspectedTopicLoading && detail == null) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.dp,
                    color = Everforest.Aqua,
                )
            }
            return@Column
        }

        if (detail == null) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "在左侧选择一个专题，即可查看并编辑 Markdown 简报与关联会话。",
                    fontSize = 12.5.sp,
                    color = Everforest.CommentGrey,
                )
            }
            return@Column
        }

        // Compact Topic Header Card
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg1,
            border = BorderStroke(0.8.dp, Everforest.Bg3),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(11.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = detail.title,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.HeadingWarm,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TopicSmallIconBtn(
                        icon = LeworkPinIcon,
                        tint = if (detail.pinned) Everforest.BoldGold else Everforest.Grey1,
                        contentDescription = if (detail.pinned) "取消置顶" else "置顶专题",
                        onClick = { onTogglePin(detail) },
                    )
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.Edit,
                        tint = Everforest.Grey1,
                        contentDescription = "编辑专题设置",
                        onClick = { onEditTopic(detail) },
                    )
                    TopicSmallIconBtn(
                        icon = if (detail.status == TopicStatus.ARCHIVED) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                        tint = Everforest.Grey1,
                        contentDescription = if (detail.status == TopicStatus.ARCHIVED) "恢复专题" else "归档专题",
                        onClick = { onToggleArchive(detail) },
                    )
                    TopicSmallIconBtn(
                        icon = Icons.Rounded.DeleteOutline,
                        tint = Everforest.SoftRed,
                        contentDescription = "删除专题",
                        onClick = { onRequestDeleteTopic(detail) },
                    )
                }

                if (!otherHostName.isNullOrBlank()) {
                    Text(
                        text = "主机：$otherHostName",
                        fontSize = 11.sp,
                        color = Everforest.BoldGold,
                    )
                }

                if (!detail.goal.isNullOrBlank()) {
                    Text(
                        text = detail.goal,
                        fontSize = 12.sp,
                        color = Everforest.Fg.copy(alpha = 0.88f),
                        lineHeight = 17.sp,
                    )
                }
            }
        }

        // Clean 2-tab switcher (matches simplified prototype)
        val activeSessionsCount = detail.sessions.count { !it.archived }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TopicSegmentChip(
                label = TopicInspectorSection.BRIEF.label,
                selected = selectedSection == TopicInspectorSection.BRIEF,
                modifier = Modifier.weight(1f).testTag("topic_tab_brief"),
                onClick = { selectedSection = TopicInspectorSection.BRIEF },
            )
            TopicSegmentChip(
                label = "${TopicInspectorSection.SESSIONS.label} ($activeSessionsCount)",
                selected = selectedSection == TopicInspectorSection.SESSIONS,
                modifier = Modifier.weight(1f).testTag("topic_tab_sessions"),
                onClick = { selectedSection = TopicInspectorSection.SESSIONS },
            )
        }

        when (selectedSection) {
            TopicInspectorSection.BRIEF -> {
                TopicBriefSection(
                    detail = detail,
                    editing = editingBrief,
                    draftText = briefDraft,
                    busy = topicsUi.busy,
                    onDraftChange = { briefDraft = it },
                    onStartEdit = {
                        briefDraft = detail.briefContent?.takeIf { it.isNotBlank() }
                            ?: "# ${detail.title}\n\n## 目标\n${detail.goal?.let { "- $it\n" } ?: "- \n"}\n## 当前推进\n- [ ] \n"
                        editingBrief = true
                    },
                    onCancelEdit = {
                        briefDraft = detail.briefContent.orEmpty()
                        editingBrief = false
                    },
                    onSaveEdit = {
                        onSaveBrief(detail.id, briefDraft)
                        editingBrief = false
                    },
                    onOpenBriefFile = onOpenBriefFile,
                    onOpenEvidence = onOpenEvidence,
                    onConsolidateLegacy = { onConsolidateLegacy(detail) },
                )
            }

            TopicInspectorSection.SESSIONS -> {
                TopicSessionsAndArtifactsSection(
                    detail = detail,
                    activeSessionId = activeSession?.id,
                    onNewSessionInTopic = { onNewSessionInTopic(detail.toTopicSummary()) },
                    onOpenSession = onOpenSession,
                    onUnbindSession = onUnbindSession,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun TopicBriefSection(
    detail: TopicDetail,
    editing: Boolean,
    draftText: String,
    busy: Boolean,
    onDraftChange: (String) -> Unit,
    onStartEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSaveEdit: () -> Unit,
    onOpenBriefFile: (String) -> Unit,
    onOpenEvidence: (TopicEvidenceRef) -> Unit,
    onConsolidateLegacy: () -> Unit,
) {
    // Brief File Toolbar
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Everforest.Bg0,
        border = BorderStroke(0.7.dp, Everforest.Bg3),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Description,
                contentDescription = null,
                tint = Everforest.BoldGold,
                modifier = Modifier.size(14.dp),
            )
            val boundPath = detail.briefPath?.trim().takeIf { !it.isNullOrEmpty() }
            Text(
                text = boundPath ?: "Hub 托管简报（Markdown）",
                fontSize = 11.5.sp,
                fontFamily = if (boundPath != null) FontFamily.Monospace else FontFamily.Default,
                color = if (boundPath != null) Everforest.InlineCode else Everforest.Grey2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .then(if (boundPath != null) Modifier.clickable { onOpenBriefFile(boundPath) } else Modifier),
            )
            if (editing) {
                Text(
                    text = "取消",
                    fontSize = 11.5.sp,
                    color = Everforest.Grey1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .clickable(enabled = !busy, onClick = onCancelEdit)
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                        .testTag("topic_brief_cancel_btn"),
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = Everforest.BgGreen,
                    border = BorderStroke(0.8.dp, Everforest.Green.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = !busy, onClick = onSaveEdit)
                        .testTag("topic_brief_save_btn"),
                ) {
                    Text(
                        text = if (busy) "保存中…" else "保存",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.CodeGreen,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = Everforest.Bg1,
                    border = BorderStroke(0.7.dp, Everforest.Bg3),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onStartEdit)
                        .testTag("topic_brief_edit_btn"),
                ) {
                    Text(
                        text = "编辑原文",
                        fontSize = 11.5.sp,
                        color = Everforest.Fg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }

    if (editing) {
        OutlinedTextField(
            value = draftText,
            onValueChange = onDraftChange,
            textStyle = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = Everforest.BoldFg,
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = Everforest.BgDim,
                unfocusedContainerColor = Everforest.BgDim,
                focusedBorderColor = Everforest.BoldGold,
                unfocusedBorderColor = Everforest.Bg3,
                cursorColor = Everforest.BoldGold,
            ),
            minLines = 12,
            maxLines = 28,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("topic_brief_editor"),
        )
    } else if (!detail.briefContent.isNullOrBlank()) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg0,
            border = BorderStroke(0.7.dp, Everforest.Bg3),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("topic_brief_markdown"),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                EverforestMarkdownContent(markdown = detail.briefContent)
                if (detail.briefTruncated == true) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "内容超过 128 KB 预览上限，点击上方路径查看完整文件。",
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                    )
                }
            }
        }
    } else {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg0,
            border = BorderStroke(0.7.dp, Everforest.Bg3),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "暂无专题简报。你可以直接编写 Markdown，或在对话中让总控会话通过 lework MCP 维护这份真相文件。",
                    fontSize = 12.sp,
                    color = Everforest.CommentGrey,
                    lineHeight = 17.sp,
                )
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.BgGreen,
                    border = BorderStroke(0.8.dp, Everforest.Green.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .clickable(onClick = onStartEdit)
                        .testTag("topic_brief_start_btn"),
                ) {
                    Text(
                        text = "开始编写简报",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.CodeGreen,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }

    // Zero-data-loss preservation card: whenever legacy structured items/decisions exist on a
    // topic (bound BRIEF.md or Hub-hosted), keep them visible read-only with evidence jumps and
    // non-destructive copy-to-brief so ordinary brief edits never hide or consume tracked records.
    val hasLegacyTracked = detail.items.isNotEmpty() || detail.decisions.isNotEmpty()
    if (hasLegacyTracked) {
        val totalLegacy = detail.items.size + detail.decisions.size
        val itemTitleById = detail.items.associate { it.id to it.title }
        val canCopyToBrief = buildConsolidatedTopicBriefMarkdown(detail).trim() != detail.briefContent?.trim().orEmpty()
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.BgYellow.copy(alpha = 0.32f),
            border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.4f)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("topic_legacy_preservation_card"),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "历史待跟进与决策（$totalLegacy 条 · 只读保留）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldGold,
                    )
                    if (canCopyToBrief) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.BgGreen,
                            border = BorderStroke(0.8.dp, Everforest.Green.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = !busy, onClick = onConsolidateLegacy)
                                .testTag("topic_consolidate_legacy_btn"),
                        ) {
                            Text(
                                text = "复制到简报",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = Everforest.CodeGreen,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
                for (item in detail.items) {
                    val source = item.evidence.lastOrNull()
                    val muted = item.status == TopicItemStatus.DONE
                    val metaParts = buildList {
                        val blockers = item.blockedByIds
                            .map { id -> itemTitleById[id] ?: id }
                            .filter { it.isNotBlank() }
                            .joinToString("、")
                        if (blockers.isNotEmpty()) add("依赖：$blockers")
                        item.waitingFor?.trim()?.takeIf { it.isNotEmpty() }?.let { add("等待：$it") }
                        item.acceptanceCriteria?.trim()?.takeIf { it.isNotEmpty() }?.let { add("验收：$it") }
                        if (item.evidence.isNotEmpty()) {
                            add("出处：${item.evidence.joinToString("；", transform = ::formatTopicEvidenceRef)}")
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(Everforest.Bg0.copy(alpha = 0.7f))
                            .then(if (source != null) Modifier.clickable { onOpenEvidence(source) } else Modifier)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "${item.priority.name}/${topicItemStatusLabel(item.status)}",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = when {
                                    muted -> Everforest.Grey1
                                    item.priority == TopicItemPriority.P0 -> Everforest.SoftRed
                                    else -> Everforest.BoldGold
                                },
                            )
                            Text(
                                text = item.title,
                                fontSize = 11.5.sp,
                                color = if (muted) Everforest.Grey1 else Everforest.Fg,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (metaParts.isNotEmpty()) {
                            Text(
                                text = metaParts.joinToString(" · "),
                                fontSize = 10.5.sp,
                                color = Everforest.CommentGrey,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                for (dec in detail.decisions) {
                    val source = dec.evidence.lastOrNull()
                    val muted = dec.status == TopicDecisionStatus.SUPERSEDED
                    val metaParts = buildList {
                        dec.rationale?.trim()?.takeIf { it.isNotEmpty() }?.let { add("依据：$it") }
                        if (dec.evidence.isNotEmpty()) {
                            add("出处：${dec.evidence.joinToString("；", transform = ::formatTopicEvidenceRef)}")
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(Everforest.Bg0.copy(alpha = 0.7f))
                            .then(if (source != null) Modifier.clickable { onOpenEvidence(source) } else Modifier)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = topicDecisionStatusLabel(dec.status),
                                fontSize = 10.sp,
                                color = if (muted) Everforest.Grey1 else Everforest.Aqua,
                            )
                            Text(
                                text = "${dec.title}：${dec.summary}",
                                fontSize = 11.5.sp,
                                color = if (muted) Everforest.Grey1 else Everforest.Fg,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (metaParts.isNotEmpty()) {
                            Text(
                                text = metaParts.joinToString(" · "),
                                fontSize = 10.5.sp,
                                color = Everforest.CommentGrey,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Text(
                    text = "原始结构化记录保持只读留存，任何简报编辑都不会清空历史事项。",
                    fontSize = 10.sp,
                    color = Everforest.CommentGrey,
                )
            }
        }
    }

    Text(
        text = "唯一真相：普通 Markdown 文件 · 0 后台自动对账",
        fontSize = 10.5.sp,
        color = Everforest.Grey0,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun TopicSessionsAndArtifactsSection(
    detail: TopicDetail,
    activeSessionId: String?,
    onNewSessionInTopic: () -> Unit,
    onOpenSession: (String) -> Unit,
    onUnbindSession: (String) -> Unit,
) {
    if (!detail.concurrentWriterWarning.isNullOrBlank()) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = Everforest.BgYellow.copy(alpha = 0.45f),
            border = BorderStroke(0.7.dp, Everforest.BoldGold.copy(alpha = 0.4f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = detail.concurrentWriterWarning,
                fontSize = 11.5.sp,
                color = Everforest.BoldGold,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "关联会话 (${detail.sessions.size})",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.Grey1,
        )
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = Everforest.BgGreen,
            border = BorderStroke(0.8.dp, Everforest.Green.copy(alpha = 0.45f)),
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onNewSessionInTopic)
                .testTag("topic_btn_new_session"),
        ) {
            Text(
                text = "+ 新建会话",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.CodeGreen,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }

    if (detail.sessions.isEmpty()) {
        Text(
            text = "该专题暂无关联会话，点击右上角新建，或在任意会话中归入此专题。",
            fontSize = 12.sp,
            color = Everforest.CommentGrey,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    }

    for (sess in detail.sessions) {
        val isCurrent = sess.id == activeSessionId
        val dotColor = when (sess.state) {
            SessionState.RUNNING -> Everforest.Green
            SessionState.WAITING_PERMISSION -> Everforest.BoldGold
            SessionState.ERROR -> Everforest.SoftRed
            else -> Everforest.Grey0
        }
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (isCurrent) Everforest.Bg2 else Everforest.Bg1,
            border = BorderStroke(
                width = if (isCurrent) 1.dp else 0.7.dp,
                color = if (isCurrent) Everforest.Green.copy(alpha = 0.55f) else Everforest.Bg3,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable { onOpenSession(sess.id) }
                .testTag("topic_session_row_${sess.id}"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = sess.title,
                            fontSize = 12.5.sp,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isCurrent) Everforest.BoldFg else Everforest.Fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        TopicRoleBadgePill(sess.topicRole)
                    }
                    Text(
                        text = sess.engineId,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Grey1,
                    )
                }
                TopicSmallIconBtn(
                    icon = Icons.Rounded.Close,
                    tint = Everforest.Grey1,
                    contentDescription = "移出专题（恢复为独立会话）",
                    onClick = { onUnbindSession(sess.id) },
                )
            }
        }
    }

    if (detail.artifacts.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text(
            text = "聚合产物 (${detail.artifacts.size})",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.Grey1,
        )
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
                    Icon(
                        imageVector = Icons.Rounded.Description,
                        contentDescription = null,
                        tint = Everforest.BoldGold,
                        modifier = Modifier.size(14.dp),
                    )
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
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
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
    LeworkTooltip(label = contentDescription, enabled = isDesktopPlatform()) {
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
    doneItemCount = doneItemCount,
    pendingVerifyCount = pendingVerifyCount,
    needsConfirmationCount = needsConfirmationCount,
    p0Count = p0Count,
    waitingCount = waitingCount,
    decisionCount = decisionCount,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
