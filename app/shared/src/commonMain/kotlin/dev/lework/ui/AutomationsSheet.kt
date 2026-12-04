package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.epochMillis
import dev.lework.protocol.*
import dev.lework.store.ConsoleUiState
import dev.lework.store.canStartTask

private enum class AutomationsTab {
    TASKS,
    INBOX,
    HISTORY,
}

@Composable
internal fun AutomationsSheet(
    state: ConsoleUiState,
    onRefresh: () -> Unit,
    onUpsertAutomation: (AutomationInput, () -> Unit) -> Unit,
    onDeleteAutomation: (String) -> Unit,
    onToggleAutomation: (String, Boolean) -> Unit,
    onRunNow: (String) -> Unit,
    onCancelRun: (String) -> Unit,
    onMarkRunReviewed: (String?, Boolean) -> Unit,
    onOpenRunSession: (String) -> Unit,
    onClearError: () -> Unit,
) {
    var activeTab by remember {
        mutableStateOf(
            if (state.automationInboxCount > 0 && state.automations.isNotEmpty()) {
                AutomationsTab.INBOX
            } else {
                AutomationsTab.TASKS
            },
        )
    }
    var editingTarget by remember { mutableStateOf<AutomationDefinition?>(null) }
    var isCreatingNew by remember { mutableStateOf(false) }
    var historyFilterAutomationId by remember { mutableStateOf<String?>(null) }
    var confirmingDeleteTarget by remember { mutableStateOf<AutomationDefinition?>(null) }
    val showEditor = isCreatingNew || editingTarget != null

    ModalEscapeEffect(
        enabled = showEditor && confirmingDeleteTarget == null,
        onDismiss = {
            isCreatingNew = false
            editingTarget = null
        },
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 440.dp, max = 680.dp)
            .padding(horizontal = 16.dp)
            .padding(bottom = 20.dp)
            .testTag("automations_sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!state.automationSupported) {
            AutomationsUnsupportedBanner(hostName = state.activeHostDisplayName)
            return@Column
        }

        if (showEditor) {
            AutomationEditorView(
                state = state,
                editing = editingTarget,
                busy = state.automationActionBusyId != null,
                errorText = state.automationError,
                onBack = {
                    onClearError()
                    isCreatingNew = false
                    editingTarget = null
                },
                onSave = { input ->
                    onUpsertAutomation(input) {
                        isCreatingNew = false
                        editingTarget = null
                        activeTab = AutomationsTab.TASKS
                    }
                },
            )
            return@Column
        }

        // ── Header ──
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "定时任务",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                )
                Text(
                    text = "由 ${state.activeHostDisplayName} 后台常驻调度 · 时区 ${state.automationHostTimezone}",
                    fontSize = 11.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.Bg2,
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !state.automationsLoading) { onRefresh() }
                        .testTag("automations_btn_refresh"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (state.automationsLoading) {
                            CircularProgressIndicator(
                                color = Everforest.Green,
                                strokeWidth = 1.8.dp,
                                modifier = Modifier.size(14.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "刷新定时任务",
                                tint = Everforest.Grey2,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgGreen,
                    border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.55f)),
                    modifier = Modifier
                        .height(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            onClearError()
                            editingTarget = null
                            isCreatingNew = true
                        }
                        .testTag("automations_btn_new"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            tint = Everforest.Green,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = "新建任务",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.Green,
                        )
                    }
                }
            }
        }

        if (!state.automationError.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.BgRed,
                border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = Everforest.Red,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = state.automationError,
                        fontSize = 11.5.sp,
                        color = Everforest.SoftRed,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭提示",
                        tint = Everforest.Grey1,
                        modifier = Modifier
                            .size(15.dp)
                            .clickable { onClearError() },
                    )
                }
            }
        }

        // ── Segmented Tabs: 任务列表 · 待查看 · 运行记录 ──
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AutomationTabPill(
                label = "任务列表",
                badgeCount = state.automations.size,
                highlightBadge = false,
                selected = activeTab == AutomationsTab.TASKS,
                testTag = "automations_tab_tasks",
                onClick = { activeTab = AutomationsTab.TASKS },
            )
            AutomationTabPill(
                label = "待查看",
                badgeCount = state.automationInboxCount,
                highlightBadge = state.automationInboxCount > 0,
                selected = activeTab == AutomationsTab.INBOX,
                testTag = "automations_tab_inbox",
                onClick = { activeTab = AutomationsTab.INBOX },
            )
            AutomationTabPill(
                label = "运行记录",
                badgeCount = state.automationRuns.size,
                highlightBadge = false,
                selected = activeTab == AutomationsTab.HISTORY,
                testTag = "automations_tab_history",
                onClick = {
                    historyFilterAutomationId = null
                    activeTab = AutomationsTab.HISTORY
                },
            )
        }

        // ── Tab Body ──
        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (activeTab) {
                AutomationsTab.TASKS -> {
                    if (state.automations.isEmpty()) {
                        AutomationsEmptyTasksCard(
                            onCreateNew = {
                                onClearError()
                                editingTarget = null
                                isCreatingNew = true
                            },
                        )
                    } else {
                        val nowMs = remember(state.automations, state.automationRuns) { epochMillis() }
                        for (item in state.automations) {
                            val activeRun = state.automationRuns.firstOrNull {
                                it.automationId == item.id && isAutomationRunActive(it.status)
                            }
                            AutomationDefinitionCard(
                                item = item,
                                activeRun = activeRun,
                                busy = state.automationActionBusyId == item.id ||
                                    (activeRun != null && state.automationActionBusyId == activeRun.id),
                                nowMs = nowMs,
                                onToggle = { nextEnabled -> onToggleAutomation(item.id, nextEnabled) },
                                onRunNow = { onRunNow(item.id) },
                                onCancelRun = { runId -> onCancelRun(runId) },
                                onEdit = {
                                    onClearError()
                                    editingTarget = item
                                    isCreatingNew = false
                                },
                                onViewRuns = {
                                    historyFilterAutomationId = item.id
                                    activeTab = AutomationsTab.HISTORY
                                },
                                onDelete = { confirmingDeleteTarget = item },
                            )
                        }
                    }
                }
                AutomationsTab.INBOX -> {
                    val inboxRuns = state.automationRuns.filter { it.needsReview && it.reviewedAt == null }
                    if (inboxRuns.isEmpty()) {
                        AutomationsEmptyInboxCard()
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "共 ${inboxRuns.size} 条结果需要你查看或处理",
                                fontSize = 11.5.sp,
                                color = Everforest.BoldGold,
                            )
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = Everforest.Bg2,
                                border = BorderStroke(1.dp, Everforest.Bg3),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .clickable { onMarkRunReviewed(null, true) }
                                    .testTag("automations_btn_mark_all_reviewed"),
                            ) {
                                Text(
                                    text = "全部标记已处理",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Fg,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                )
                            }
                        }
                        for (run in inboxRuns) {
                            AutomationRunCard(
                                run = run,
                                busy = state.automationActionBusyId == run.id,
                                onOpenSession = { sid -> onOpenRunSession(sid) },
                                onMarkReviewed = { onMarkRunReviewed(run.id, false) },
                                onCancel = { onCancelRun(run.id) },
                            )
                        }
                    }
                }
                AutomationsTab.HISTORY -> {
                    val filteredRuns = if (historyFilterAutomationId != null) {
                        state.automationRuns.filter { it.automationId == historyFilterAutomationId }
                    } else {
                        state.automationRuns
                    }
                    if (historyFilterAutomationId != null) {
                        val filterName = state.automations.firstOrNull { it.id == historyFilterAutomationId }?.name
                            ?: historyFilterAutomationId
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "筛选任务：$filterName",
                                fontSize = 11.5.sp,
                                color = Everforest.CodeGreen,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "查看全部",
                                fontSize = 11.5.sp,
                                color = Everforest.BoldGold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { historyFilterAutomationId = null }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (filteredRuns.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Everforest.Bg0,
                            border = BorderStroke(1.dp, Everforest.Bg2),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.History,
                                    contentDescription = null,
                                    tint = Everforest.CommentGrey,
                                    modifier = Modifier.size(22.dp),
                                )
                                Text(
                                    text = "暂无运行记录",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Fg,
                                )
                                Text(
                                    text = "定时任务到达执行时间，或你点击「立即运行」后，结果会展示在这里。",
                                    fontSize = 11.5.sp,
                                    color = Everforest.CommentGrey,
                                )
                            }
                        }
                    } else {
                        for (run in filteredRuns) {
                            AutomationRunCard(
                                run = run,
                                busy = state.automationActionBusyId == run.id,
                                onOpenSession = { sid -> onOpenRunSession(sid) },
                                onMarkReviewed = if (run.needsReview && run.reviewedAt == null) {
                                    { onMarkRunReviewed(run.id, false) }
                                } else {
                                    null
                                },
                                onCancel = { onCancelRun(run.id) },
                            )
                        }
                    }
                }
            }
        }
    }

    val deleteTarget = confirmingDeleteTarget
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { confirmingDeleteTarget = null },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            title = {
                Text(
                    text = "删除定时任务「${deleteTarget.name}」？",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = "删除后将停止后续定时调度；历史上已经产生的会话记录、代码变更与独立分支会被安全保留。",
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingDeleteTarget = null
                        onDeleteAutomation(deleteTarget.id)
                    },
                ) {
                    Text("确认删除", color = Everforest.Red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingDeleteTarget = null }) {
                    Text("取消", color = Everforest.Grey2)
                }
            },
        )
    }
}

