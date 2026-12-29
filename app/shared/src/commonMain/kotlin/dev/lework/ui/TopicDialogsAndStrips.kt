package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.*
import dev.lework.store.*

/**
 * Compact inline strip above Desktop & Mobile composers when drafting a new session bound to
 * a Topic. Displays intent-scoped `<topic_context>` preview, intent switchers, and a 1-click
 * toggle to include/omit context injection or detach back into a standalone session.
 */
@Composable
internal fun TopicDraftComposerStrip(
    binding: DraftTopicBinding,
    onSelectIntent: (TopicIntent) -> Unit,
    onToggleIncludeContext: (Boolean) -> Unit,
    onOpenTopicInspector: () -> Unit,
    onClear: () -> Unit,
) {
    var previewExpanded by remember(binding.topicId) { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg2.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.38f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("draft_topic_composer_strip"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = LeworkTopicIcon,
                    contentDescription = null,
                    tint = Everforest.Aqua,
                    modifier = Modifier.size(14.dp),
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(5.dp))
                        .clickable(onClick = onOpenTopicInspector),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "专题「${binding.topicTitle}」",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    when {
                        !binding.includeContext -> {
                            Text(
                                text = "· 仅归入专题（不注入上下文）",
                                fontSize = 10.5.sp,
                                color = Everforest.CommentGrey,
                                maxLines = 1,
                            )
                        }
                        binding.previewLoading -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(11.dp),
                                strokeWidth = 1.6.dp,
                                color = Everforest.Aqua,
                            )
                            Text("正在装配上下文…", fontSize = 10.5.sp, color = Everforest.Aqua, maxLines = 1)
                        }
                        binding.preview != null -> {
                            val chars = binding.preview.promptPrefix.length
                            Text(
                                text = "· 已装配 ${binding.preview.decisionCount} 决策 / ${binding.preview.itemCount} 待跟进 (~${chars}字)",
                                fontSize = 10.5.sp,
                                color = Everforest.CodeGreen,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (binding.includeContext && binding.preview != null) {
                    Text(
                        text = if (previewExpanded) "收起预览" else "预览",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Aqua,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .clickable { previewExpanded = !previewExpanded }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("draft_topic_preview_toggle"),
                    )
                }

                Text(
                    text = if (binding.includeContext) "跳过注入" else "携带上下文",
                    fontSize = 10.5.sp,
                    color = Everforest.Grey1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .clickable { onToggleIncludeContext(!binding.includeContext) }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                        .testTag("draft_topic_include_toggle"),
                )

                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "改为普通独立会话",
                    tint = Everforest.Grey1,
                    modifier = Modifier
                        .size(15.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(onClick = onClear)
                        .testTag("draft_topic_clear_btn"),
                )
            }

            if (binding.includeContext) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("目标：", fontSize = 10.5.sp, color = Everforest.CommentGrey)
                    for (intent in TopicIntent.entries) {
                        TopicChoiceChip(
                            label = topicIntentLabel(intent),
                            selected = binding.intent == intent,
                            onClick = { onSelectIntent(intent) },
                            modifier = Modifier.testTag("draft_topic_intent_${intent.name.lowercase()}"),
                        )
                    }
                }
            }

            if (previewExpanded && binding.includeContext && binding.preview != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.Bg0,
                    border = BorderStroke(0.7.dp, Everforest.Bg3),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .testTag("draft_topic_context_preview_box"),
                ) {
                    Column(
                        modifier = Modifier
                            .padding(8.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = binding.preview.promptPrefix,
                            fontSize = 11.sp,
                            lineHeight = 15.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Grey2,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Compact inline strip above Desktop & Mobile composers when an existing session has a queued
 * one-shot `<topic_context mode="sync">` snapshot waiting to attach to the next sent prompt.
 */
@Composable
internal fun TopicSyncComposerStrip(
    syncState: PendingTopicSyncState,
    onOpenTopicInspector: () -> Unit,
    onClear: () -> Unit,
    onApply: (() -> Unit)? = null,
) {
    var previewExpanded by remember(syncState.sessionId, syncState.preview.promptPrefix) { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgGreen.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.42f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(if (onApply != null) "topic_changes_strip" else "pending_topic_sync_strip"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = Everforest.CodeGreen,
                    modifier = Modifier.size(14.dp),
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(5.dp))
                        .clickable { if (onApply != null) previewExpanded = !previewExpanded else onOpenTopicInspector() },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = when {
                            onApply != null -> "专题有新变化"
                            syncState.preview.incremental == true -> "下条消息将携带专题变更"
                            else -> "下条消息将携带「${syncState.topicTitle}」"
                        },
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = "约 ${syncState.preview.promptPrefix.length} 字",
                        fontSize = 10.5.sp,
                        color = Everforest.CodeGreen,
                        maxLines = 1,
                    )
                }
                Text(
                    text = if (previewExpanded) "收起预览" else "预览",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Aqua,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .clickable { previewExpanded = !previewExpanded }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                        .testTag("pending_topic_sync_preview_toggle"),
                )
                if (onApply != null) {
                    Text(
                        "同步",
                        color = Everforest.BoldGold,
                        fontSize = 12.sp,
                        modifier = Modifier.clickable(onClick = onApply).padding(4.dp).testTag("topic_changes_apply"),
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = if (onApply != null) "忽略本次变化" else "取消本次专题同步",
                    tint = Everforest.Grey1,
                    modifier = Modifier
                        .size(15.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(onClick = onClear)
                        .testTag("pending_topic_sync_clear_btn"),
                )
            }
            if (previewExpanded) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.Bg0,
                    border = BorderStroke(0.7.dp, Everforest.Bg3),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .testTag("pending_topic_sync_preview_box"),
                ) {
                    Column(
                        modifier = Modifier
                            .padding(8.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = syncState.preview.promptPrefix,
                            fontSize = 11.sp,
                            lineHeight = 15.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Grey2,
                        )
                    }
                }
            }
        }
    }
}

