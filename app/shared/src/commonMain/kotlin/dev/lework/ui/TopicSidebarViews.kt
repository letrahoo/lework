package dev.lework.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.TopicRole
import dev.lework.protocol.TopicStatus
import dev.lework.protocol.TopicSummary
import dev.lework.store.TopicSidebarGroup
import dev.lework.store.topicRoleLabel
import dev.lework.ui.desktop.LeworkContextMenuEntry
import dev.lework.ui.desktop.LeworkDesktopContextMenuHost
import dev.lework.ui.desktop.LeworkIconActionButton
import dev.lework.ui.desktop.LeworkPinIcon
import dev.lework.ui.desktop.LeworkTooltip

/** Crisp Lucide-style stacked-layers vector glyph for Work Topics (matches `LeworkPinIcon`). */
internal val LeworkTopicIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "LeworkTopic",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // Top diamond
            moveTo(12f, 3.5f)
            lineTo(20.5f, 8f)
            lineTo(12f, 12.5f)
            lineTo(3.5f, 8f)
            close()
            // Middle layer
            moveTo(3.5f, 12.2f)
            lineTo(12f, 16.7f)
            lineTo(20.5f, 12.2f)
            // Bottom layer
            moveTo(3.5f, 16.2f)
            lineTo(12f, 20.7f)
            lineTo(20.5f, 16.2f)
        }
    }.build()
}