@Composable
private fun AutomationTabPill(
    label: String,
    badgeCount: Int,
    highlightBadge: Boolean,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) Everforest.Bg2 else Everforest.Bg0,
        border = BorderStroke(
            1.dp,
            if (selected) Everforest.Green.copy(alpha = 0.5f) else Everforest.Bg3,
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) Everforest.Fg else Everforest.Grey2,
            )
            if (badgeCount > 0) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (highlightBadge) Everforest.BgYellow else Everforest.Bg3,
                ) {
                    Text(
                        text = "$badgeCount",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (highlightBadge) Everforest.BoldGold else Everforest.Grey2,
                        modifier = Modifier.padding(horizontal = 5.5.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun AutomationsUnsupportedBanner(hostName: String) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Schedule,
                    contentDescription = null,
                    tint = Everforest.BoldGold,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "当前主机版本暂不支持定时任务",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                )
            }
            Text(
                text = "Lework Hub 主机「$hostName」尚未升级到支持定时任务的版本。请在主机更新并重启 Hub 服务后再打开此面板。",
                fontSize = 12.sp,
                color = Everforest.CommentGrey,
                lineHeight = 18.sp,
            )
        }
    }
}

@Composable
private fun AutomationsEmptyTasksCard(onCreateNew: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("automations_empty_tasks"),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Schedule,
                contentDescription = null,
                tint = Everforest.Green,
                modifier = Modifier.size(28.dp),
            )
            Text(
                text = "还没有定时任务",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.Fg,
            )
            Text(
                text = "让 AI 按计划在后台帮你做每日提交汇总、测试回归或代码巡检；有发现时再通知你，无异常静默归档。",
                fontSize = 12.sp,
                color = Everforest.CommentGrey,
                lineHeight = 18.sp,
            )
            Spacer(Modifier.height(2.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.BgGreen,
                border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.55f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onCreateNew)
                    .testTag("automations_empty_btn_create"),
            ) {
                Text(
                    text = "创建第一个定时任务",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Green,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@Composable
private fun AutomationsEmptyInboxCard() {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("automations_empty_inbox"),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircleOutline,
                contentDescription = null,
                tint = Everforest.CodeGreen,
                modifier = Modifier.size(26.dp),
            )
            Text(
                text = "暂无待查看事项",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.Fg,
            )
            Text(
                text = "无异常的定时巡检已自动静默归档到「运行记录」；产生代码变更、风险发现或执行异常的结果会汇总在这里。",
                fontSize = 11.5.sp,
                color = Everforest.CommentGrey,
                lineHeight = 17.sp,
            )
        }
    }
}

