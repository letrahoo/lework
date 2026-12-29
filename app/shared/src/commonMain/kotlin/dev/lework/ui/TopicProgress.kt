package dev.lework.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.*
import dev.lework.store.topicItemPriorityLabel

/** Computed from the inspected Hub's records. Never infer approval, completion or a main role. */
internal data class TopicProgress(
    val pendingDecision: TopicDecision?,
    val pendingItem: TopicItem?,
    val blocked: TopicItem?,
    val blocker: String?,
    val next: TopicItem?,
    val completed: TopicItem?,
    val resume: SessionMeta?,
)

internal fun TopicDetail.progress(): TopicProgress {
    val byId = items.associateBy { it.id }
    fun blocker(item: TopicItem) = item.blockedByIds.firstOrNull { byId[it]?.status != TopicItemStatus.DONE }
    val order = compareBy<TopicItem> { it.priority }.thenByDescending { it.updatedAt }.thenBy { it.id }
    val open = items.filter { it.status != TopicItemStatus.DONE }
    val blocked = open.filter {
        it.status == TopicItemStatus.WAITING || (it.status != TopicItemStatus.NEEDS_CONFIRMATION && blocker(it) != null)
    }.minWithOrNull(order)
    val sessionsInUse = sessions.filterNot { it.archived }
    return TopicProgress(
        pendingDecision = decisions.filter { it.status == TopicDecisionStatus.NEEDS_CONFIRMATION }
            .maxByOrNull { it.updatedAt },
        pendingItem = open.filter { it.status == TopicItemStatus.NEEDS_CONFIRMATION }.minWithOrNull(order),
        blocked = blocked,
        blocker = blocked?.let { item ->
            blocker(item)?.let { byId[it]?.title ?: "前置事项待核实" } ?: item.waitingFor
        },
        next = open.filter {
            (it.status == TopicItemStatus.IN_PROGRESS || it.status == TopicItemStatus.PENDING_VERIFY) &&
                blocker(it) == null
        }.minWithOrNull(order),
        completed = items.filter { it.status == TopicItemStatus.DONE }.maxByOrNull { it.completedAt ?: it.updatedAt },
        resume = sessionsInUse.filter { it.topicRole == TopicRole.MAIN }.maxByOrNull { it.updatedAt }
            ?: sessionsInUse.maxByOrNull { it.updatedAt },
    )
}

@Composable
internal fun TopicProgressRows(
    detail: TopicDetail,
    activeSessionId: String?,
    onOpenSession: (String) -> Unit,
    onShowItem: (TopicItem) -> Unit,
    onShowDecision: (TopicDecision) -> Unit,
) {
    val progress = remember(detail) { detail.progress() }
    progress.pendingDecision?.let {
        ProgressRow("decision", "待确认决策", it.title, Everforest.BoldGold) { onShowDecision(it) }
    }
    progress.pendingItem?.let {
        ProgressRow("pending", "待确认事项", it.title, Everforest.BoldGold) { onShowItem(it) }
    }
    progress.blocked?.let {
        val reason = progress.blocker?.takeIf(String::isNotBlank)?.let { reason -> " · $reason" }.orEmpty()
        ProgressRow("waiting", "阻塞", it.title + reason, Everforest.Orange) { onShowItem(it) }
    }
    progress.completed?.let {
        ProgressRow("completed", "最近完成", it.title, Everforest.Grey1) { onShowItem(it) }
    }
    progress.next?.let {
        val verb = if (it.status == TopicItemStatus.PENDING_VERIFY) "验收 " else ""
        ProgressRow("next", "下一步", "${topicItemPriorityLabel(it.priority)} · $verb${it.title}", Everforest.Aqua) {
            onShowItem(it)
        }
    }
    progress.resume?.takeUnless { it.id == activeSessionId || detail.status == TopicStatus.ARCHIVED }?.let {
        val action = if (it.topicRole == TopicRole.MAIN) "继续主线" else "继续最近会话"
        ProgressRow("resume", action, it.title, Everforest.CodeGreen) { onOpenSession(it.id) }
    }
}

@Composable
private fun ProgressRow(tag: String, label: String, text: String, tint: Color, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick)
            .testTag("topic_progress_$tag").padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(label, fontSize = 11.5.sp, color = tint, fontWeight = FontWeight.Medium)
        Text(
            text, fontSize = 12.sp, color = Everforest.Fg, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = tint, modifier = Modifier.size(15.dp))
    }
}

/** Scroll only on an explicit tap, including after switching tab or unfolding completed items. */
@Composable
internal fun topicRecordAnchor(requested: Boolean, onReached: () -> Unit): Modifier {
    if (!requested) return Modifier
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(requester) {
        withFrameNanos { }
        try {
            requester.bringIntoView()
        } finally {
            onReached()
        }
    }
    return Modifier.bringIntoViewRequester(requester)
}

@Composable
internal fun TopicEvidenceLinks(evidence: List<TopicEvidenceRef>, onOpen: (TopicEvidenceRef) -> Unit) {
    if (evidence.isEmpty()) return
    var showAll by remember(evidence) { mutableStateOf(false) }
    val sources = remember(evidence) {
        evidence.sortedByDescending { it.ts }.distinctBy { it.sessionId to it.messageSeq }
    }
    for (source in if (showAll) sources else sources.take(1)) {
        val action = if (source.messageSeq != null) "查看原话" else "查看来源会话"
        val title = source.sessionTitle?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        Text(
            text = action + title,
            fontSize = 11.5.sp,
            color = Everforest.Aqua,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clickable { onOpen(source) }.padding(vertical = 5.dp),
        )
    }
    if (sources.size > 1) {
        Text(
            if (showAll) "收起出处" else "另有 ${sources.size - 1} 条出处",
            fontSize = 11.sp, color = Everforest.Grey1,
            modifier = Modifier.clickable { showAll = !showAll }.padding(vertical = 4.dp),
        )
    }
}

@Composable
internal fun ConfirmDeleteTopicRecord(label: String, title: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    ModalEscapeEffect(onDismiss = onCancel)
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.HeadingWarm,
        textContentColor = Everforest.Grey2,
        title = { Text("删除$label？", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Text(
                "将永久删除「$title」及其出处记录。来源会话和专题简报会保留。",
                fontSize = 12.5.sp, lineHeight = 18.sp, maxLines = 6, overflow = TextOverflow.Ellipsis,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("topic_record_confirm_delete")) {
                Text("确认删除", color = Everforest.SoftRed)
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消", color = Everforest.Grey1) } },
    )
}