/**
 * First-class Desktop Topic row sitting at the exact same indentation level as standalone
 * `DesktopSessionRow` siblings inside an expanded Project directory.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DesktopTopicSidebarRow(
    group: TopicSidebarGroup,
    collapsed: Boolean,
    inspected: Boolean,
    nestedInHostSection: Boolean = false,
    onToggleCollapse: () -> Unit,
    onInspectTopic: () -> Unit,
    onNewSessionInTopic: () -> Unit,
    onTogglePin: () -> Unit,
    onEditTopic: () -> Unit,
    onToggleArchive: () -> Unit,
    onDeleteTopic: () -> Unit,
) {
    val topic = group.topic
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val hasSessions = group.sessions.isNotEmpty()
    val isArchived = topic.status == TopicStatus.ARCHIVED

    val projectRailModifier = Modifier
        .drawBehind {
            val guideX = 9.dp.toPx()
            drawLine(
                color = Everforest.Bg3.copy(alpha = 0.55f),
                start = Offset(guideX, 0f),
                end = Offset(guideX, size.height),
                strokeWidth = 1.dp.toPx(),
            )
        }
        .padding(start = 15.dp)

    val hostRailModifier = if (nestedInHostSection) {
        Modifier
            .drawBehind {
                val railX = 7.dp.toPx()
                drawLine(
                    color = Everforest.Bg3.copy(alpha = 0.42f),
                    start = Offset(railX, 0f),
                    end = Offset(railX, size.height),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(start = 12.dp)
    } else {
        Modifier
    }

    LeworkDesktopContextMenuHost(
        modifier = Modifier
            .fillMaxWidth()
            .then(hostRailModifier)
            .then(projectRailModifier),
        entriesProvider = {
            listOf(
                LeworkContextMenuEntry.Action(
                    id = "inspect_topic_${topic.id}",
                    label = "查看专题概览",
                    icon = LeworkTopicIcon,
                    accent = true,
                    onClick = onInspectTopic,
                ),
                LeworkContextMenuEntry.Action(
                    id = "new_session_topic_${topic.id}",
                    label = "在专题下新建会话",
                    icon = Icons.Rounded.Add,
                    onClick = onNewSessionInTopic,
                ),
                LeworkContextMenuEntry.Divider,
                LeworkContextMenuEntry.Action(
                    id = "pin_topic_${topic.id}",
                    label = if (topic.pinned) "取消置顶" else "置顶专题",
                    icon = LeworkPinIcon,
                    onClick = onTogglePin,
                ),
                LeworkContextMenuEntry.Action(
                    id = "edit_topic_${topic.id}",
                    label = "编辑专题…",
                    icon = Icons.Rounded.Edit,
                    onClick = onEditTopic,
                ),
                LeworkContextMenuEntry.Action(
                    id = "archive_topic_${topic.id}",
                    label = if (isArchived) "恢复为活跃专题" else "归档专题",
                    icon = if (isArchived) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                    onClick = onToggleArchive,
                ),
                LeworkContextMenuEntry.Divider,
                LeworkContextMenuEntry.Action(
                    id = "delete_topic_${topic.id}",
                    label = "删除专题…",
                    icon = Icons.Rounded.DeleteOutline,
                    destructive = true,
                    onClick = onDeleteTopic,
                ),
            )
        },
    ) {
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = when {
                inspected -> Everforest.Bg2
                hovered -> Everforest.Bg1.copy(alpha = 0.92f)
                else -> Everforest.Bg1.copy(alpha = 0.36f)
            },
            border = if (inspected) {
                BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f))
            } else {
                BorderStroke(0.6.dp, Everforest.Bg3.copy(alpha = 0.45f))
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 1.5.dp)
                .testTag("topic_row_${topic.id}")
                .clip(RoundedCornerShape(9.dp))
                .hoverable(hoverSource)
                .combinedClickable(
                    interactionSource = hoverSource,
                    indication = null,
                    onClick = onInspectTopic,
                ),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(start = 5.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .clickable(enabled = hasSessions, onClick = onToggleCollapse)
                            .testTag("topic_toggle_${topic.id}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (hasSessions) {
                            Icon(
                                imageVector = if (collapsed) {
                                    Icons.AutoMirrored.Rounded.KeyboardArrowRight
                                } else {
                                    Icons.Rounded.KeyboardArrowDown
                                },
                                contentDescription = if (collapsed) "展开专题会话" else "收起专题会话",
                                tint = Everforest.CommentGrey,
                                modifier = Modifier.size(14.dp),
                            )
                        } else {
                            Icon(
                                imageVector = LeworkTopicIcon,
                                contentDescription = null,
                                tint = if (inspected) Everforest.BoldGold else Everforest.Aqua,
                                modifier = Modifier.size(12.5.dp),
                            )
                        }
                    }

                    if (hasSessions) {
                        Icon(
                            imageVector = LeworkTopicIcon,
                            contentDescription = null,
                            tint = when {
                                inspected -> Everforest.BoldGold
                                topic.p0Count > 0 -> Everforest.SoftRed
                                else -> Everforest.Aqua
                            },
                            modifier = Modifier.size(13.5.dp),
                        )
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (topic.pinned) {
                                Icon(
                                    imageVector = LeworkPinIcon,
                                    contentDescription = "已置顶",
                                    tint = Everforest.BoldGold,
                                    modifier = Modifier.size(10.5.dp),
                                )
                            }
                            Text(
                                text = topic.title,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (inspected) Everforest.BoldGold else Everforest.HeadingWarm,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        val metaLine = buildTopicSubtitleLine(group)
                        if (metaLine.isNotEmpty()) {
                            Text(
                                text = metaLine,
                                fontSize = 10.5.sp,
                                color = if (topic.openItemCount == 0 && topic.doneItemCount > 0) {
                                    Everforest.CodeGreen
                                } else {
                                    Everforest.CommentGrey
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (group.hasConcurrentWriters && !hovered) {
                        LeworkTooltip(
                            label = "多个会话并发运行中",
                            subtitle = "同一专题当前有 ${group.runningCount + group.waitingPermissionCount} 个活跃会话，注意避免同时修改同一文件",
                        ) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = Everforest.BgYellow,
                            ) {
                                Text(
                                    text = "并发",
                                    fontSize = 9.5.sp,
                                    color = Everforest.BoldGold,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }

                    TopicRiskPill(topic = topic)

                    SidebarHeaderActivityBadges(
                        runningCount = group.runningCount,
                        waitingCount = group.waitingPermissionCount,
                        unreadCount = group.unreadCount,
                    )

                    if (hovered) {
                        LeworkIconActionButton(
                            icon = Icons.Rounded.Add,
                            tooltip = "在「${topic.title}」下新建会话",
                            idleTint = Everforest.Grey1,
                            hoverTint = Everforest.Green,
                            size = 22.dp,
                            iconSize = 13.5.dp,
                            testTag = "topic_new_session_${topic.id}",
                            onClick = onNewSessionInTopic,
                        )
                    } else {
                        Text(
                            text = "${group.sessions.size}",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.CommentGrey,
                            modifier = Modifier.padding(horizontal = 2.dp),
                        )
                    }
                }
                TopicCardProgressTrack(
                    doneCount = topic.doneItemCount,
                    openCount = topic.openItemCount,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 8.dp, bottom = 4.dp)
                        .testTag("topic_progress_bar_${topic.id}"),
                )
            }
        }
    }
}

/**
 * Touch-friendly Mobile Topic row sitting as an equal peer alongside standalone sessions
 * inside an expanded Project directory in `SessionDrawer`.
 */