@Composable
private fun AutomationDefinitionCard(
    item: AutomationDefinition,
    activeRun: AutomationRun?,
    busy: Boolean,
    nowMs: Long,
    onToggle: (Boolean) -> Unit,
    onRunNow: () -> Unit,
    onCancelRun: (String) -> Unit,
    onEdit: () -> Unit,
    onViewRuns: () -> Unit,
    onDelete: () -> Unit,
) {
    val scheduleText = remember(item.schedule) { describeAutomationScheduleZh(item.schedule) }
    val nextHint = remember(item.nextRunAt, nowMs) {
        if (item.enabled) formatNextRunHintZh(item.nextRunAt, nowMs) else null
    }
    val workspaceName = remember(item.cwd) {
        item.cwd.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { item.cwd }
    }

    Surface(
        shape = RoundedCornerShape(11.dp),
        color = Everforest.Bg0,
        border = BorderStroke(
            1.dp,
            when {
                activeRun != null -> Everforest.Green.copy(alpha = 0.55f)
                !item.pausedReason.isNullOrBlank() && !item.enabled -> Everforest.BoldGold.copy(alpha = 0.4f)
                else -> Everforest.Bg2
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("automation_card_${item.id}"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        activeRun != null -> Everforest.Green
                                        item.enabled -> Everforest.CodeGreen
                                        else -> Everforest.Grey0
                                    },
                                ),
                        )
                        Text(
                            text = item.name,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (item.enabled) Everforest.Fg else Everforest.Grey2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = buildString {
                            append(scheduleText)
                            if (nextHint != null) append(" · 下次 $nextHint")
                        },
                        fontSize = 11.5.sp,
                        color = if (item.enabled) Everforest.BoldGold else Everforest.CommentGrey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Switch(
                    checked = item.enabled,
                    enabled = !busy,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Everforest.Bg0,
                        checkedTrackColor = Everforest.Green,
                        uncheckedThumbColor = Everforest.Grey2,
                        uncheckedTrackColor = Everforest.Bg2,
                        uncheckedBorderColor = Everforest.Bg3,
                    ),
                    modifier = Modifier.testTag("automation_toggle_${item.id}"),
                )
            }

            // Metadata chips row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallMetaChip(text = workspaceName, tint = Everforest.Aqua)
                SmallMetaChip(
                    text = if (item.workspaceStrategy == AutomationWorkspaceStrategy.WORKTREE) "独立分支" else "当前目录",
                    tint = if (item.workspaceStrategy == AutomationWorkspaceStrategy.WORKTREE) Everforest.CodeGreen else Everforest.Grey2,
                )
                SmallMetaChip(text = modeDisplayLabel(item.mode), tint = modeAccentColor(item.mode))
                if (!item.engineId.isNullOrBlank()) {
                    SmallMetaChip(
                        text = buildString {
                            append(shortEngineLabel(item.engineId))
                            if (!item.modelId.isNullOrBlank()) append(" · ${item.modelId}")
                        },
                        tint = engineAccentColor(item.engineId),
                    )
                }
                if (item.smartTriage) {
                    SmallMetaChip(text = "智能降噪", tint = Everforest.CommentGrey)
                }
            }

            if (!item.pausedReason.isNullOrBlank() && !item.enabled) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.BgYellow.copy(alpha = 0.7f),
                    border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "已暂停：${item.pausedReason}",
                        fontSize = 11.sp,
                        color = Everforest.BoldGold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    )
                }
            }

            if (item.lastRunStatus != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatusBadge(status = item.lastRunStatus)
                    Text(
                        text = item.lastRunSummary?.takeIf { it.isNotBlank() } ?: "上次运行完成",
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (activeRun != null) {
                        SmallActionButton(
                            label = "停止运行",
                            icon = Icons.Rounded.Stop,
                            tint = Everforest.Red,
                            bg = Everforest.BgRed,
                            enabled = !busy,
                            testTag = "automation_stop_${item.id}",
                            onClick = { onCancelRun(activeRun.id) },
                        )
                    } else {
                        SmallActionButton(
                            label = "立即运行",
                            icon = Icons.Rounded.PlayArrow,
                            tint = Everforest.Green,
                            bg = Everforest.BgGreen,
                            enabled = !busy,
                            testTag = "automation_run_${item.id}",
                            onClick = onRunNow,
                        )
                    }
                    SmallActionButton(
                        label = "编辑",
                        icon = Icons.Rounded.Edit,
                        tint = Everforest.Fg,
                        bg = Everforest.Bg2,
                        enabled = !busy,
                        testTag = "automation_edit_${item.id}",
                        onClick = onEdit,
                    )
                    SmallActionButton(
                        label = "记录",
                        icon = Icons.Rounded.History,
                        tint = Everforest.Grey2,
                        bg = Everforest.Bg2,
                        enabled = !busy,
                        testTag = "automation_history_${item.id}",
                        onClick = onViewRuns,
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "删除定时任务",
                    tint = Everforest.Grey1,
                    modifier = Modifier
                        .size(20.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(enabled = !busy, onClick = onDelete)
                        .testTag("automation_delete_${item.id}"),
                )
            }
        }
    }
}

