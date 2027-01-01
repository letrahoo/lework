package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.SessionForkStrategy
import dev.lework.store.ConsoleUiState
import dev.lework.store.DraftForkOrigin

/**
 * Compact inline strip inside Desktop & Mobile composers when drafting a lazy Fork session.
 * Zero RPC / zero token compression happens until the user actually sends their first message
 * (or explicitly taps "预览记忆").
 */
@Composable
internal fun ForkDraftComposerStrip(
    origin: DraftForkOrigin,
    selectedEngineId: String,
    isForkingInProgress: Boolean,
    onOpenParent: () -> Unit,
    onToggleStrategy: (SessionForkStrategy) -> Unit,
    onPreviewMemory: () -> Unit,
    onClear: () -> Unit,
) {
    val isCrossEngine = selectedEngineId.isNotBlank() && selectedEngineId != origin.parentEngineId
    val canSwitchToNative = origin.beforeMessageId == null && origin.nativeForkSupported && !isCrossEngine
    val effectiveStrategy = if (isCrossEngine || !origin.nativeForkSupported) {
        SessionForkStrategy.MEMORY
    } else {
        origin.strategy
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg2.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("draft_fork_composer_strip"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (isForkingInProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.8.dp,
                    color = Everforest.Aqua,
                )
                Text(
                    text = if (effectiveStrategy == SessionForkStrategy.NATIVE) {
                        "正在开启「${origin.parentTitle}」分支并发送消息…"
                    } else {
                        "正在按需压缩「${origin.parentTitle}」记忆并发送消息…"
                    },
                    fontSize = 11.5.sp,
                    color = Everforest.Aqua,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("draft_fork_in_progress_label"),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.AccountTree,
                    contentDescription = null,
                    tint = Everforest.Aqua,
                    modifier = Modifier.size(13.5.dp),
                )
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(5.dp))
                        .clickable(onClick = onOpenParent)
                        .testTag("draft_fork_parent_trigger"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "分叉自「${origin.parentTitle}」",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isCrossEngine) {
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = Everforest.BgGreen,
                        ) {
                            Text(
                                text = "${shortEngineLabel(origin.parentEngineId)} → ${shortEngineLabel(selectedEngineId)}",
                                fontSize = 10.sp,
                                color = Everforest.CodeGreen,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    } else {
                        Text(
                            text = when {
                                origin.beforeMessageId != null -> "· 仅继承所选消息之前的对话"
                                effectiveStrategy == SessionForkStrategy.NATIVE -> "· 原生分支（复用缓存）"
                                !origin.customMemory.isNullOrBlank() -> "· 已自定义记忆"
                                else -> "· 发送时按需压缩"
                            },
                            fontSize = 11.sp,
                            color = if (effectiveStrategy == SessionForkStrategy.NATIVE) {
                                Everforest.BoldGold
                            } else {
                                Everforest.Aqua
                            },
                            maxLines = 1,
                        )
                    }
                }

                if (canSwitchToNative) {
                    val nextStrategy = if (effectiveStrategy == SessionForkStrategy.MEMORY) {
                        SessionForkStrategy.NATIVE
                    } else {
                        SessionForkStrategy.MEMORY
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(0.8.dp, Everforest.Bg3),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onToggleStrategy(nextStrategy) }
                            .testTag("draft_fork_strategy_toggle"),
                    ) {
                        Text(
                            text = if (effectiveStrategy == SessionForkStrategy.MEMORY) "改用原生分支" else "改用按需压缩",
                            fontSize = 10.5.sp,
                            color = Everforest.Grey2,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                if (effectiveStrategy == SessionForkStrategy.MEMORY) {
                    Text(
                        text = "预览记忆",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Aqua,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .clickable(onClick = onPreviewMemory)
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("draft_fork_preview_btn"),
                    )
                }

                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "取消分叉关联",
                    tint = Everforest.Grey1,
                    modifier = Modifier
                        .size(18.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .clickable(onClick = onClear)
                        .padding(2.dp)
                        .testTag("draft_fork_clear_btn"),
                )
            }
        }
    }
}

/**
 * Calm empty-canvas view shown when the user clicked Fork and is composing the first message of the
 * forked session (before any RPC or LLM compression has been triggered).
 */
@Composable
internal fun ForkDraftEmptyState(
    state: ConsoleUiState,
    origin: DraftForkOrigin,
    onOpenParent: () -> Unit,
    onPreviewMemory: () -> Unit,
    onClear: () -> Unit,
) {
    val isCrossEngine = state.selectedEngineId.isNotBlank() && state.selectedEngineId != origin.parentEngineId
    val effectiveStrategy = if (isCrossEngine || !origin.nativeForkSupported) {
        SessionForkStrategy.MEMORY
    } else {
        origin.strategy
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 20.dp)
            .testTag("fork_draft_empty_state"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 460.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Everforest.BgBlue.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.35f)),
            ) {
                Box(
                    modifier = Modifier.size(44.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.draftForkingInProgress) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = Everforest.Aqua,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.AccountTree,
                            contentDescription = null,
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }

            Text(
                text = "分叉自「${origin.parentTitle}」",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.BoldFg,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = when {
                    state.draftForkingInProgress && effectiveStrategy == SessionForkStrategy.NATIVE ->
                        "正在克隆父会话上下文并发送你的消息…"
                    state.draftForkingInProgress ->
                        "正在结合你的消息按需提炼父会话记忆并开启新会话，完成后立即开始回答…"
                    origin.beforeMessageId != null ->
                        "新会话只继承所选消息之前的对话。可以改写提问再发送，旧附件不会自动发送。原会话和当前工作文件保持不变。"
                    effectiveStrategy == SessionForkStrategy.NATIVE ->
                        "输入下一条消息并发送，将在 ${shortEngineLabel(origin.parentEngineId)} 内开启独立分支对话并复用上下文缓存；原对话保持不变，取消分叉零开销。"
                    else ->
                        "输入下一条消息即可开启独立新对话。系统会在发送时结合这条消息按需压缩父会话记忆，剔除无关上下文以节省 Token。"
                },
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = Everforest.Grey2,
                textAlign = TextAlign.Center,
            )

            if (!state.draftForkingInProgress) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg3),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onOpenParent)
                            .testTag("fork_draft_back_parent_btn"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = null,
                                tint = Everforest.Grey2,
                                modifier = Modifier.size(13.dp),
                            )
                            Text("返回原会话", fontSize = 12.sp, color = Everforest.Fg)
                        }
                    }

                    if (effectiveStrategy == SessionForkStrategy.MEMORY) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = Everforest.Bg1,
                            border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.4f)),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable(onClick = onPreviewMemory)
                                .testTag("fork_draft_empty_preview_btn"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = Everforest.Aqua,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text("提前预览记忆", fontSize = 12.sp, color = Everforest.Aqua)
                            }
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg3),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onClear)
                            .testTag("fork_draft_empty_cancel_btn"),
                    ) {
                        Text(
                            text = "取消分叉",
                            fontSize = 12.sp,
                            color = Everforest.Grey2,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}
