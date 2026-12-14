package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.copyTextToClipboard
import dev.lework.protocol.HubRuntimeMode
import dev.lework.protocol.HubUpdateApplyMode
import dev.lework.protocol.HubUpdatePhase
import dev.lework.store.HostHubUpdateUiState
import dev.lework.store.extractReleaseHighlightSummary
import dev.lework.store.formatHubVersionBadge
import dev.lework.store.formatReleaseSizeMb
import kotlinx.coroutines.delay

internal const val HUB_RUNTIME_INSTALL_CMD =
    "curl -fsSL https://raw.githubusercontent.com/letrahoo/lework/main/scripts/install-hub-runtime.sh | bash"

internal fun hubRuntimeModeLabelZh(mode: HubRuntimeMode, supported: Boolean): String = when (mode) {
    HubRuntimeMode.MANAGED -> if (supported) "托管运行" else "未托管运行"
    HubRuntimeMode.SOURCE -> "源码模式"
    HubRuntimeMode.DEV_PREVIEW -> "Dev 预览"
}

internal fun formatHubPlatformArch(platform: String, arch: String): String {
    val osLabel = when (platform.trim().lowercase()) {
        "darwin" -> "macOS"
        "linux" -> "Linux"
        "win32" -> "Windows"
        else -> platform.trim()
    }
    return listOf(osLabel, arch.trim()).filter { it.isNotEmpty() }.joinToString(" ")
}

internal fun hubUpdatePhaseLabelZh(phase: HubUpdatePhase, latestTag: String?): String {
    val tagPart = latestTag?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
    return when (phase) {
        HubUpdatePhase.IDLE -> "可随时检查主机服务新版本"
        HubUpdatePhase.CHECKING -> "正在检查主机服务新版本…"
        HubUpdatePhase.AVAILABLE -> "发现主机新版本$tagPart"
        HubUpdatePhase.WAITING_IDLE -> "新版本$tagPart 已就绪，等待当前任务空闲后自动重启升级"
        HubUpdatePhase.DOWNLOADING -> "正在下载主机运行包$tagPart…"
        HubUpdatePhase.VERIFYING -> "正在校验安装包完整性（SHA-256）…"
        HubUpdatePhase.STAGING -> "正在解压并预检新版本…"
        HubUpdatePhase.RESTARTING -> "正在重启主机并切换至$tagPart，连接将自动恢复…"
        HubUpdatePhase.UP_TO_DATE -> "当前主机已是最新版本"
        HubUpdatePhase.FAILED -> "主机升级未完成，请查看下方原因"
        HubUpdatePhase.ROLLED_BACK -> "新版本启动异常，已自动回滚至上一稳定版本"
    }
}

@Composable
internal fun HubUpdateInlineBadge(
    uiState: HostHubUpdateUiState,
    modifier: Modifier = Modifier,
) {
    val status = uiState.status
    val badgeSpec: Triple<String, androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color>? = when {
        uiState.isRestartingForUpgrade -> Triple("升级重启中…", Everforest.BoldGold, Everforest.BgYellow)
        status?.phase == HubUpdatePhase.DOWNLOADING ||
            status?.phase == HubUpdatePhase.VERIFYING ||
            status?.phase == HubUpdatePhase.STAGING -> Triple("升级中…", Everforest.Green, Everforest.BgGreen)
        status?.phase == HubUpdatePhase.WAITING_IDLE -> Triple("待空闲升级", Everforest.BoldGold, Everforest.BgYellow)
        status?.phase == HubUpdatePhase.ROLLED_BACK -> Triple("已回滚", Everforest.Red, Everforest.BgRed)
        status?.hasUpdate == true && status.supported -> {
            val tag = status.latestTag ?: formatHubVersionBadge(status.latestVersion) ?: "新版"
            Triple("可升级 $tag", Everforest.Green, Everforest.BgGreen)
        }
        else -> null
    }
    if (badgeSpec == null) return
    val (label, fg, bg) = badgeSpec
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = BorderStroke(0.8.dp, fg.copy(alpha = 0.4f)),
        modifier = modifier.testTag("hub_update_inline_badge"),
    ) {
        Text(
            text = label,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp),
        )
    }
}