@Composable
private fun AutomationRunCard(
    run: AutomationRun,
    busy: Boolean,
    onOpenSession: (String) -> Unit,
    onMarkReviewed: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    val active = isAutomationRunActive(run.status)
    val timeLabel = remember(run.startedAt) { formatMessageTimestamp(run.startedAt) }
    val durLabel = remember(run.durationMs) { formatRunDurationZh(run.durationMs) }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg0,
        border = BorderStroke(
            1.dp,
            if (run.needsReview && run.reviewedAt == null) {
                Everforest.BoldGold.copy(alpha = 0.45f)
            } else {
                Everforest.Bg2
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("automation_run_card_${run.id}"),
    ) {
        Column(
            modifier = Modifier.padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    StatusBadge(status = run.status)
                    Text(
                        text = run.automationName,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = buildString {
                        append(timeLabel)
                        if (durLabel.isNotEmpty()) append(" · $durLabel")
                    },
                    fontSize = 10.5.sp,
                    color = Everforest.CommentGrey,
                )
            }

            val detailText = run.summary?.takeIf { it.isNotBlank() } ?: run.error?.takeIf { it.isNotBlank() }
            if (detailText != null) {
                Text(
                    text = detailText,
                    fontSize = 12.sp,
                    color = if (run.status == AutomationRunStatus.FAILED || run.status == AutomationRunStatus.TIMED_OUT) {
                        Everforest.SoftRed
                    } else {
                        Everforest.Grey2
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 17.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    SmallMetaChip(text = automationTriggerLabel(run.trigger), tint = Everforest.CommentGrey)
                    if ((run.changedFilesCount ?: 0) > 0) {
                        SmallMetaChip(text = "变更 ${run.changedFilesCount} 文件", tint = Everforest.BoldGold)
                    }
                    if (!run.worktreeBranch.isNullOrBlank() && run.worktreeCleanedUp != true) {
                        SmallMetaChip(text = run.worktreeBranch, tint = Everforest.CodeGreen)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (active) {
                        SmallActionButton(
                            label = "停止",
                            icon = Icons.Rounded.Stop,
                            tint = Everforest.Red,
                            bg = Everforest.BgRed,
                            enabled = !busy,
                            onClick = onCancel,
                        )
                    }
                    if (onMarkReviewed != null) {
                        SmallActionButton(
                            label = "已处理",
                            icon = Icons.Rounded.Done,
                            tint = Everforest.CodeGreen,
                            bg = Everforest.Bg2,
                            enabled = !busy,
                            testTag = "automation_mark_reviewed_${run.id}",
                            onClick = onMarkReviewed,
                        )
                    }
                    if (!run.sessionId.isNullOrBlank()) {
                        SmallActionButton(
                            label = "查看会话",
                            icon = Icons.AutoMirrored.Rounded.OpenInNew,
                            tint = Everforest.BoldGold,
                            bg = Everforest.BgYellow.copy(alpha = 0.7f),
                            enabled = !busy,
                            testTag = "automation_open_session_${run.id}",
                            onClick = { onOpenSession(run.sessionId) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.AutomationEditorView(
    state: ConsoleUiState,
    editing: AutomationDefinition?,
    busy: Boolean,
    errorText: String?,
    onBack: () -> Unit,
    onSave: (AutomationInput) -> Unit,
) {
    val nowMs = remember { epochMillis() }
    val initialDraft = remember(editing) {
        if (editing != null) {
            parseScheduleToDraft(editing.schedule, nowMs)
        } else {
            AutomationScheduleDraft(
                preset = AutomationSchedulePreset.DAILY,
                hour = 9,
                minute = 30,
                onceRunAtMs = computeOnceQuickTimestamp("1h", nowMs),
            )
        }
    }

    var name by remember(editing) { mutableStateOf(editing?.name ?: "") }
    var prompt by remember(editing) { mutableStateOf(editing?.prompt ?: "") }
    var scheduleDraft by remember(editing) { mutableStateOf(initialDraft) }
    var cwd by remember(editing) {
        mutableStateOf(
            editing?.cwd
                ?: state.selectedWorkspacePath.takeIf { it.isNotBlank() }
                ?: state.workspaces.firstOrNull()?.path.orEmpty(),
        )
    }
    var workspaceStrategy by remember(editing) {
        mutableStateOf(editing?.workspaceStrategy ?: AutomationWorkspaceStrategy.WORKTREE)
    }
    var autoCleanupCleanWorktree by remember(editing) {
        mutableStateOf(editing?.autoCleanupCleanWorktree ?: true)
    }
    var mode by remember(editing) {
        mutableStateOf(editing?.mode ?: SessionMode.AUTO)
    }
    var engineId by remember(editing) { mutableStateOf(editing?.engineId ?: "") }
    var modelId by remember(editing) { mutableStateOf(editing?.modelId ?: "") }
    var permissionPolicy by remember(editing) {
        mutableStateOf(editing?.permissionPolicy ?: AutomationPermissionPolicy.REMOTE_APPROVAL)
    }
    var smartTriage by remember(editing) { mutableStateOf(editing?.smartTriage ?: true) }
    var notifyPolicy by remember(editing) {
        mutableStateOf(editing?.notifyPolicy ?: AutomationNotifyPolicy.NEEDS_ATTENTION)
    }
    var sessionStrategy by remember(editing) {
        mutableStateOf(editing?.sessionStrategy ?: AutomationSessionStrategy.FRESH)
    }
    var timeoutMinutes by remember(editing) {
        mutableStateOf(((editing?.timeoutSec ?: 900) / 60).coerceIn(5, 120))
    }
    var overlapPolicy by remember(editing) {
        mutableStateOf(editing?.overlapPolicy ?: AutomationOverlapPolicy.SKIP)
    }
    var missedRunPolicy by remember(editing) {
        mutableStateOf(editing?.missedRunPolicy ?: AutomationMissedRunPolicy.SKIP)
    }
    var maxFailures by remember(editing) { mutableStateOf(editing?.maxConsecutiveFailures ?: 3) }
    var showAdvanced by remember(editing) { mutableStateOf(false) }
    var localValidationError by remember { mutableStateOf<String?>(null) }

    val nameFocusRequester = remember { FocusRequester() }
    LaunchedEffect(editing) {
        if (editing == null) {
            runCatching { nameFocusRequester.requestFocus() }
        }
    }

    val readyEngines = remember(state.engines) {
        state.engines.filter { it.canStartTask }
    }
    val selectedEngineInfo = remember(readyEngines, engineId) {
        readyEngines.firstOrNull { it.id == engineId }
    }

    // Header
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .clickable(onClick = onBack)
                .padding(end = 6.dp, top = 2.dp, bottom = 2.dp)
                .testTag("automation_editor_back"),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "返回列表",
                tint = Everforest.Grey2,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (editing == null) "新建定时任务" else "编辑定时任务",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.Fg,
            )
        }

        Surface(
            shape = RoundedCornerShape(8.dp),
            color = Everforest.BgGreen,
            border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.6f)),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = !busy) {
                    val cleanName = name.trim()
                    val cleanPrompt = prompt.trim()
                    val cleanCwd = cwd.trim()
                    if (cleanName.isEmpty()) {
                        localValidationError = "请填写任务名称"
                        return@clickable
                    }
                    if (cleanPrompt.isEmpty()) {
                        localValidationError = "请填写任务内容描述"
                        return@clickable
                    }
                    if (cleanCwd.isEmpty()) {
                        localValidationError = "请选择或填写目标工作区目录"
                        return@clickable
                    }
                    val schedule = buildScheduleFromDraft(scheduleDraft, state.automationHostTimezone)
                    if (schedule.kind == AutomationScheduleKind.RECURRING && schedule.cron.isNullOrBlank()) {
                        localValidationError = "请填写有效的定时周期表达式"
                        return@clickable
                    }
                    localValidationError = null
                    val selectedModelSpec = selectedEngineInfo?.models?.firstOrNull { it.id == modelId }
                    onSave(
                        AutomationInput(
                            id = editing?.id,
                            name = cleanName,
                            prompt = cleanPrompt,
                            enabled = editing?.enabled ?: true,
                            schedule = schedule,
                            cwd = cleanCwd,
                            engineId = engineId.takeIf { it.isNotBlank() },
                            providerId = selectedModelSpec?.providerId,
                            modelId = modelId.takeIf { it.isNotBlank() && engineId.isNotBlank() },
                            mode = mode,
                            workspaceStrategy = workspaceStrategy,
                            autoCleanupCleanWorktree = autoCleanupCleanWorktree,
                            sessionStrategy = sessionStrategy,
                            permissionPolicy = permissionPolicy,
                            timeoutSec = timeoutMinutes * 60,
                            overlapPolicy = overlapPolicy,
                            missedRunPolicy = missedRunPolicy,
                            smartTriage = smartTriage,
                            notifyPolicy = notifyPolicy,
                            maxConsecutiveFailures = maxFailures,
                        ),
                    )
                }
                .testTag("automation_editor_save"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        color = Everforest.Green,
                        strokeWidth = 1.8.dp,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = if (editing == null) "创建并启用" else "保存修改",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Green,
                )
            }
        }
    }

    val displayedError = localValidationError ?: errorText
    if (!displayedError.isNullOrBlank()) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = Everforest.BgRed,
            border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = displayedError,
                fontSize = 11.5.sp,
                color = Everforest.SoftRed,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f, fill = false)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Starter Templates strip (only when creating a new automation — UX Principle 2)
        if (editing == null) {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "常用场景模板（点击一键填入）",
                    fontSize = 11.sp,
                    color = Everforest.CommentGrey,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    for (tpl in AUTOMATION_STARTER_TEMPLATES) {
                        Surface(
                            shape = RoundedCornerShape(9.dp),
                            color = Everforest.Bg0,
                            border = BorderStroke(1.dp, Everforest.Bg3),
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .clickable {
                                    name = tpl.title
                                    prompt = tpl.prompt
                                    mode = tpl.mode
                                    workspaceStrategy = tpl.workspaceStrategy
                                    smartTriage = tpl.smartTriage
                                    scheduleDraft = scheduleDraft.copy(
                                        preset = tpl.preset,
                                        hour = tpl.hour,
                                        minute = tpl.minute,
                                        weekdays = tpl.weekdays,
                                        onceRunAtMs = computeOnceQuickTimestamp("tonight22"),
                                    )
                                }
                                .testTag("automation_template_${tpl.id}"),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = tpl.title,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Fg,
                                )
                                Text(
                                    text = tpl.subtitle,
                                    fontSize = 10.sp,
                                    color = Everforest.CommentGrey,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 1. Name
        EditorLabeledField(label = "任务名称") {
            EditorTextInput(
                value = name,
                onValueChange = { name = it },
                placeholder = "例如：每日代码提交汇总",
                singleLine = true,
                modifier = Modifier
                    .focusRequester(nameFocusRequester)
                    .testTag("automation_input_name"),
            )
        }

        // 2. Prompt
        EditorLabeledField(label = "任务内容描述（执行指令）") {
            EditorTextInput(
                value = prompt,
                onValueChange = { prompt = it },
                placeholder = "描述每次定时触发时希望 AI 自动完成什么，例如检查测试、整理日报或扫描代码隐患…",
                singleLine = false,
                minHeightDp = 88,
                modifier = Modifier.testTag("automation_input_prompt"),
            )
        }

        // 3. Schedule
        EditorLabeledField(
            label = "执行时间（时区 ${state.automationHostTimezone}）",
            trailing = describeAutomationScheduleZh(
                buildScheduleFromDraft(scheduleDraft, state.automationHostTimezone),
            ),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (p in AutomationSchedulePreset.entries) {
                        val selected = scheduleDraft.preset == p
                        SelectablePill(
                            label = p.label,
                            selected = selected,
                            testTag = "automation_preset_${p.name.lowercase()}",
                            onClick = {
                                scheduleDraft = scheduleDraft.copy(
                                    preset = p,
                                    onceRunAtMs = if (p == AutomationSchedulePreset.ONCE && scheduleDraft.onceRunAtMs <= epochMillis()) {
                                        computeOnceQuickTimestamp("1h")
                                    } else {
                                        scheduleDraft.onceRunAtMs
                                    },
                                )
                            },
                        )
                    }
                }

                when (scheduleDraft.preset) {
                    AutomationSchedulePreset.DAILY,
                    AutomationSchedulePreset.WEEKDAYS,
                    AutomationSchedulePreset.WEEKLY,
                    -> {
                        if (scheduleDraft.preset == AutomationSchedulePreset.WEEKLY) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                for (dow in listOf(1, 2, 3, 4, 5, 6, 0)) {
                                    val checked = dow in scheduleDraft.weekdays
                                    SelectablePill(
                                        label = weekdayShortLabel(dow),
                                        selected = checked,
                                        onClick = {
                                            val next = if (checked && scheduleDraft.weekdays.size > 1) {
                                                scheduleDraft.weekdays - dow
                                            } else {
                                                scheduleDraft.weekdays + dow
                                            }
                                            scheduleDraft = scheduleDraft.copy(weekdays = next)
                                        },
                                    )
                                }
                            }
                        }

                        // Time picker row: quick slots + steppers
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                for ((h, m) in listOf(9 to 0, 9 to 30, 18 to 0, 22 to 0)) {
                                    SelectablePill(
                                        label = "${padTwo(h)}:${padTwo(m)}",
                                        selected = scheduleDraft.hour == h && scheduleDraft.minute == m,
                                        onClick = {
                                            scheduleDraft = scheduleDraft.copy(hour = h, minute = m)
                                        },
                                    )
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                TimeStepperChip(
                                    value = padTwo(scheduleDraft.hour),
                                    onDec = { scheduleDraft = scheduleDraft.copy(hour = (scheduleDraft.hour + 23) % 24) },
                                    onInc = { scheduleDraft = scheduleDraft.copy(hour = (scheduleDraft.hour + 1) % 24) },
                                )
                                Text(":", color = Everforest.Grey2, fontWeight = FontWeight.SemiBold)
                                TimeStepperChip(
                                    value = padTwo(scheduleDraft.minute),
                                    onDec = { scheduleDraft = scheduleDraft.copy(minute = (scheduleDraft.minute + 55) % 60) },
                                    onInc = { scheduleDraft = scheduleDraft.copy(minute = (scheduleDraft.minute + 5) % 60) },
                                )
                            }
                        }
                    }
                    AutomationSchedulePreset.HOURLY -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (step in listOf(1, 2, 4, 6, 12)) {
                                SelectablePill(
                                    label = "每 $step 小时",
                                    selected = scheduleDraft.hourlyInterval == step,
                                    onClick = { scheduleDraft = scheduleDraft.copy(hourlyInterval = step) },
                                )
                            }
                        }
                    }
                    AutomationSchedulePreset.ONCE -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for ((key, label) in listOf(
                                "30m" to "30 分钟后",
                                "1h" to "1 小时后",
                                "tonight22" to "今晚 22:00",
                                "tomorrow09" to "明早 09:00",
                            )) {
                                SelectablePill(
                                    label = label,
                                    selected = false,
                                    onClick = {
                                        scheduleDraft = scheduleDraft.copy(
                                            onceRunAtMs = computeOnceQuickTimestamp(key),
                                        )
                                    },
                                )
                            }
                        }
                    }
                    AutomationSchedulePreset.CUSTOM -> {
                        EditorTextInput(
                            value = scheduleDraft.customCron,
                            onValueChange = { scheduleDraft = scheduleDraft.copy(customCron = it) },
                            placeholder = "标准 5 位表达式，例如 30 9 * * 1-5",
                            singleLine = true,
                            monospace = true,
                            modifier = Modifier.testTag("automation_input_cron"),
                        )
                    }
                }
            }
        }

        // 4. Target Workspace
        EditorLabeledField(label = "目标工作区") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.workspaces.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (ws in state.workspaces.take(12)) {
                            SelectablePill(
                                label = ws.name,
                                selected = cwd == ws.path,
                                onClick = { cwd = ws.path },
                            )
                        }
                    }
                }
                EditorTextInput(
                    value = cwd,
                    onValueChange = { cwd = it },
                    placeholder = "主机项目绝对路径",
                    singleLine = true,
                    monospace = true,
                    modifier = Modifier.testTag("automation_input_cwd"),
                )
            }
        }

        // 5. Progressive Disclosure: Execution Environment & Guardrails
        val summaryLine = remember(workspaceStrategy, mode, smartTriage, permissionPolicy, engineId) {
            listOfNotNull(
                if (workspaceStrategy == AutomationWorkspaceStrategy.WORKTREE) "独立分支" else "当前目录",
                modeDisplayLabel(mode),
                if (engineId.isNotBlank()) shortEngineLabel(engineId) else "自动引擎",
                if (smartTriage) "智能降噪" else "全量汇报",
                if (permissionPolicy == AutomationPermissionPolicy.REMOTE_APPROVAL) "远程审批" else "后台拒绝",
            ).joinToString(" · ")
        }
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg0,
            border = BorderStroke(1.dp, Everforest.Bg2),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { showAdvanced = !showAdvanced }
                        .testTag("automation_toggle_advanced"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "执行环境与护栏",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.Fg,
                        )
                        Text(
                            text = summaryLine,
                            fontSize = 11.sp,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (showAdvanced) "收起高级选项" else "展开高级选项",
                        tint = Everforest.Grey2,
                        modifier = Modifier.size(18.dp),
                    )
                }

                if (showAdvanced) {
                    HorizontalDivider(color = Everforest.Bg2)

                    // Workspace isolation
                    OptionGroupRow(label = "工作区隔离（Git 仓库生效）") {
                        SelectablePill(
                            label = "独立分支工作区（推荐）",
                            selected = workspaceStrategy == AutomationWorkspaceStrategy.WORKTREE,
                            onClick = { workspaceStrategy = AutomationWorkspaceStrategy.WORKTREE },
                        )
                        SelectablePill(
                            label = "当前目录直跑",
                            selected = workspaceStrategy == AutomationWorkspaceStrategy.DIRECT,
                            onClick = { workspaceStrategy = AutomationWorkspaceStrategy.DIRECT },
                        )
                    }
                    if (workspaceStrategy == AutomationWorkspaceStrategy.WORKTREE) {
                        InlineToggleRow(
                            title = "无代码改动时自动清理独立分支",
                            subtitle = "仅巡检未改代码时自动回收临时目录，保持主机整洁",
                            checked = autoCleanupCleanWorktree,
                            onCheckedChange = { autoCleanupCleanWorktree = it },
                        )
                    }

                    // Execution mode
                    OptionGroupRow(label = "执行权限档位") {
                        for (m in listOf(
                            SessionMode.PLAN,
                            SessionMode.AUTO,
                            SessionMode.ACCEPT_EDITS,
                            SessionMode.BYPASS_PERMISSIONS,
                        )) {
                            SelectablePill(
                                label = modeDisplayLabel(m),
                                selected = mode == m,
                                accentColor = if (m == SessionMode.BYPASS_PERMISSIONS) Everforest.Red else Everforest.Green,
                                onClick = { mode = m },
                            )
                        }
                    }
                    if (mode == SessionMode.BYPASS_PERMISSIONS) {
                        Text(
                            text = "⚠️ 免审批模式会直接放行命令与文件改动，强烈建议保持「独立分支工作区」开启。",
                            fontSize = 11.sp,
                            color = Everforest.SoftRed,
                        )
                    }

                    // Engine & model override (only show if > 1 engine available — UX Principle 2)
                    if (readyEngines.size > 1) {
                        OptionGroupRow(label = "指定编码引擎") {
                            SelectablePill(
                                label = "自动选择",
                                selected = engineId.isBlank(),
                                onClick = {
                                    engineId = ""
                                    modelId = ""
                                },
                            )
                            for (eng in readyEngines) {
                                SelectablePill(
                                    label = shortEngineLabel(eng.id),
                                    selected = engineId == eng.id,
                                    onClick = {
                                        engineId = eng.id
                                        modelId = ""
                                    },
                                )
                            }
                        }
                    }
                    if (selectedEngineInfo != null && selectedEngineInfo.models.size > 1) {
                        OptionGroupRow(label = "指定模型（可选，巡检可用轻量模型）") {
                            SelectablePill(
                                label = "引擎默认",
                                selected = modelId.isBlank(),
                                onClick = { modelId = "" },
                            )
                            for (m in selectedEngineInfo.models.take(8)) {
                                SelectablePill(
                                    label = m.name.ifBlank { m.id },
                                    selected = modelId == m.id,
                                    onClick = { modelId = m.id },
                                )
                            }
                        }
                    }

                    // Permission fallback policy
                    OptionGroupRow(label = "遇到需审批操作时") {
                        SelectablePill(
                            label = "推送手机远程审批（超时中止）",
                            selected = permissionPolicy == AutomationPermissionPolicy.REMOTE_APPROVAL,
                            onClick = { permissionPolicy = AutomationPermissionPolicy.REMOTE_APPROVAL },
                        )
                        SelectablePill(
                            label = "后台直接拒绝",
                            selected = permissionPolicy == AutomationPermissionPolicy.REJECT,
                            onClick = { permissionPolicy = AutomationPermissionPolicy.REJECT },
                        )
                    }

                    // Smart Triage & Notify policy
                    InlineToggleRow(
                        title = "智能降噪（有发现才提醒）",
                        subtitle = "无异常巡检自动静默归入历史，有风险或代码变更才进入「待查看」",
                        checked = smartTriage,
                        onCheckedChange = { smartTriage = it },
                    )
                    OptionGroupRow(label = "外部消息推送") {
                        SelectablePill(
                            label = "仅需关注或失败时",
                            selected = notifyPolicy == AutomationNotifyPolicy.NEEDS_ATTENTION,
                            onClick = { notifyPolicy = AutomationNotifyPolicy.NEEDS_ATTENTION },
                        )
                        SelectablePill(
                            label = "每次完成都推送",
                            selected = notifyPolicy == AutomationNotifyPolicy.ALWAYS,
                            onClick = { notifyPolicy = AutomationNotifyPolicy.ALWAYS },
                        )
                        SelectablePill(
                            label = "静默不推送",
                            selected = notifyPolicy == AutomationNotifyPolicy.NEVER,
                            onClick = { notifyPolicy = AutomationNotifyPolicy.NEVER },
                        )
                    }

                    // Session context mode
                    OptionGroupRow(label = "会话上下文") {
                        SelectablePill(
                            label = "每次新建独立会话（推荐）",
                            selected = sessionStrategy == AutomationSessionStrategy.FRESH,
                            onClick = { sessionStrategy = AutomationSessionStrategy.FRESH },
                        )
                        SelectablePill(
                            label = "复用同一持续会话",
                            selected = sessionStrategy == AutomationSessionStrategy.REUSE,
                            onClick = { sessionStrategy = AutomationSessionStrategy.REUSE },
                        )
                    }

                    // Timeout & Overlap & Catch-up & Circuit Breaker
                    OptionGroupRow(label = "单次超时上限") {
                        for (m in listOf(5, 15, 30, 60)) {
                            SelectablePill(
                                label = "${m} 分钟",
                                selected = timeoutMinutes == m,
                                onClick = { timeoutMinutes = m },
                            )
                        }
                    }
                    OptionGroupRow(label = "上次未完成时") {
                        SelectablePill(
                            label = "跳过本次",
                            selected = overlapPolicy == AutomationOverlapPolicy.SKIP,
                            onClick = { overlapPolicy = AutomationOverlapPolicy.SKIP },
                        )
                        SelectablePill(
                            label = "排队等待",
                            selected = overlapPolicy == AutomationOverlapPolicy.QUEUE,
                            onClick = { overlapPolicy = AutomationOverlapPolicy.QUEUE },
                        )
                        SelectablePill(
                            label = "停止上次并重跑",
                            selected = overlapPolicy == AutomationOverlapPolicy.CANCEL_PREVIOUS,
                            onClick = { overlapPolicy = AutomationOverlapPolicy.CANCEL_PREVIOUS },
                        )
                    }
                    OptionGroupRow(label = "主机休眠错过时间") {
                        SelectablePill(
                            label = "跳过不补跑",
                            selected = missedRunPolicy == AutomationMissedRunPolicy.SKIP,
                            onClick = { missedRunPolicy = AutomationMissedRunPolicy.SKIP },
                        )
                        SelectablePill(
                            label = "唤醒后补跑一次",
                            selected = missedRunPolicy == AutomationMissedRunPolicy.RUN_ONCE,
                            onClick = { missedRunPolicy = AutomationMissedRunPolicy.RUN_ONCE },
                        )
                    }
                    OptionGroupRow(label = "连续失败自动暂停") {
                        for ((count, label) in listOf(3 to "3 次", 5 to "5 次", 0 to "关闭")) {
                            SelectablePill(
                                label = label,
                                selected = maxFailures == count,
                                onClick = { maxFailures = count },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: AutomationRunStatus) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = automationRunStatusBg(status),
    ) {
        Text(
            text = automationRunStatusLabel(status),
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = automationRunStatusColor(status),
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun SmallMetaChip(text: String, tint: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = Everforest.Bg1,
        border = BorderStroke(0.8.dp, Everforest.Bg3),
    ) {
        Text(
            text = text,
            fontSize = 10.5.sp,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun SmallActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    bg: Color,
    enabled: Boolean = true,
    testTag: String? = null,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = bg,
        border = BorderStroke(0.8.dp, tint.copy(alpha = 0.35f)),
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = tint,
            )
        }
    }
}

@Composable
private fun SelectablePill(
    label: String,
    selected: Boolean,
    accentColor: Color = Everforest.Green,
    testTag: String? = null,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = if (selected) accentColor.copy(alpha = 0.16f) else Everforest.Bg1,
        border = BorderStroke(
            1.dp,
            if (selected) accentColor.copy(alpha = 0.6f) else Everforest.Bg3,
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) accentColor else Everforest.Grey2,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun TimeStepperChip(
    value: String,
    onDec: () -> Unit,
    onInc: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            Text(
                text = "−",
                fontSize = 13.sp,
                color = Everforest.Grey2,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(onClick = onDec)
                    .padding(horizontal = 4.dp),
            )
            Text(
                text = value,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.Fg,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
            Text(
                text = "+",
                fontSize = 13.sp,
                color = Everforest.Grey2,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(onClick = onInc)
                    .padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun EditorLabeledField(
    label: String,
    trailing: String? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.Grey2,
            )
            if (!trailing.isNullOrBlank()) {
                Text(
                    text = trailing,
                    fontSize = 11.sp,
                    color = Everforest.BoldGold,
                )
            }
        }
        content()
    }
}

@Composable
private fun EditorTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean,
    monospace: Boolean = false,
    minHeightDp: Int = 36,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeightDp.dp),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    fontSize = 12.5.sp,
                    color = Everforest.Grey0,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = singleLine,
                textStyle = TextStyle(
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = Everforest.Fg,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                ),
                cursorBrush = SolidColor(Everforest.Green),
                modifier = modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun OptionGroupRow(
    label: String,
    content: @Composable RowScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = label,
            fontSize = 11.sp,
            color = Everforest.CommentGrey,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            content = content,
        )
    }
}

@Composable
private fun InlineToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(text = title, fontSize = 12.sp, color = Everforest.Fg, fontWeight = FontWeight.Medium)
            Text(text = subtitle, fontSize = 10.5.sp, color = Everforest.CommentGrey, lineHeight = 14.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Everforest.Bg0,
                checkedTrackColor = Everforest.Green,
                uncheckedThumbColor = Everforest.Grey2,
                uncheckedTrackColor = Everforest.Bg2,
                uncheckedBorderColor = Everforest.Bg3,
            ),
        )
    }
}