internal data class TopicEditorRequest(
    val hostId: String?,
    val editingTopic: TopicDetail? = null,
    val initialPrimaryWorkspace: String = "",
    val initialTitle: String = "",
    val promoteSessionId: String? = null,
)

@Composable
internal fun TopicEditorDialogContent(
    request: TopicEditorRequest,
    discoveredBriefs: List<DiscoveredTopicBrief>,
    discoveringBriefs: Boolean,
    busy: Boolean,
    onDiscoverBriefs: (String) -> Unit,
    onConfirmCreate: (title: String, workspace: String, goal: String?, briefPath: String?, linkedWorkspaces: List<String>) -> Unit,
    onConfirmUpdate: (topicId: String, title: String, goal: String?, briefPath: String?, clearBriefPath: Boolean, linkedWorkspaces: List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val editing = request.editingTopic
    var title by remember(request) { mutableStateOf(editing?.title ?: request.initialTitle) }
    var workspace by remember(request) { mutableStateOf(editing?.primaryWorkspace ?: request.initialPrimaryWorkspace) }
    var goal by remember(request) { mutableStateOf(editing?.goal.orEmpty()) }
    var briefPath by remember(request) { mutableStateOf(editing?.briefPath.orEmpty()) }
    var linkedRaw by remember(request) { mutableStateOf(editing?.linkedWorkspaces?.joinToString("\n").orEmpty()) }

    LaunchedEffect(request.initialPrimaryWorkspace, editing?.primaryWorkspace) {
        val targetWs = (editing?.primaryWorkspace ?: request.initialPrimaryWorkspace).trim()
        if (targetWs.isNotEmpty()) {
            onDiscoverBriefs(targetWs)
        }
    }

    val headerText = when {
        editing != null -> "编辑专题"
        !request.promoteSessionId.isNullOrBlank() -> "将会话升级为专题"
        else -> "新建专题"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
            .testTag("topic_editor_dialog"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(headerText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Everforest.HeadingWarm)
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Rounded.Close, "关闭", tint = Everforest.Grey1, modifier = Modifier.size(16.dp))
            }
        }

        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text("专题名称") },
            placeholder = { Text("如：多端同步重构、上线前验收") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("topic_editor_title_input"),
        )

        OutlinedTextField(
            value = workspace,
            onValueChange = { workspace = it },
            label = { Text("主工作区目录") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = goal,
            onValueChange = { goal = it },
            label = { Text("核心目标（可选）") },
            placeholder = { Text("一句话说明这件事要达成的结果与边界") },
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = briefPath,
            onValueChange = { briefPath = it },
            label = { Text("绑定专题简报文件（可选，如 BRIEF.md / TASK.md）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        if (discoveringBriefs) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.6.dp, color = Everforest.Aqua)
                Text("正在扫描目录中的 BRIEF.md / TASK.md…", fontSize = 11.sp, color = Everforest.CommentGrey)
            }
        } else if (discoveredBriefs.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("发现目录简报文件（点击一键填入）：", fontSize = 11.sp, color = Everforest.CommentGrey)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (cand in discoveredBriefs.take(6)) {
                        TopicChoiceChip(
                            label = cand.path.substringAfterLast('/'),
                            selected = briefPath.trim() == cand.path,
                            onClick = {
                                briefPath = cand.path
                                if (title.isBlank()) title = cand.title
                            },
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = linkedRaw,
            onValueChange = { linkedRaw = it },
            label = { Text("关联子目录 / Worktree（可选，每行一个路径）") },
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss) { Text("取消", color = Everforest.Grey1) }
            Spacer(Modifier.width(6.dp))
            Button(
                enabled = !busy && title.trim().isNotEmpty() && workspace.trim().isNotEmpty(),
                onClick = {
                    val linked = linkedRaw.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    val cleanGoal = goal.trim().takeIf { it.isNotEmpty() }
                    val cleanBrief = briefPath.trim().takeIf { it.isNotEmpty() }
                    if (editing != null) {
                        onConfirmUpdate(
                            editing.id,
                            title.trim(),
                            cleanGoal,
                            cleanBrief,
                            cleanBrief == null && !editing.briefPath.isNullOrBlank(),
                            linked,
                        )
                    } else {
                        onConfirmCreate(title.trim(), workspace.trim(), cleanGoal, cleanBrief, linked)
                    }
                },
                modifier = Modifier.testTag("topic_editor_submit_btn"),
            ) {
                Text(if (editing != null) "保存修改" else "创建专题")
            }
        }
    }
}

@Composable
internal fun AssignSessionTopicDialogContent(
    session: SessionMeta,
    topics: List<TopicSummary>,
    busy: Boolean,
    onBind: (topicId: String?, role: TopicRole?, clearRole: Boolean) -> Unit,
    onCreateNewFromSession: () -> Unit,
    onDismiss: () -> Unit,
) {
    val activeTopics = remember(topics) { topics.filter { it.status == TopicStatus.ACTIVE } }
    val suggestedRole = remember(session.id, session.title, session.topicRole) {
        if (session.topicRole == null) inferTopicRoleFromTitleHint(session.title) else null
    }
    var selectedTopicId by remember(session.id) { mutableStateOf(session.topicId) }
    var selectedRole by remember(session.id) { mutableStateOf(session.topicRole ?: suggestedRole) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
            .testTag("assign_session_topic_dialog"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("设置所属专题", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Everforest.HeadingWarm)
                Text(
                    text = session.title,
                    fontSize = 11.5.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Rounded.Close, "关闭", tint = Everforest.Grey1, modifier = Modifier.size(16.dp))
            }
        }

        if (activeTopics.isEmpty()) {
            Text(
                text = "当前主机还没有活跃专题，你可以直接将此会话升级为一个新专题。",
                fontSize = 12.sp,
                color = Everforest.CommentGrey,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (t in activeTopics) {
                    val picked = selectedTopicId == t.id
                    Surface(
                        shape = RoundedCornerShape(9.dp),
                        color = if (picked) Everforest.Bg2 else Everforest.Bg1,
                        border = BorderStroke(
                            1.dp,
                            if (picked) Everforest.Aqua.copy(alpha = 0.6f) else Everforest.Bg3,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .clickable { selectedTopicId = t.id }
                            .testTag("assign_topic_option_${t.id}"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = LeworkTopicIcon,
                                contentDescription = null,
                                tint = if (picked) Everforest.Aqua else Everforest.Grey1,
                                modifier = Modifier.size(15.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(t.title, fontSize = 13.sp, color = Everforest.Fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = projectDirectoryShortLabel(t.primaryWorkspace),
                                    fontSize = 10.5.sp,
                                    color = Everforest.CommentGrey,
                                )
                            }
                            if (picked) {
                                Icon(Icons.Rounded.Check, null, tint = Everforest.CodeGreen, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }
            }

            if (selectedTopicId != null) {
                val roleHintText = suggestedRole?.let { r ->
                    "会话角色标记（已按标题自动建议：${topicRoleLabel(r)}，可改或清空）："
                } ?: "会话角色标记（可选，选「不指定」可清空）："
                Text(roleHintText, fontSize = 11.5.sp, color = Everforest.CommentGrey)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TopicChoiceChip(
                        label = "不指定",
                        selected = selectedRole == null,
                        onClick = { selectedRole = null },
                        modifier = Modifier.testTag("assign_role_none"),
                    )
                    for (r in TopicRole.entries) {
                        TopicChoiceChip(
                            label = topicRoleLabel(r) ?: r.name,
                            selected = selectedRole == r,
                            onClick = { selectedRole = r },
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onCreateNewFromSession) {
                    Text("+ 新建专题", color = Everforest.Aqua)
                }
                if (!session.topicId.isNullOrBlank()) {
                    TextButton(
                        enabled = !busy,
                        onClick = { onBind(null, null, false) },
                        modifier = Modifier.testTag("assign_topic_unbind_btn"),
                    ) {
                        Text("移出专题", color = Everforest.SoftRed)
                    }
                }
            }
            Button(
                enabled = !busy && selectedTopicId != null,
                onClick = { onBind(selectedTopicId, selectedRole, selectedRole == null) },
                modifier = Modifier.testTag("assign_topic_confirm_btn"),
            ) {
                Text("确认归入")
            }
        }
    }
}

@Composable
internal fun DistillToTopicDialogContent(
    topicsUi: TopicsUiState,
    topics: List<TopicSummary>,
    sessionIsBoundToTarget: Boolean,
    onSelectTopic: (String) -> Unit,
    onApply: (topicId: String, decisions: List<TopicExtractedDecisionDraft>, items: List<TopicExtractedItemDraft>, alsoBind: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeTopics = remember(topics) { topics.filter { it.status == TopicStatus.ACTIVE } }
    val result = topicsUi.distillResult
    val targetTopicId = topicsUi.distillTargetTopicId

    var selectedDecisionIdx by remember(result) {
        mutableStateOf(result?.decisions?.indices?.toSet().orEmpty())
    }
    var selectedItemIdx by remember(result) {
        mutableStateOf(result?.items?.indices?.toSet().orEmpty())
    }
    var alsoBindSession by remember(result, sessionIsBoundToTarget) {
        mutableStateOf(!sessionIsBoundToTarget)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
            .testTag("distill_to_topic_dialog"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.AutoAwesome, null, tint = Everforest.BoldGold, modifier = Modifier.size(17.dp))
                Text("沉淀会话要点到专题", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Everforest.HeadingWarm)
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Rounded.Close, "关闭", tint = Everforest.Grey1, modifier = Modifier.size(16.dp))
            }
        }

        if (activeTopics.isEmpty()) {
            Text("当前还没有活跃专题，请先在项目目录或会话右键中创建一个专题。", fontSize = 12.sp, color = Everforest.CommentGrey)
            return
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (t in activeTopics) {
                TopicChoiceChip(
                    label = t.title,
                    selected = targetTopicId == t.id,
                    onClick = { onSelectTopic(t.id) },
                )
            }
        }

        if (!topicsUi.distillError.isNullOrBlank()) {
            Text(topicsUi.distillError, fontSize = 12.sp, color = Everforest.SoftRed)
        }

        if (topicsUi.distillLoading) {
            Row(
                modifier = Modifier.padding(vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Everforest.Aqua)
                Text("正在从会话中提炼候选决策与待跟进事项…", fontSize = 12.sp, color = Everforest.Grey1)
            }
        } else if (result != null) {
            if (result.decisions.isEmpty() && result.items.isEmpty()) {
                Text(
                    text = "暂未自动识别出新的候选决策或待跟进事项，你仍可在专题概览中手动记录。",
                    fontSize = 12.sp,
                    color = Everforest.CommentGrey,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            } else {
                if (result.decisions.isNotEmpty()) {
                    Text("决策 · 写入后待确认 (${result.decisions.size})", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Everforest.Aqua)
                    result.decisions.forEachIndexed { idx, d ->
                        val checked = idx in selectedDecisionIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    selectedDecisionIdx = if (checked) selectedDecisionIdx - idx else selectedDecisionIdx + idx
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    selectedDecisionIdx = if (checked) selectedDecisionIdx - idx else selectedDecisionIdx + idx
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(d.title, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = Everforest.Fg)
                                Text(d.summary, fontSize = 11.5.sp, color = Everforest.Grey1)
                            }
                        }
                    }
                }
                if (result.items.isNotEmpty()) {
                    Text("候选待跟进 (${result.items.size})", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Everforest.BoldGold)
                    result.items.forEachIndexed { idx, item ->
                        val checked = idx in selectedItemIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    selectedItemIdx = if (checked) selectedItemIdx - idx else selectedItemIdx + idx
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    selectedItemIdx = if (checked) selectedItemIdx - idx else selectedItemIdx + idx
                                },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "[${topicItemPriorityLabel(item.priority)}] ${item.title}",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Fg,
                                )
                                if (!item.summary.isNullOrBlank()) {
                                    Text(item.summary, fontSize = 11.5.sp, color = Everforest.Grey1)
                                }
                            }
                        }
                    }
                }
            }

            if (!sessionIsBoundToTarget) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.clickable { alsoBindSession = !alsoBindSession },
                ) {
                    Checkbox(checked = alsoBindSession, onCheckedChange = { alsoBindSession = it })
                    Text("同时将当前会话归入此专题", fontSize = 12.sp, color = Everforest.Fg)
                }
            }

            val totalSelected = selectedDecisionIdx.size + selectedItemIdx.size
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) { Text("取消", color = Everforest.Grey1) }
                Spacer(Modifier.width(6.dp))
                Button(
                    enabled = !topicsUi.distillApplying && targetTopicId != null && (totalSelected > 0 || alsoBindSession),
                    onClick = {
                        val tid = targetTopicId ?: return@Button
                        val pickedDecs = result.decisions.filterIndexed { i, _ -> i in selectedDecisionIdx }
                        val pickedItems = result.items.filterIndexed { i, _ -> i in selectedItemIdx }
                        onApply(tid, pickedDecs, pickedItems, alsoBindSession)
                    },
                    modifier = Modifier.testTag("distill_apply_btn"),
                ) {
                    Text(if (topicsUi.distillApplying) "写入中…" else "写入专题 ($totalSelected)")
                }
            }
        }
    }
}

@Composable
internal fun DeleteTopicConfirmDialog(
    topicTitle: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.HeadingWarm,
        textContentColor = Everforest.Grey2,
        title = { Text("删除专题「$topicTitle」？", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Text(
                text = "仅移除专题元数据、决策与待跟进记录，不会删除任何已关联会话或本地 Markdown 文件；原会话将自动恢复为项目目录下的独立会话。",
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = Everforest.SoftRed),
                modifier = Modifier.testTag("delete_topic_confirm_btn"),
            ) {
                Text("确认删除", color = Everforest.Bg0)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = Everforest.Grey1) }
        },
    )
}
