package dev.lework.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import dev.lework.platform.isDesktopPlatform
import dev.lework.store.ActiveAutomationReviewBanner
import dev.lework.store.WaitingAttentionItem
import dev.lework.store.WaitingAttentionKind
import dev.lework.store.WaitingAttentionSnapshot
import dev.lework.store.WaitingTriageOrigin
import dev.lework.ui.desktop.LeworkTooltip

/**
 * Compact, context-aware "Waiting on you" attention strip surfaced at the top of both Desktop and Mobile
 * workspaces whenever OTHER sessions await user approval or background automations need review.
 *
 * - Renders 0dp when nothing outside the active view needs attention and no return-origin is active.
 * - Aggregates across all connected Lework Hub hosts with one-tap jump and inline expandable triage queue.
 * - Preserves the user's pre-triage origin so chaining through multiple approvals ends with a one-click return.
 */
@Composable
internal fun WaitingAttentionStrip(
    snapshot: WaitingAttentionSnapshot,
    onOpenItem: (WaitingAttentionItem) -> Unit,
    onMarkAutomationReviewed: (hostId: String?, runId: String) -> Unit,
    onReturnToOrigin: () -> Unit,
    onDismissReturnOrigin: () -> Unit,
    modifier: Modifier = Modifier,
    desktopShortcutHint: String? = "⇧⌘I",
) {
    if (!snapshot.isVisible) return

    val isDesktop = isDesktopPlatform()
    var expanded by remember { mutableStateOf(false) }

    LaunchedEffect(snapshot.items.size) {
        if (snapshot.items.size <= 1) {
            expanded = false
        }
    }

    ModalEscapeEffect(
        enabled = expanded && snapshot.items.size > 1,
        onDismiss = { expanded = false },
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("waiting_attention_container"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val activeReview = snapshot.activeSessionReviewRun
        val topItem = snapshot.topItem
        val returnOrigin = snapshot.returnOrigin

        if (activeReview != null) {
            ActiveAutomationReviewStrip(
                banner = activeReview,
                remainingItems = snapshot.items,
                showHostBadge = snapshot.showHostBadges,
                returnOrigin = returnOrigin,
                expanded = expanded,
                isDesktop = isDesktop,
                desktopShortcutHint = desktopShortcutHint,
                onMarkReviewed = {
                    onMarkAutomationReviewed(activeReview.hostId.takeIf { it.isNotBlank() }, activeReview.runId)
                },
                onOpenTopNext = {
                    topItem?.let {
                        expanded = false
                        onOpenItem(it)
                    }
                },
                onToggleExpanded = { expanded = !expanded },
                onReturnToOrigin = {
                    expanded = false
                    onReturnToOrigin()
                },
            )
        } else if (topItem != null) {
            PendingAttentionHeadlineStrip(
                snapshot = snapshot,
                topItem = topItem,
                expanded = expanded,
                isDesktop = isDesktop,
                desktopShortcutHint = desktopShortcutHint,
                onOpenTop = {
                    expanded = false
                    onOpenItem(topItem)
                },
                onToggleExpanded = { expanded = !expanded },
                onReturnToOrigin = {
                    expanded = false
                    onReturnToOrigin()
                },
            )
        } else if (returnOrigin != null) {
            ClearedReturnOriginStrip(
                origin = returnOrigin,
                isDesktop = isDesktop,
                desktopShortcutHint = desktopShortcutHint,
                onReturnToOrigin = onReturnToOrigin,
                onDismiss = onDismissReturnOrigin,
            )
        }

        AnimatedVisibility(visible = expanded && snapshot.items.size > 1) {
            WaitingAttentionQueuePanel(
                snapshot = snapshot,
                showMobileReturnRow = !isDesktop && snapshot.returnOrigin != null,
                onOpenItem = { item ->
                    expanded = false
                    onOpenItem(item)
                },
                onMarkAutomationReviewed = onMarkAutomationReviewed,
                onReturnToOrigin = {
                    expanded = false
                    onReturnToOrigin()
                },
            )
        }
    }
}

@Composable
private fun PendingAttentionHeadlineStrip(
    snapshot: WaitingAttentionSnapshot,
    topItem: WaitingAttentionItem,
    expanded: Boolean,
    isDesktop: Boolean,
    desktopShortcutHint: String?,
    onOpenTop: () -> Unit,
    onToggleExpanded: () -> Unit,
    onReturnToOrigin: () -> Unit,
) {
    val hasMultiple = snapshot.items.size > 1
    val badgeText = when {
        snapshot.isCurrentSessionWaiting -> "还有 ${snapshot.items.size} 项待处理"
        hasMultiple -> "待你处理 (${snapshot.items.size})"
        else -> "待你处理"
    }
    val headlineText = when (topItem.kind) {
        WaitingAttentionKind.SESSION_APPROVAL -> "待审批 · ${topItem.title}"
        WaitingAttentionKind.AUTOMATION_REVIEW -> "定时任务 · ${topItem.title}"
        WaitingAttentionKind.AUTOMATION_INBOX_SUMMARY -> topItem.title
    }
    val primaryActionLabel = when {
        snapshot.isCurrentSessionWaiting -> "下一项"
        topItem.kind == WaitingAttentionKind.SESSION_APPROVAL -> "去处理"
        else -> "去查看"
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgYellow.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.48f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("waiting_attention_strip"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable {
                        if (hasMultiple) onToggleExpanded() else onOpenTop()
                    }
                    .padding(vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (topItem.kind == WaitingAttentionKind.SESSION_APPROVAL) {
                    SidebarWaitingPulseIndicator(size = 13.5.dp)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Schedule,
                        contentDescription = null,
                        tint = Everforest.BoldGold,
                        modifier = Modifier.size(14.dp),
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Everforest.BoldGold.copy(alpha = 0.18f),
                    border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
                ) {
                    Text(
                        text = badgeText,
                        fontSize = 10.5.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldGold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp),
                    )
                }

                Text(
                    text = headlineText,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )

                if (snapshot.showHostBadges && topItem.hostDisplayName.isNotBlank()) {
                    AttentionHostPill(
                        name = topItem.hostDisplayName,
                        online = topItem.hostIsOnline,
                    )
                }
            }

            if (isDesktop && snapshot.returnOrigin != null) {
                val origin = snapshot.returnOrigin
                LeworkTooltip(label = "返回「${origin.title}」") {
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = Everforest.Bg1.copy(alpha = 0.85f),
                        border = BorderStroke(0.8.dp, Everforest.Bg3),
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(onClick = onReturnToOrigin)
                            .testTag("waiting_attention_return_origin_btn"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "返回原会话",
                                tint = Everforest.Grey2,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = "返回",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = Everforest.Grey2,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }

            val primaryPill: @Composable () -> Unit = {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.BoldGold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .clickable(onClick = onOpenTop)
                        .testTag("waiting_attention_primary_action"),
                ) {
                    Text(
                        text = primaryActionLabel,
                        fontSize = 11.5.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BgDim,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }
            if (isDesktop && !desktopShortcutHint.isNullOrBlank()) {
                LeworkTooltip(
                    label = "跳转到下一项待你处理",
                    shortcut = desktopShortcutHint,
                ) {
                    primaryPill()
                }
            } else {
                primaryPill()
            }

            if (hasMultiple) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.Bg1.copy(alpha = 0.72f),
                    border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .size(24.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .clickable(onClick = onToggleExpanded)
                        .testTag("waiting_attention_expand_btn"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                            contentDescription = if (expanded) "收起待处理列表" else "展开全部待处理",
                            tint = Everforest.BoldGold,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveAutomationReviewStrip(
    banner: ActiveAutomationReviewBanner,
    remainingItems: List<WaitingAttentionItem>,
    showHostBadge: Boolean,
    returnOrigin: WaitingTriageOrigin?,
    expanded: Boolean,
    isDesktop: Boolean,
    desktopShortcutHint: String?,
    onMarkReviewed: () -> Unit,
    onOpenTopNext: () -> Unit,
    onToggleExpanded: () -> Unit,
    onReturnToOrigin: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgYellow.copy(alpha = 0.68f),
        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("waiting_attention_active_review_strip"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Schedule,
                contentDescription = null,
                tint = Everforest.BoldGold,
                modifier = Modifier.size(14.dp),
            )
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Everforest.BoldGold.copy(alpha = 0.18f),
                border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
            ) {
                Text(
                    text = "定时任务待查看",
                    fontSize = 10.5.sp,
                    lineHeight = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.BoldGold,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp),
                )
            }
            Text(
                text = banner.automationName,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.Fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (showHostBadge && banner.hostDisplayName.isNotBlank()) {
                AttentionHostPill(name = banner.hostDisplayName, online = banner.hostIsOnline)
            }

            if (banner.hostIsOnline) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.Green,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .clickable(enabled = !banner.isBusy, onClick = onMarkReviewed)
                        .testTag("waiting_attention_mark_active_reviewed"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (banner.isBusy) {
                            CircularProgressIndicator(
                                color = Everforest.BgDim,
                                strokeWidth = 1.6.dp,
                                modifier = Modifier.size(11.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = Everforest.BgDim,
                                modifier = Modifier.size(12.5.dp),
                            )
                        }
                        Text(
                            text = "标记已处理",
                            fontSize = 11.5.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BgDim,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            if (remainingItems.isNotEmpty()) {
                val nextButton: @Composable () -> Unit = {
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = Everforest.BoldGold.copy(alpha = 0.22f),
                        border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.55f)),
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(onClick = onOpenTopNext)
                            .testTag("waiting_attention_primary_action"),
                    ) {
                        Text(
                            text = if (remainingItems.size > 1) "下一项 (${remainingItems.size})" else "下一项",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldGold,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
                if (isDesktop && !desktopShortcutHint.isNullOrBlank()) {
                    LeworkTooltip(label = "跳转到下一项待处理", shortcut = desktopShortcutHint) {
                        nextButton()
                    }
                } else {
                    nextButton()
                }
                if (remainingItems.size > 1) {
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = Everforest.Bg1.copy(alpha = 0.72f),
                        border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .size(24.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(onClick = onToggleExpanded)
                            .testTag("waiting_attention_expand_btn"),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                                contentDescription = if (expanded) "收起待处理列表" else "展开全部待处理",
                                tint = Everforest.BoldGold,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            } else if (returnOrigin != null) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.Bg1.copy(alpha = 0.85f),
                    border = BorderStroke(0.8.dp, Everforest.Bg3),
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .clickable(onClick = onReturnToOrigin)
                        .testTag("waiting_attention_return_origin_btn"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回原会话",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = "返回",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Grey2,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClearedReturnOriginStrip(
    origin: WaitingTriageOrigin,
    isDesktop: Boolean,
    desktopShortcutHint: String?,
    onReturnToOrigin: () -> Unit,
    onDismiss: () -> Unit,
) {
    val returnLabel = if (!origin.hostDisplayName.isNullOrBlank()) {
        "返回「${origin.title}」· ${origin.hostDisplayName}"
    } else {
        "返回「${origin.title}」"
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgGreen.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("waiting_attention_return_bar"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = Everforest.Green,
                modifier = Modifier.size(14.5.dp),
            )
            Text(
                text = "待处理已清空",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.Green,
                maxLines = 1,
                softWrap = false,
            )

            val returnBtn: @Composable () -> Unit = {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.Bg1.copy(alpha = 0.88f),
                    border = BorderStroke(0.9.dp, Everforest.Green.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .clickable(onClick = onReturnToOrigin)
                        .testTag("waiting_attention_return_origin_btn"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = null,
                            tint = Everforest.Green,
                            modifier = Modifier.size(12.5.dp),
                        )
                        Text(
                            text = returnLabel,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                if (isDesktop && !desktopShortcutHint.isNullOrBlank()) {
                    LeworkTooltip(label = "返回处理前的会话", shortcut = desktopShortcutHint) {
                        returnBtn()
                    }
                } else {
                    returnBtn()
                }
            }

            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "关闭返回提示",
                tint = Everforest.CommentGrey,
                modifier = Modifier
                    .size(18.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(onClick = onDismiss)
                    .padding(1.dp)
                    .testTag("waiting_attention_dismiss_return_btn"),
            )
        }
    }
}

@Composable
private fun WaitingAttentionQueuePanel(
    snapshot: WaitingAttentionSnapshot,
    showMobileReturnRow: Boolean,
    onOpenItem: (WaitingAttentionItem) -> Unit,
    onMarkAutomationReviewed: (hostId: String?, runId: String) -> Unit,
    onReturnToOrigin: () -> Unit,
) {
    val summaryParts = buildList {
        if (snapshot.approvalCount > 0) add("${snapshot.approvalCount} 个待审批")
        if (snapshot.automationReviewCount > 0) add("${snapshot.automationReviewCount} 条定时任务待查看")
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("waiting_attention_queue_list"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 240.dp)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 6.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = summaryParts.joinToString(" · ").ifEmpty { "全部待处理 (${snapshot.items.size})" },
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.CommentGrey,
                )
                if (showMobileReturnRow && snapshot.returnOrigin != null) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .clickable(onClick = onReturnToOrigin)
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                            .testTag("waiting_attention_return_origin_btn"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = null,
                            tint = Everforest.Green,
                            modifier = Modifier.size(11.5.dp),
                        )
                        Text(
                            text = "返回「${snapshot.returnOrigin.title}」",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Green,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 150.dp),
                        )
                    }
                }
            }

            HorizontalDivider(
                color = Everforest.Bg2,
                modifier = Modifier.padding(vertical = 3.dp),
            )

            snapshot.items.forEachIndexed { idx, item ->
                WaitingAttentionQueueRow(
                    item = item,
                    showHostBadge = snapshot.showHostBadges,
                    onClick = { onOpenItem(item) },
                    onMarkReviewed = if (
                        item.kind == WaitingAttentionKind.AUTOMATION_REVIEW &&
                        item.hostIsOnline &&
                        !item.runId.isNullOrBlank()
                    ) {
                        {
                            onMarkAutomationReviewed(
                                item.hostId.takeIf { it.isNotBlank() },
                                item.runId,
                            )
                        }
                    } else {
                        null
                    },
                )
                if (idx < snapshot.items.lastIndex) {
                    HorizontalDivider(
                        color = Everforest.Bg2.copy(alpha = 0.65f),
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun WaitingAttentionQueueRow(
    item: WaitingAttentionItem,
    showHostBadge: Boolean,
    onClick: () -> Unit,
    onMarkReviewed: (() -> Unit)?,
) {
    val kindLabel = when (item.kind) {
        WaitingAttentionKind.SESSION_APPROVAL -> "待审批"
        WaitingAttentionKind.AUTOMATION_REVIEW -> "定时任务"
        WaitingAttentionKind.AUTOMATION_INBOX_SUMMARY -> "待查看"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .testTag("waiting_attention_item_${item.compositeId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier.size(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (item.kind == WaitingAttentionKind.SESSION_APPROVAL) {
                SidebarWaitingPulseIndicator(size = 13.dp)
            } else {
                Icon(
                    imageVector = Icons.Rounded.Schedule,
                    contentDescription = null,
                    tint = Everforest.BoldGold,
                    modifier = Modifier.size(13.5.dp),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = if (item.kind == WaitingAttentionKind.SESSION_APPROVAL) {
                        Everforest.BoldGold.copy(alpha = 0.16f)
                    } else {
                        Everforest.Aqua.copy(alpha = 0.14f)
                    },
                ) {
                    Text(
                        text = kindLabel,
                        fontSize = 9.5.sp,
                        lineHeight = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (item.kind == WaitingAttentionKind.SESSION_APPROVAL) {
                            Everforest.BoldGold
                        } else {
                            Everforest.Aqua
                        },
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.dp),
                    )
                }

                if (!item.engineId.isNullOrBlank()) {
                    EngineGlyphIcon(
                        engineId = item.engineId,
                        size = 11.5.dp,
                    )
                }

                Text(
                    text = item.title,
                    fontSize = 12.sp,
                    lineHeight = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )

                if (showHostBadge && item.hostDisplayName.isNotBlank()) {
                    AttentionHostPill(name = item.hostDisplayName, online = item.hostIsOnline)
                } else if (!item.hostIsOnline) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Everforest.Bg2,
                    ) {
                        Text(
                            text = "离线",
                            fontSize = 9.5.sp,
                            color = Everforest.CommentGrey,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }
            }

            if (!item.subtitle.isNullOrBlank()) {
                Text(
                    text = item.subtitle,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (onMarkReviewed != null) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = Everforest.Bg2,
                border = BorderStroke(0.8.dp, Everforest.Bg3),
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onMarkReviewed)
                    .testTag("waiting_attention_mark_reviewed_${item.compositeId}"),
            ) {
                Text(
                    text = "已处理",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Green,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
        }

        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = Everforest.CommentGrey,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun AttentionHostPill(
    name: String,
    online: Boolean,
) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = Everforest.Bg1.copy(alpha = 0.9f),
        border = BorderStroke(
            0.8.dp,
            if (online) Everforest.Aqua.copy(alpha = 0.4f) else Everforest.Bg3,
        ),
    ) {
        Text(
            text = if (online) name else "$name · 离线",
            fontSize = 9.5.sp,
            lineHeight = 12.sp,
            fontFamily = FontFamily.Monospace,
            color = if (online) Everforest.Aqua else Everforest.CommentGrey,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .widthIn(max = 104.dp)
                .padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}