@Composable
internal fun HubSelfUpdateCard(
    hostDisplayName: String,
    hubVersion: String,
    uiState: HostHubUpdateUiState,
    onCheckUpdate: () -> Unit,
    onApplyUpdate: (mode: HubUpdateApplyMode, forceWhenBusy: Boolean) -> Unit,
    onCancelUpdate: () -> Unit,
    onToggleAutoUpdate: (enabled: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val status = uiState.status
    val phase = status?.phase ?: HubUpdatePhase.IDLE
    val isInFlightDownload = phase == HubUpdatePhase.DOWNLOADING ||
        phase == HubUpdatePhase.VERIFYING ||
        phase == HubUpdatePhase.STAGING
    val isWaitingIdle = phase == HubUpdatePhase.WAITING_IDLE
    val isRestarting = uiState.isRestartingForUpgrade
    val isChecking = phase == HubUpdatePhase.CHECKING || (uiState.busy && !isInFlightDownload && !isRestarting)
    val canCheck = !isChecking && !isInFlightDownload && !isWaitingIdle && !isRestarting
    val currentVerBadge = formatHubVersionBadge(status?.currentVersion ?: hubVersion) ?: hubVersion
    val latestVerBadge = status?.latestTag ?: formatHubVersionBadge(status?.latestVersion)
    val platformLabel = status?.let { formatHubPlatformArch(it.platform, it.arch) }.orEmpty()
    val sizeLabel = status?.assetSizeBytes?.let { formatReleaseSizeMb(it) }
    val highlight = remember(status?.releaseNotes) {
        status?.releaseNotes?.let { extractReleaseHighlightSummary(it) }
    }
    val busyTasks = status?.busyTaskCount ?: 0

    var showBusyConfirmDialog by remember { mutableStateOf(false) }
    var installCmdCopyCount by remember { mutableIntStateOf(0) }
    var copiedInstallCmd by remember { mutableStateOf(false) }

    LaunchedEffect(installCmdCopyCount) {
        if (installCmdCopyCount > 0) {
            copiedInstallCmd = true
            delay(1_600L)
            copiedInstallCmd = false
        }
    }

    val modeBadgeColor = when {
        status == null -> Everforest.Grey1
        status.supported -> Everforest.Green
        status.runtimeMode == HubRuntimeMode.SOURCE -> Everforest.BoldGold
        else -> Everforest.Grey1
    }
    val modeBadgeBg = when {
        status == null -> Everforest.Bg2
        status.supported -> Everforest.BgGreen
        status.runtimeMode == HubRuntimeMode.SOURCE -> Everforest.BgYellow
        else -> Everforest.Bg2
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(
            1.dp,
            when {
                isRestarting -> Everforest.BoldGold.copy(alpha = 0.5f)
                status?.hasUpdate == true && status.supported -> Everforest.Green.copy(alpha = 0.45f)
                phase == HubUpdatePhase.ROLLED_BACK -> Everforest.Red.copy(alpha = 0.45f)
                else -> Everforest.Bg2
            },
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("hub_self_update_card"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header: title + runtime mode badge + check button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SystemUpdateAlt,
                        contentDescription = null,
                        tint = if (status?.hasUpdate == true && status.supported) Everforest.Green else Everforest.BoldGold,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "主机服务版本",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                    )
                    if (status != null) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = modeBadgeBg,
                            border = BorderStroke(0.8.dp, modeBadgeColor.copy(alpha = 0.35f)),
                        ) {
                            Text(
                                text = hubRuntimeModeLabelZh(status.runtimeMode, status.supported),
                                fontSize = 10.sp,
                                color = modeBadgeColor,
                                modifier = Modifier
                                    .padding(horizontal = 7.dp, vertical = 1.5.dp)
                                    .testTag("hub_update_runtime_mode_badge"),
                            )
                        }
                    }
                }

                if (canCheck || isChecking) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(enabled = canCheck) { onCheckUpdate() }
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                            .testTag("hub_update_check_btn"),
                    ) {
                        if (isChecking) {
                            CircularProgressIndicator(
                                color = Everforest.Green,
                                strokeWidth = 1.6.dp,
                                modifier = Modifier.size(12.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                tint = Everforest.Green,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        Text(
                            text = if (isChecking) "检查中…" else "检查更新",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (canCheck) Everforest.Green else Everforest.Grey1,
                        )
                    }
                }
            }

            // Version & architecture summary line
            val verSummary = buildString {
                append("当前 $currentVerBadge")
                if (status?.hasUpdate == true && !latestVerBadge.isNullOrBlank()) {
                    append("  →  最新 $latestVerBadge")
                }
                if (platformLabel.isNotEmpty()) {
                    append(" · $platformLabel")
                }
                if (!sizeLabel.isNullOrBlank() && status?.hasUpdate == true) {
                    append(" · $sizeLabel")
                }
            }
            Text(
                text = verSummary,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = if (status?.hasUpdate == true) Everforest.Green else Everforest.Grey2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("hub_update_version_summary"),
            )

            // Active status / progress section
            when {
                isRestarting -> {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.BgYellow,
                        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("hub_update_restarting_banner"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                color = Everforest.BoldGold,
                                strokeWidth = 1.8.dp,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = status?.message
                                    ?: uiState.restartingToVersion?.let { "正在重启「$hostDisplayName」并切换至 v$it，连接将自动恢复…" }
                                    ?: "正在重启主机并应用新版本，连接将自动恢复…",
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                color = Everforest.BoldGold,
                            )
                        }
                    }
                }

                isInFlightDownload -> {
                    val fraction = status?.progressFraction?.toFloat()?.coerceIn(0f, 1f)
                    val pctText = formatInstallProgressPercent(fraction)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.testTag("hub_update_progress_section"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = status?.message ?: hubUpdatePhaseLabelZh(phase, latestVerBadge),
                                fontSize = 11.5.sp,
                                color = Everforest.Fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (pctText != null) {
                                Text(
                                    text = pctText,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Everforest.Green,
                                )
                            }
                        }
                        val barMod = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp))
                        if (fraction != null) {
                            LinearProgressIndicator(
                                progress = { fraction },
                                color = Everforest.Green,
                                trackColor = Everforest.Bg2,
                                modifier = barMod,
                            )
                        } else {
                            LinearProgressIndicator(
                                color = Everforest.Green,
                                trackColor = Everforest.Bg2,
                                modifier = barMod,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = onCancelUpdate,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.testTag("hub_update_cancel_btn"),
                            ) {
                                Text("取消升级", fontSize = 11.5.sp, color = Everforest.Grey1)
                            }
                        }
                    }
                }

                isWaitingIdle -> {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.BgYellow,
                        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("hub_update_waiting_idle_banner"),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Schedule,
                                    contentDescription = null,
                                    tint = Everforest.BoldGold,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = status?.message ?: hubUpdatePhaseLabelZh(phase, latestVerBadge),
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                    color = Everforest.BoldGold,
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    onClick = {
                                        if (busyTasks > 0) {
                                            showBusyConfirmDialog = true
                                        } else {
                                            onApplyUpdate(HubUpdateApplyMode.NOW, false)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Everforest.Green,
                                        contentColor = Everforest.BgDim,
                                    ),
                                    shape = RoundedCornerShape(7.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("hub_update_apply_now_from_waiting_btn"),
                                ) {
                                    Text("立即升级", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                                TextButton(
                                    onClick = onCancelUpdate,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("hub_update_cancel_waiting_btn"),
                                ) {
                                    Text("取消等待", fontSize = 11.5.sp, color = Everforest.Grey2)
                                }
                            }
                        }
                    }
                }
            }

            // Release highlight & primary action when managed update is available
            if (status?.supported == true && status.hasUpdate && !isInFlightDownload && !isWaitingIdle && !isRestarting) {
                if (!highlight.isNullOrBlank()) {
                    Text(
                        text = "更新摘要：$highlight",
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = Everforest.Grey2,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = {
                            if (busyTasks > 0) {
                                showBusyConfirmDialog = true
                            } else {
                                onApplyUpdate(HubUpdateApplyMode.NOW, false)
                            }
                        },
                        enabled = !uiState.busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.Green,
                            contentColor = Everforest.BgDim,
                        ),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("hub_update_apply_btn"),
                    ) {
                        Text(
                            text = if (busyTasks > 0) {
                                "升级主机（${busyTasks} 个任务进行中）"
                            } else {
                                "升级主机至 ${latestVerBadge ?: "最新版本"}"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (busyTasks == 0) {
                        TextButton(
                            onClick = { onApplyUpdate(HubUpdateApplyMode.ON_IDLE, false) },
                            enabled = !uiState.busy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("hub_update_schedule_idle_btn"),
                        ) {
                            Text("等空闲升级", fontSize = 11.5.sp, color = Everforest.Grey2)
                        }
                    }
                }
            }

            // Success notice (e.g., after reconnecting onto the newly upgraded version)
            val noticeText = uiState.actionNotice?.takeIf { it.isNotBlank() }
                ?: status?.message?.takeIf { phase == HubUpdatePhase.UP_TO_DATE && it.isNotBlank() }
            if (noticeText != null && !isRestarting && !isInFlightDownload && !isWaitingIdle && uiState.actionError.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.testTag("hub_update_notice_row"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircleOutline,
                        contentDescription = null,
                        tint = Everforest.Green,
                        modifier = Modifier.size(13.5.dp),
                    )
                    Text(
                        text = noticeText,
                        fontSize = 11.5.sp,
                        color = Everforest.Green,
                    )
                }
            }

            // Error / rollback notice
            val errorText = uiState.actionError?.takeIf { it.isNotBlank() }
                ?: status?.error?.takeIf {
                    (phase == HubUpdatePhase.FAILED || phase == HubUpdatePhase.ROLLED_BACK) && it.isNotBlank()
                }
            if (errorText != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgRed,
                    border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("hub_update_error_banner"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = Everforest.Red,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(14.dp),
                        )
                        Text(
                            text = errorText,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = Everforest.Red,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Unmanaged / source-mode guidance with one-click copyable zero-source installer command
            if (status != null && !status.supported) {
                val reason = status.unsupportedReason?.takeIf { it.isNotBlank() }
                    ?: "当前主机未运行在托管运行时模式，暂不支持客户端一键升级。"
                Text(
                    text = reason,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = Everforest.Grey1,
                    modifier = Modifier.testTag("hub_update_unsupported_reason"),
                )
                if (status.runtimeMode != HubRuntimeMode.DEV_PREVIEW) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg2),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 9.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = HUB_RUNTIME_INSTALL_CMD,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.BoldGold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = if (copiedInstallCmd) "已复制" else "复制安装命令",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = Everforest.Green,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        if (copyTextToClipboard(HUB_RUNTIME_INSTALL_CMD)) {
                                            installCmdCopyCount++
                                        }
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                    .testTag("hub_update_copy_install_cmd_btn"),
                            )
                        }
                    }
                }
            }

            // Per-host auto-update on idle switch (only shown when managed runtime is supported)
            if (status?.supported == true) {
                HorizontalDivider(color = Everforest.Bg2)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "空闲时自动更新主机",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Fg,
                        )
                        Text(
                            text = "「$hostDisplayName」没有运行中的任务时自动升级，失败后自动回滚",
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            color = Everforest.Grey1,
                        )
                    }
                    Switch(
                        checked = status.autoUpdateOnIdle,
                        enabled = !uiState.busy && !isRestarting,
                        onCheckedChange = onToggleAutoUpdate,
                        modifier = Modifier
                            .semantics { contentDescription = "空闲时自动更新主机" }
                            .testTag("hub_update_auto_idle_switch"),
                    )
                }
            }
        }
    }

    if (showBusyConfirmDialog) {
        ModalEscapeEffect(onDismiss = { showBusyConfirmDialog = false })
        AlertDialog(
            onDismissRequest = { showBusyConfirmDialog = false },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            modifier = Modifier.testTag("hub_update_busy_confirm_dialog"),
            title = {
                Text(
                    text = "当前主机有 $busyTasks 个任务正在运行",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = "立即升级会短暂重启「$hostDisplayName」的 Hub 服务并中断进行中的任务。推荐选择「等空闲后自动升级」，主机会先在后台完成下载校验，待所有任务结束后再无缝切换。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showBusyConfirmDialog = false
                        onApplyUpdate(HubUpdateApplyMode.ON_IDLE, false)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.Green,
                        contentColor = Everforest.BgDim,
                    ),
                    modifier = Modifier.testTag("hub_update_confirm_on_idle_btn"),
                ) {
                    Text("等空闲后自动升级", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { showBusyConfirmDialog = false },
                    ) {
                        Text("取消", color = Everforest.Grey1)
                    }
                    TextButton(
                        onClick = {
                            showBusyConfirmDialog = false
                            onApplyUpdate(HubUpdateApplyMode.NOW, true)
                        },
                        modifier = Modifier.testTag("hub_update_confirm_force_now_btn"),
                    ) {
                        Text("强制立即升级", color = Everforest.Red, fontWeight = FontWeight.Medium)
                    }
                }
            },
        )
    }
}

@Composable
internal fun MobileHubUpdateDialog(
    hostDisplayName: String,
    hubVersion: String,
    uiState: HostHubUpdateUiState,
    onDismiss: () -> Unit,
    onCheckUpdate: () -> Unit,
    onApplyUpdate: (mode: HubUpdateApplyMode, forceWhenBusy: Boolean) -> Unit,
    onCancelUpdate: () -> Unit,
    onToggleAutoUpdate: (enabled: Boolean) -> Unit,
) {
    ModalEscapeEffect(onDismiss = onDismiss)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        modifier = Modifier.testTag("mobile_hub_update_dialog"),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$hostDisplayName · 主机升级",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(26.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭",
                        tint = Everforest.Grey1,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                HubSelfUpdateCard(
                    hostDisplayName = hostDisplayName,
                    hubVersion = hubVersion,
                    uiState = uiState,
                    onCheckUpdate = onCheckUpdate,
                    onApplyUpdate = onApplyUpdate,
                    onCancelUpdate = onCancelUpdate,
                    onToggleAutoUpdate = onToggleAutoUpdate,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = Everforest.Grey1)
            }
        },
    )
}