@Composable
internal fun MobileTopicSidebarRow(
    group: TopicSidebarGroup,
    collapsed: Boolean,
    inspected: Boolean,
    nestedInHostSection: Boolean = false,
    onToggleCollapse: () -> Unit,
    onInspectTopic: () -> Unit,
    onNewSessionInTopic: () -> Unit,
    onTogglePin: () -> Unit,
    onEditTopic: () -> Unit,
    onToggleArchive: () -> Unit,
    onDeleteTopic: () -> Unit,
) {
    val topic = group.topic
    val hasSessions = group.sessions.isNotEmpty()
    val isArchived = topic.status == TopicStatus.ARCHIVED
    var menuExpanded by remember(topic.id) { mutableStateOf(false) }

    val indentModifier = Modifier
        .padding(start = if (nestedInHostSection) 24.dp else 14.dp, top = 2.dp, bottom = 2.dp)

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (inspected) Everforest.Bg2 else Everforest.Bg1.copy(alpha = 0.55f),
        border = BorderStroke(
            width = if (inspected) 1.dp else 0.7.dp,
            color = if (inspected) Everforest.BoldGold.copy(alpha = 0.45f) else Everforest.Bg3.copy(alpha = 0.55f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .then(indentModifier)
            .testTag("mobile_topic_row_${topic.id}")
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onInspectTopic),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = hasSessions, onClick = onToggleCollapse)
                        .testTag("mobile_topic_toggle_${topic.id}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = when {
                            !hasSessions -> LeworkTopicIcon
                            collapsed -> Icons.AutoMirrored.Rounded.KeyboardArrowRight
                            else -> Icons.Rounded.KeyboardArrowDown
                        },
                        contentDescription = if (collapsed) "展开专题" else "收起专题",
                        tint = if (hasSessions) Everforest.CommentGrey else Everforest.Aqua,
                        modifier = Modifier.size(16.dp),
                    )
                }

                if (hasSessions) {
                    Icon(
                        imageVector = LeworkTopicIcon,
                        contentDescription = null,
                        tint = if (topic.p0Count > 0) Everforest.SoftRed else Everforest.Aqua,
                        modifier = Modifier.size(14.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = topic.title,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (inspected) Everforest.BoldGold else Everforest.HeadingWarm,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildTopicSubtitleLine(group)
                    if (meta.isNotEmpty()) {
                        Text(
                            text = meta,
                            fontSize = 10.5.sp,
                            color = if (topic.openItemCount == 0 && topic.doneItemCount > 0) {
                                Everforest.CodeGreen
                            } else {
                                Everforest.CommentGrey
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                TopicRiskPill(topic = topic)

                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onNewSessionInTopic)
                        .testTag("mobile_topic_new_session_${topic.id}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "在专题下新建会话",
                        tint = Everforest.Green,
                        modifier = Modifier.size(16.dp),
                    )
                }

                Box {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { menuExpanded = true }
                            .testTag("mobile_topic_menu_${topic.id}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = "更多专题操作",
                            tint = Everforest.Grey1,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = Everforest.Bg1,
                    ) {
                        DropdownMenuItem(
                            text = { Text("查看专题概览", fontSize = 13.sp, color = Everforest.Fg) },
                            leadingIcon = { Icon(LeworkTopicIcon, null, tint = Everforest.Aqua, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onInspectTopic()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (topic.pinned) "取消置顶" else "置顶专题", fontSize = 13.sp, color = Everforest.Fg) },
                            leadingIcon = { Icon(LeworkPinIcon, null, tint = Everforest.BoldGold, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onTogglePin()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("编辑专题", fontSize = 13.sp, color = Everforest.Fg) },
                            leadingIcon = { Icon(Icons.Rounded.Edit, null, tint = Everforest.Grey1, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onEditTopic()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (isArchived) "恢复活跃" else "归档专题", fontSize = 13.sp, color = Everforest.Fg) },
                            leadingIcon = {
                                Icon(
                                    if (isArchived) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                                    null,
                                    tint = Everforest.Grey1,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onToggleArchive()
                            },
                        )
                        HorizontalDivider(color = Everforest.Bg2)
                        DropdownMenuItem(
                            text = { Text("删除专题", fontSize = 13.sp, color = Everforest.SoftRed) },
                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = Everforest.SoftRed, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onDeleteTopic()
                            },
                        )
                    }
                }
            }
            TopicCardProgressTrack(
                doneCount = topic.doneItemCount,
                openCount = topic.openItemCount,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 10.dp, bottom = 5.dp)
                    .testTag("mobile_topic_progress_bar_${topic.id}"),
            )
        }
    }
}

@Composable
internal fun TopicRiskPill(topic: TopicSummary) {
    when {
        topic.p0Count > 0 -> {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = Everforest.BgRed,
            ) {
                Text(
                    text = "P0·${topic.p0Count}",
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.SoftRed,
                    modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.dp),
                )
            }
        }
        topic.needsConfirmationCount > 0 -> {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = Everforest.BgYellow,
            ) {
                Text(
                    text = "待定·${topic.needsConfirmationCount}",
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.BoldGold,
                    modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.dp),
                )
            }
        }
    }
}

@Composable
internal fun TopicRoleBadgePill(role: TopicRole?) {
    val label = topicRoleLabel(role) ?: return
    val (bg, fg) = when (role) {
        TopicRole.MAIN -> Everforest.BgGreen to Everforest.CodeGreen
        TopicRole.DESIGN -> Everforest.BgBlue to Everforest.Aqua
        TopicRole.REVIEW -> Everforest.BgYellow to Everforest.BoldGold
        TopicRole.DEBUG -> Everforest.BgRed to Everforest.SoftRed
        TopicRole.RESEARCH -> Everforest.Bg2 to Everforest.Purple
        TopicRole.OPS -> Everforest.Bg2 to Everforest.Orange
        null -> return
    }
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = bg,
    ) {
        Text(
            text = label,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
        )
    }
}

@Composable
internal fun SidebarNoiseBucketRow(
    projectKey: String,
    count: Int,
    expanded: Boolean,
    nestedInHostSection: Boolean = false,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = if (nestedInHostSection) 27.dp else 18.dp, top = 2.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .testTag("noise_bucket_$projectKey"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = Everforest.Grey0,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = "杂项 / 探活 ($count)",
            fontSize = 10.5.sp,
            color = Everforest.Grey0,
        )
    }
}

@Composable
internal fun TopicHeaderStatusPill(
    topic: TopicSummary,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (active) Everforest.Bg2 else Everforest.Bg1,
        border = BorderStroke(
            width = 1.dp,
            color = when {
                active -> Everforest.BoldGold.copy(alpha = 0.65f)
                topic.p0Count > 0 -> Everforest.SoftRed.copy(alpha = 0.45f)
                else -> Everforest.Aqua.copy(alpha = 0.35f)
            },
        ),
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .testTag("topbar_topic_pill"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = LeworkTopicIcon,
                contentDescription = null,
                tint = if (topic.p0Count > 0) Everforest.SoftRed else Everforest.Aqua,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = topic.title,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                color = if (active) Everforest.BoldGold else Everforest.Fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 132.dp),
            )
            TopicRiskPill(topic = topic)
            val totalItems = topic.openItemCount + topic.doneItemCount
            if (totalItems > 0 && topic.p0Count == 0 && topic.needsConfirmationCount == 0) {
                val allDone = topic.openItemCount == 0
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = if (allDone) Everforest.BgGreen else Everforest.Bg2,
                ) {
                    Text(
                        text = if (allDone) "✓ ${topic.doneItemCount}/${totalItems}" else "${topic.doneItemCount}/${totalItems}",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        color = if (allDone) Everforest.CodeGreen else Everforest.Grey1,
                        modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TopicCardProgressTrack(
    doneCount: Int,
    openCount: Int,
    modifier: Modifier = Modifier,
) {
    val total = doneCount + openCount
    if (total <= 0) return
    val targetProgress = (doneCount.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(targetValue = targetProgress)
    val allDone = openCount == 0 && doneCount > 0

    Box(
        modifier = modifier
            .height(2.5.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(Everforest.Bg3.copy(alpha = 0.7f)),
    ) {
        if (animatedProgress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedProgress)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (allDone) Everforest.CodeGreen else Everforest.Green),
            )
        }
    }
}

private fun buildTopicSubtitleLine(group: TopicSidebarGroup): String {
    val t = group.topic
    val parts = mutableListOf<String>()
    val totalItems = t.openItemCount + t.doneItemCount
    if (totalItems > 0) {
        if (t.openItemCount == 0) {
            parts.add("已全部闭环 ${t.doneItemCount}/$totalItems")
        } else {
            parts.add("进度 ${t.doneItemCount}/$totalItems")
        }
    }
    if (t.waitingCount > 0) parts.add("等待前置 ${t.waitingCount}")
    if (t.decisionCount > 0) parts.add("决策 ${t.decisionCount}")
    if (parts.isEmpty() && !t.goal.isNullOrBlank()) {
        return t.goal
    }
    return parts.joinToString(" · ")
}
