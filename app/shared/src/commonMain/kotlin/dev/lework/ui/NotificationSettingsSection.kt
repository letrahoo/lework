package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.platform.LocalNotificationPermission
import dev.lework.platform.localDateTimeParts
import dev.lework.protocol.*
import dev.lework.store.NotificationCenterUiState

private fun channelTypeDisplayName(type: NotificationChannelType): String = when (type) {
    NotificationChannelType.FEISHU -> "飞书机器人"
    NotificationChannelType.WECOM -> "企业微信机器人"
    NotificationChannelType.TELEGRAM -> "Telegram Bot"
    NotificationChannelType.BARK -> "Bark"
    NotificationChannelType.WEBHOOK -> "通用 Webhook"
}

private fun channelTypeDefaultName(type: NotificationChannelType): String = when (type) {
    NotificationChannelType.FEISHU -> "飞书群通知"
    NotificationChannelType.WECOM -> "企业微信通知"
    NotificationChannelType.TELEGRAM -> "Telegram 通知"
    NotificationChannelType.BARK -> "Bark 推送"
    NotificationChannelType.WEBHOOK -> "自定义 Webhook"
}

private fun channelTypeHint(type: NotificationChannelType): String = when (type) {
    NotificationChannelType.FEISHU -> "发送带会话跳转链接的飞书交互卡片，支持可选加签密钥。"
    NotificationChannelType.WECOM -> "通过企业微信机器人向指定群聊发送提醒。"
    NotificationChannelType.TELEGRAM -> "通过 Telegram 机器人发送提醒。自定义 API 服务会收到 Bot Token。"
    NotificationChannelType.BARK -> "在 iOS 和 macOS 上接收锁屏提醒，审批与异常会标为时效性通知。"
    NotificationChannelType.WEBHOOK -> "向指定地址发送 JSON 消息，可用 HMAC-SHA256 签名验证来源。"
}

private fun eventKindLabel(kind: NotificationEventKind): String = when (kind) {
    NotificationEventKind.APPROVAL_NEEDED -> "等待审批"
    NotificationEventKind.TURN_COMPLETED -> "任务完成"
    NotificationEventKind.TURN_FAILED -> "执行异常"
}

private fun formatDeliveryClock(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    val p = localDateTimeParts(epochMs)
    val hh = p.hour.toString().padStart(2, '0')
    val mm = p.minute.toString().padStart(2, '0')
    val ss = p.second.toString().padStart(2, '0')
    return "$hh:$mm:$ss"
}

@Composable
internal fun NotificationSettingsSheet(
    state: NotificationCenterUiState,
    hostDisplayName: String,
    isConnected: Boolean,
    onRefresh: () -> Unit,
    onSetLocalEnabled: (Boolean) -> Unit,
    onSetNotifyFocusedOther: (Boolean) -> Unit,
    onRequestLocalPermission: () -> Unit,
    onTestLocalNotification: () -> Unit,
    onUpdateHubSettings: (NotificationSettingsPatch) -> Unit,
    onUpsertChannel: (NotificationChannelInput, onSuccess: () -> Unit) -> Unit,
    onRemoveChannel: (String) -> Unit,
    onTestHubNotification: (channelId: String?, includeClientPush: Boolean?) -> Unit,
    onClearFeedback: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 20.dp)
            .testTag("mobile_notification_settings_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "消息推送",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                )
                Text(
                    text = "配置本机系统通知与 $hostDisplayName 的多通道推送",
                    fontSize = 12.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = {
                    onClearFeedback()
                    onDismiss()
                },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭消息推送设置",
                    tint = Everforest.Grey1,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NotificationSettingsSection(
                state = state,
                hostDisplayName = hostDisplayName,
                isConnected = isConnected,
                onRefresh = onRefresh,
                onSetLocalEnabled = onSetLocalEnabled,
                onSetNotifyFocusedOther = onSetNotifyFocusedOther,
                onRequestLocalPermission = onRequestLocalPermission,
                onTestLocalNotification = onTestLocalNotification,
                onUpdateHubSettings = onUpdateHubSettings,
                onUpsertChannel = onUpsertChannel,
                onRemoveChannel = onRemoveChannel,
                onTestHubNotification = onTestHubNotification,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NotificationSettingsSection(
    state: NotificationCenterUiState,
    hostDisplayName: String,
    isConnected: Boolean,
    onRefresh: () -> Unit,
    onSetLocalEnabled: (Boolean) -> Unit,
    onSetNotifyFocusedOther: (Boolean) -> Unit,
    onRequestLocalPermission: () -> Unit,
    onTestLocalNotification: () -> Unit,
    onUpdateHubSettings: (NotificationSettingsPatch) -> Unit,
    onUpsertChannel: (NotificationChannelInput, onSuccess: () -> Unit) -> Unit,
    onRemoveChannel: (String) -> Unit,
    onTestHubNotification: (channelId: String?, includeClientPush: Boolean?) -> Unit,
) {
    var showAdvancedRules by remember { mutableStateOf(false) }
    var showRecentDeliveries by remember { mutableStateOf(false) }
    var editingChannel by remember { mutableStateOf<NotificationChannelSummary?>(null) }
    var showAddChannelDialog by remember { mutableStateOf(false) }
    var confirmingRemoveChannel by remember { mutableStateOf<NotificationChannelSummary?>(null) }

    val snapshot = state.snapshot
    val settings = snapshot?.settings
    val channels = snapshot?.channels.orEmpty()

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("notification_settings_section"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Section header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Notifications,
                        contentDescription = null,
                        tint = Everforest.Green,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "消息推送",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                    )
                    val badgeText = when {
                        !isConnected || !state.hubSupported -> "仅本机设置"
                        state.loading -> "正在同步…"
                        settings == null -> "未同步"
                        !settings.enabled -> "主机推送已关闭"
                        channels.any { it.enabled } -> "${channels.count { it.enabled }} 个外部通道"
                        !settings.clientPushEnabled || !state.localEnabled -> "本机提醒已关闭"
                        state.localPermission != LocalNotificationPermission.GRANTED -> "未获系统授权"
                        else -> "本机提醒已开启"
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (settings?.enabled == false) Everforest.Bg2 else Everforest.BgGreen,
                        border = BorderStroke(
                            1.dp,
                            if (settings?.enabled == false) Everforest.Bg3 else Everforest.Green.copy(alpha = 0.35f),
                        ),
                    ) {
                        Text(
                            text = badgeText,
                            fontSize = 10.5.sp,
                            color = if (settings?.enabled == false) Everforest.Grey1 else Everforest.Green,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
                if (isConnected) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(enabled = !state.loading) { onRefresh() }
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                            .testTag("notif_btn_refresh"),
                    ) {
                        if (state.loading) {
                            CircularProgressIndicator(
                                color = Everforest.Green,
                                strokeWidth = 1.6.dp,
                                modifier = Modifier.size(11.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "刷新推送配置",
                                tint = Everforest.Grey1,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        Text(
                            text = if (state.loading) "同步中…" else "刷新",
                            fontSize = 11.sp,
                            color = Everforest.Grey1,
                        )
                    }
                }
            }

            // Inline feedback banners (UX #5 immediate response, non-blocking)
            state.noticeText?.takeIf { it.isNotBlank() }?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgGreen,
                    border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("notif_notice_banner"),
                ) {
                    Text(
                        text = msg,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = Everforest.Green,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }
            state.errorText?.takeIf { it.isNotBlank() }?.let { err ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgRed,
                    border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("notif_error_banner"),
                ) {
                    Text(
                        text = err,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = Everforest.Red,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }

            // Block A: Local Device Native Notification Card
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, Everforest.Bg2),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = state.localChannelLabel,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.Fg,
                            )
                            Text(
                                text = if (isConnected && state.needsIosPushSetup && state.localEnabled) {
                                    "当前主机还没配置 Apple 推送。连接中可接收提醒，锁屏后可能收不到。"
                                } else {
                                    "优先提醒在线电脑，其次提醒手机。正在查看的会话不会重复提醒。"
                                },
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = Everforest.Grey1,
                            )
                        }
                        Switch(
                            checked = state.localEnabled,
                            enabled = state.localSupported,
                            onCheckedChange = onSetLocalEnabled,
                            colors = notificationSwitchColors(),
                            modifier = Modifier.testTag("notif_switch_local_enabled"),
                        )
                    }

                    if (state.localEnabled && state.localSupported) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "前台查看其他会话时也提醒",
                                fontSize = 11.5.sp,
                                color = Everforest.Grey2,
                            )
                            Switch(
                                checked = state.notifyWhenFocusedOtherSession,
                                onCheckedChange = onSetNotifyFocusedOther,
                                colors = notificationSwitchColors(),
                                modifier = Modifier.testTag("notif_switch_local_other_session"),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val permStatusLabel = when (state.localPermission) {
                            LocalNotificationPermission.GRANTED -> "系统权限：已开启"
                            LocalNotificationPermission.NOT_DETERMINED -> "系统权限：待授权"
                            LocalNotificationPermission.DENIED -> "系统权限：未开启"
                            LocalNotificationPermission.UNSUPPORTED -> "当前环境不支持系统通知"
                        }
                        val permColor = when (state.localPermission) {
                            LocalNotificationPermission.GRANTED -> Everforest.Green
                            LocalNotificationPermission.DENIED -> Everforest.Red
                            else -> Everforest.BoldGold
                        }
                        Text(
                            text = permStatusLabel,
                            fontSize = 11.sp,
                            color = permColor,
                            modifier = Modifier.weight(1f),
                        )

                        if (state.localPermission == LocalNotificationPermission.NOT_DETERMINED ||
                            state.localPermission == LocalNotificationPermission.DENIED
                        ) {
                            OutlinedButton(
                                onClick = onRequestLocalPermission,
                                border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.5f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(7.dp),
                                modifier = Modifier
                                    .heightIn(min = 36.dp)
                                    .testTag("notif_btn_request_permission"),
                            ) {
                                Text(
                                    text = "请求权限",
                                    fontSize = 11.sp,
                                    color = Everforest.BoldGold,
                                )
                            }
                        }

                        if (state.localSupported) {
                            val testingLocal = state.testingTargetId == "local_device"
                            Button(
                                onClick = onTestLocalNotification,
                                enabled = state.testingTargetId == null,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Everforest.BgGreen,
                                    contentColor = Everforest.Green,
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(7.dp),
                                modifier = Modifier
                                    .heightIn(min = 36.dp)
                                    .testTag("notif_btn_test_local"),
                            ) {
                                Text(
                                    text = if (testingLocal) "发送中…" else "测试本机通知",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }

            // Block B: Hub Rules & Host-Native Session Watchdog (when connected & supported)
            if (isConnected && state.hubSupported && snapshot != null) {
                val hubSettings = snapshot.settings
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Everforest.Bg1,
                    border = BorderStroke(1.dp, Everforest.Bg2),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "Lework Hub 主机推送总开关",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Everforest.Fg,
                                )
                                Text(
                                    text = "当前主机：$hostDisplayName · ${snapshot.connectedClientCount} 台客户端在线",
                                    fontSize = 11.sp,
                                    color = Everforest.Grey1,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Switch(
                                checked = hubSettings.enabled,
                                enabled = !state.saving,
                                onCheckedChange = { enabled ->
                                    onUpdateHubSettings(NotificationSettingsPatch(enabled = enabled))
                                },
                                colors = notificationSwitchColors(),
                                modifier = Modifier.testTag("notif_switch_hub_enabled"),
                            )
                        }

                        if (hubSettings.enabled) {
                            HorizontalDivider(color = Everforest.Bg2)

                            // Trigger events
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "触发提醒的场景",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Grey2,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    NotificationEventKind.entries.forEach { kind ->
                                        val selected = kind in hubSettings.events
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = if (selected) Everforest.BgGreen else Everforest.Bg0,
                                            border = BorderStroke(
                                                1.dp,
                                                if (selected) Everforest.Green.copy(alpha = 0.55f) else Everforest.Bg3,
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .clickable(enabled = !state.saving) {
                                                    val nextEvents = if (selected) {
                                                        hubSettings.events - kind
                                                    } else {
                                                        hubSettings.events + kind
                                                    }
                                                    onUpdateHubSettings(NotificationSettingsPatch(events = nextEvents))
                                                }
                                                .testTag("notif_event_chip_${kind.name.lowercase()}"),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                if (selected) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Check,
                                                        contentDescription = null,
                                                        tint = Everforest.Green,
                                                        modifier = Modifier.size(12.dp),
                                                    )
                                                }
                                                Text(
                                                    text = eventKindLabel(kind),
                                                    fontSize = 11.sp,
                                                    color = if (selected) Everforest.Green else Everforest.Grey1,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Host-native session offline watchdog toggle
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    val watchedSuffix = if (snapshot.activeWatchedHostSessions > 0) {
                                        "（当前监控 ${snapshot.activeWatchedHostSessions} 个运行中会话）"
                                    } else {
                                        ""
                                    }
                                    Text(
                                        text = "提醒我关注主机上的终端会话$watchedSuffix",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Everforest.Fg,
                                    )
                                    Text(
                                        text = "主机会跟踪运行中的终端会话，并按你的设置发送提醒。",
                                        fontSize = 10.5.sp,
                                        lineHeight = 14.5.sp,
                                        color = Everforest.Grey1,
                                    )
                                }
                                Switch(
                                    checked = hubSettings.watchHostSessions,
                                    enabled = !state.saving,
                                    onCheckedChange = { watch ->
                                        onUpdateHubSettings(NotificationSettingsPatch(watchHostSessions = watch))
                                    },
                                    colors = notificationSwitchColors(),
                                    modifier = Modifier.testTag("notif_switch_watch_host_sessions"),
                                )
                            }

                            // Collapsible advanced anti-noise thresholds (UX #2 hide until needed)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { showAdvancedRules = !showAdvancedRules }
                                    .padding(vertical = 2.dp)
                                    .testTag("notif_toggle_advanced"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "高级防打扰参数（审批宽限 ${hubSettings.approvalDelayMs / 1000}s · 任务时长阈值 ${hubSettings.minTurnDurationMs / 1000}s）",
                                    fontSize = 11.sp,
                                    color = Everforest.CommentGrey,
                                )
                                Icon(
                                    imageVector = if (showAdvancedRules) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = null,
                                    tint = Everforest.CommentGrey,
                                    modifier = Modifier.size(16.dp),
                                )
                            }

                            if (showAdvancedRules) {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(top = 2.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "向已授权的设备发送提醒",
                                            fontSize = 11.5.sp,
                                            color = Everforest.Grey2,
                                        )
                                        Switch(
                                            checked = hubSettings.clientPushEnabled,
                                            enabled = !state.saving,
                                            onCheckedChange = { enabled ->
                                                onUpdateHubSettings(
                                                    NotificationSettingsPatch(clientPushEnabled = enabled),
                                                )
                                            },
                                            colors = notificationSwitchColors(),
                                            modifier = Modifier.testTag("notif_switch_hub_client_push"),
                                        )
                                    }

                                    DelayPresetRow(
                                        label = "审批等待宽限（在线时）",
                                        optionsSec = listOf(0, 5, 12, 30),
                                        selectedSec = hubSettings.approvalDelayMs / 1000,
                                        enabled = !state.saving,
                                        tagPrefix = "notif_approval_delay_",
                                        onSelectSec = { sec ->
                                            onUpdateHubSettings(
                                                NotificationSettingsPatch(approvalDelayMs = sec * 1000),
                                            )
                                        },
                                    )

                                    DelayPresetRow(
                                        label = "任务完成阈值（在线时）",
                                        optionsSec = listOf(0, 15, 30, 60),
                                        selectedSec = hubSettings.minTurnDurationMs / 1000,
                                        enabled = !state.saving,
                                        tagPrefix = "notif_min_turn_",
                                        onSelectSec = { sec ->
                                            onUpdateHubSettings(
                                                NotificationSettingsPatch(minTurnDurationMs = sec * 1000),
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                // Block C: Extensible Third-Party Channels
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Everforest.Bg1,
                    border = BorderStroke(1.dp, Everforest.Bg2),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "第三方推送通道（${channels.size}）",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Everforest.Fg,
                                )
                                Text(
                                    text = "支持飞书、企业微信、Telegram、Bark 与通用 Webhook，可同时启用多条通道",
                                    fontSize = 10.5.sp,
                                    color = Everforest.Grey1,
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = Everforest.BgGreen,
                                border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.4f)),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .clickable {
                                        editingChannel = null
                                        showAddChannelDialog = true
                                    }
                                    .testTag("notif_btn_add_channel"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Add,
                                        contentDescription = null,
                                        tint = Everforest.Green,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = "添加通道",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Everforest.Green,
                                    )
                                }
                            }
                        }

                        if (channels.isEmpty()) {
                            Text(
                                text = "还没有外部通道。添加后，即使客户端已收到提醒，这些通道也会独立推送。",
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = Everforest.CommentGrey,
                                modifier = Modifier
                                    .padding(vertical = 2.dp)
                                    .testTag("notif_empty_channels_hint"),
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                channels.forEach { ch ->
                                    NotificationChannelRow(
                                        channel = ch,
                                        busy = state.saving || state.testingTargetId != null,
                                        isTesting = state.testingTargetId == ch.id,
                                        onToggleEnabled = { nextEnabled ->
                                            onUpsertChannel(
                                                NotificationChannelInput(
                                                    id = ch.id,
                                                    name = ch.name,
                                                    type = ch.type,
                                                    enabled = nextEnabled,
                                                    events = ch.events,
                                                    url = ch.url,
                                                    chatId = ch.chatId,
                                                    apiBaseUrl = ch.apiBaseUrl,
                                                ),
                                                {},
                                            )
                                        },
                                        onTest = { onTestHubNotification(ch.id, false) },
                                        onEdit = {
                                            editingChannel = ch
                                            showAddChannelDialog = true
                                        },
                                        onRequestRemove = { confirmingRemoveChannel = ch },
                                    )
                                }
                            }
                        }
                    }
                }

                // Block D: Recent Delivery Diagnostics (collapsible, only shown when records exist)
                if (snapshot.recentDeliveries.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg2),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { showRecentDeliveries = !showRecentDeliveries }
                                    .testTag("notif_toggle_history"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "最近推送记录（${snapshot.recentDeliveries.size}）",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Grey2,
                                )
                                Icon(
                                    imageVector = if (showRecentDeliveries) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = null,
                                    tint = Everforest.Grey1,
                                    modifier = Modifier.size(16.dp),
                                )
                            }

                            if (showRecentDeliveries) {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    snapshot.recentDeliveries.take(8).forEach { rec ->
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
                                                Box(
                                                    modifier = Modifier
                                                        .size(6.dp)
                                                        .clip(CircleShape)
                                                        .background(if (rec.ok) Everforest.Green else Everforest.Red),
                                                )
                                                Text(
                                                    text = "${rec.targetName} · ${rec.detail ?: rec.error ?: rec.title}",
                                                    fontSize = 11.sp,
                                                    color = if (rec.ok) Everforest.Grey2 else Everforest.Red,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Text(
                                                text = formatDeliveryClock(rec.ts),
                                                fontSize = 10.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = Everforest.CommentGrey,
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
    }

    if (showAddChannelDialog) {
        NotificationChannelEditorDialog(
            initial = editingChannel,
            saveError = state.errorText,
            saving = state.saving,
            onDismiss = {
                showAddChannelDialog = false
                editingChannel = null
            },
            onSave = { input ->
                onUpsertChannel(input) {
                    showAddChannelDialog = false
                    editingChannel = null
                }
            },
        )
    }

    confirmingRemoveChannel?.let { target ->
        ModalEscapeEffect(onDismiss = { confirmingRemoveChannel = null })
        AlertDialog(
            onDismissRequest = { confirmingRemoveChannel = null },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            title = {
                Text(
                    text = "移除推送通道？",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = "将从当前 Lework Hub 主机移除「${target.name}」（${channelTypeDisplayName(target.type)}）。不会影响本机系统通知、其他通道或历史会话。",
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmingRemoveChannel = null
                        onRemoveChannel(target.id)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.BgRed,
                        contentColor = Everforest.Red,
                    ),
                    modifier = Modifier.testTag("notif_confirm_remove_channel_btn"),
                ) {
                    Text("确认移除")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRemoveChannel = null }) {
                    Text("取消", color = Everforest.Grey1)
                }
            },
        )
    }
}

@Composable
private fun DelayPresetRow(
    label: String,
    optionsSec: List<Int>,
    selectedSec: Int,
    enabled: Boolean,
    tagPrefix: String,
    onSelectSec: (Int) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            color = Everforest.Grey2,
            modifier = Modifier.weight(1f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            optionsSec.forEach { sec ->
                val isSelected = selectedSec == sec
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isSelected) Everforest.BgGreen else Everforest.Bg0,
                    border = BorderStroke(
                        1.dp,
                        if (isSelected) Everforest.Green.copy(alpha = 0.5f) else Everforest.Bg3,
                    ),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = enabled) { onSelectSec(sec) }
                        .testTag("$tagPrefix$sec"),
                ) {
                    Text(
                        text = if (sec == 0) "立即" else "${sec}s",
                        fontSize = 10.5.sp,
                        color = if (isSelected) Everforest.Green else Everforest.Grey1,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun NotificationChannelRow(
    channel: NotificationChannelSummary,
    busy: Boolean,
    isTesting: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onRequestRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("notif_channel_row_${channel.id}"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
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
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (channel.enabled) Everforest.Green else Everforest.Grey0),
                    )
                    Text(
                        text = channel.name,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Everforest.Bg2,
                    ) {
                        Text(
                            text = channelTypeDisplayName(channel.type),
                            fontSize = 10.sp,
                            color = Everforest.Grey2,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Switch(
                    checked = channel.enabled,
                    enabled = !busy,
                    onCheckedChange = onToggleEnabled,
                    colors = notificationSwitchColors(),
                    modifier = Modifier.testTag("notif_channel_switch_${channel.id}"),
                )
            }

            Text(
                text = channel.endpointPreview.ifBlank { "已配置凭证" },
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                color = Everforest.CommentGrey,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            channel.lastDelivery?.let { last ->
                Text(
                    text = if (last.ok) {
                        "最近发送成功 · ${last.detail ?: formatDeliveryClock(last.ts)}"
                    } else {
                        "最近发送失败 · ${last.error ?: "未知错误"}"
                    },
                    fontSize = 10.5.sp,
                    color = if (last.ok) Everforest.Green else Everforest.Red,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isTesting) "测试中…" else "发送测试",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (busy) Everforest.Grey0 else Everforest.Green,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .clickable(enabled = !busy) { onTest() }
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                        .testTag("notif_channel_test_${channel.id}"),
                )
                IconButton(
                    onClick = onEdit,
                    enabled = !busy,
                    modifier = Modifier
                        .size(26.dp)
                        .testTag("notif_channel_edit_${channel.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "编辑推送通道",
                        tint = Everforest.Grey1,
                        modifier = Modifier.size(14.dp),
                    )
                }
                IconButton(
                    onClick = onRequestRemove,
                    enabled = !busy,
                    modifier = Modifier
                        .size(26.dp)
                        .testTag("notif_channel_remove_${channel.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "移除推送通道",
                        tint = Everforest.Red,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NotificationChannelEditorDialog(
    initial: NotificationChannelSummary?,
    saveError: String?,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (NotificationChannelInput) -> Unit,
) {
    val isEdit = initial != null
    var selectedType by remember(initial?.id) {
        mutableStateOf(initial?.type ?: NotificationChannelType.FEISHU)
    }
    var name by remember(initial?.id) {
        mutableStateOf(initial?.name ?: channelTypeDefaultName(NotificationChannelType.FEISHU))
    }
    var nameUserEdited by remember(initial?.id) { mutableStateOf(isEdit) }
    var url by remember(initial?.id) { mutableStateOf(initial?.url.orEmpty()) }
    var secret by remember(initial?.id) { mutableStateOf("") }
    var botToken by remember(initial?.id) { mutableStateOf("") }
    var chatId by remember(initial?.id) { mutableStateOf(initial?.chatId.orEmpty()) }
    var apiBaseUrl by remember(initial?.id) { mutableStateOf(initial?.apiBaseUrl.orEmpty()) }
    var showTelegramAdvanced by remember(initial?.id) { mutableStateOf(!initial?.apiBaseUrl.isNullOrBlank()) }
    var submitted by remember(initial?.id) { mutableStateOf(false) }
    var validationError by remember(initial?.id) { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }

    ModalEscapeEffect(onDismiss = onDismiss)
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
            modifier = Modifier
                .widthIn(min = 320.dp, max = 500.dp)
                .fillMaxWidth(0.92f)
                .dialogEscapeDismiss(onDismiss)
                .testTag("notif_channel_editor_dialog"),
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 18.dp, vertical = 16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isEdit) "编辑推送通道" else "添加推送通道",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭",
                            tint = Everforest.Grey1,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                // Channel type selector (locked when editing an existing channel)
                if (!isEdit) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        NotificationChannelType.entries.forEach { chType ->
                            val active = selectedType == chType
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (active) Everforest.BgGreen else Everforest.Bg0,
                                border = BorderStroke(
                                    1.dp,
                                    if (active) Everforest.Green.copy(alpha = 0.6f) else Everforest.Bg3,
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        if (selectedType != chType) {
                                            url = ""
                                            secret = ""
                                            botToken = ""
                                            chatId = ""
                                            apiBaseUrl = ""
                                        }
                                        selectedType = chType
                                        validationError = null
                                        if (!nameUserEdited) {
                                            name = channelTypeDefaultName(chType)
                                        }
                                    }
                                    .testTag("notif_type_chip_${chType.name.lowercase()}"),
                            ) {
                                Text(
                                    text = channelTypeDisplayName(chType),
                                    fontSize = 11.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) Everforest.Green else Everforest.Grey2,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }

                Text(
                    text = channelTypeHint(selectedType) + "提醒可能包含会话标题、审批摘要或报错信息，请只发给可信的接收方。",
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = Everforest.CommentGrey,
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        nameUserEdited = true
                        validationError = null
                    },
                    label = { Text("通道名称", fontSize = 12.sp) },
                    singleLine = true,
                    colors = notificationFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .testTag("notif_input_channel_name"),
                )

                if (selectedType == NotificationChannelType.TELEGRAM) {
                    OutlinedTextField(
                        value = botToken,
                        onValueChange = {
                            botToken = it
                            validationError = null
                        },
                        label = { Text("Bot Token", fontSize = 12.sp) },
                        placeholder = {
                            Text(
                                text = if (initial?.hasBotToken == true) "已安全保存，留空保持不变" else "例如 123456:ABC-DEF...",
                                fontSize = 12.sp,
                                color = Everforest.CommentGrey,
                            )
                        },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = notificationFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("notif_input_telegram_token"),
                    )
                    OutlinedTextField(
                        value = chatId,
                        onValueChange = {
                            chatId = it
                            validationError = null
                        },
                        label = { Text("Chat ID", fontSize = 12.sp) },
                        placeholder = { Text("个人或群组 Chat ID", fontSize = 12.sp, color = Everforest.CommentGrey) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        colors = notificationFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("notif_input_telegram_chat_id"),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { showTelegramAdvanced = !showTelegramAdvanced }
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("高级选项（自定义 API 地址）", fontSize = 11.sp, color = Everforest.CommentGrey)
                        Icon(
                            imageVector = if (showTelegramAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = Everforest.CommentGrey,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    if (showTelegramAdvanced) {
                        OutlinedTextField(
                            value = apiBaseUrl,
                            onValueChange = {
                                apiBaseUrl = it
                                validationError = null
                            },
                            label = { Text("Telegram API 地址（可选）", fontSize = 12.sp) },
                            placeholder = { Text("默认 https://api.telegram.org", fontSize = 12.sp, color = Everforest.CommentGrey) },
                            singleLine = true,
                            colors = notificationFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    val urlLabel = when (selectedType) {
                        NotificationChannelType.FEISHU -> "飞书机器人 Webhook 地址"
                        NotificationChannelType.WECOM -> "企业微信机器人 Webhook 地址"
                        NotificationChannelType.BARK -> "Bark 推送地址"
                        NotificationChannelType.WEBHOOK -> "Webhook 接收地址"
                        NotificationChannelType.TELEGRAM -> "地址"
                    }
                    val urlPlaceholder = when (selectedType) {
                        NotificationChannelType.FEISHU -> "https://open.feishu.cn/open-apis/bot/v2/hook/..."
                        NotificationChannelType.WECOM -> "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=..."
                        NotificationChannelType.BARK -> "https://api.day.app/<YOUR_KEY>"
                        NotificationChannelType.WEBHOOK -> "https://example.com/lework-hook"
                        NotificationChannelType.TELEGRAM -> ""
                    }
                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            validationError = null
                        },
                        label = { Text(urlLabel, fontSize = 12.sp) },
                        placeholder = {
                            Text(if (isEdit) "留空保留原地址" else urlPlaceholder, fontSize = 11.5.sp, color = Everforest.CommentGrey)
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        colors = notificationFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("notif_input_channel_url"),
                    )

                    if (selectedType == NotificationChannelType.FEISHU || selectedType == NotificationChannelType.WEBHOOK) {
                        OutlinedTextField(
                            value = secret,
                            onValueChange = {
                                secret = it
                                validationError = null
                            },
                            label = {
                                Text(
                                    if (selectedType == NotificationChannelType.FEISHU) {
                                        "签名校验密钥（可选）"
                                    } else {
                                        "HMAC-SHA256 签名密钥（可选）"
                                    },
                                    fontSize = 12.sp,
                                )
                            },
                            placeholder = {
                                Text(
                                    text = if (initial?.hasSecret == true) "已安全保存，留空保持不变" else "留空则不启用签名",
                                    fontSize = 12.sp,
                                    color = Everforest.CommentGrey,
                                )
                            },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            colors = notificationFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("notif_input_channel_secret"),
                        )
                    }
                }

                (validationError ?: saveError?.takeIf { submitted })?.let { err ->
                    Text(
                        text = err,
                        fontSize = 11.5.sp,
                        color = Everforest.Red,
                        modifier = Modifier.testTag("notif_channel_validation_error"),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, enabled = !saving) {
                        Text("取消", color = Everforest.Grey1)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = !saving,
                        onClick = {
                            val cleanName = name.trim()
                            if (cleanName.isEmpty()) {
                                validationError = "请填写通道名称"
                                return@Button
                            }
                            if (selectedType == NotificationChannelType.TELEGRAM) {
                                val hasExistingToken = initial?.hasBotToken == true
                                if (hasExistingToken && botToken.isBlank() && apiBaseUrl.trim() != initial?.apiBaseUrl.orEmpty()) {
                                    validationError = "更改 Telegram API 地址时请重新填写 Bot Token"
                                    return@Button
                                }
                                if (botToken.trim().isEmpty() && !hasExistingToken) {
                                    validationError = "请填写 Telegram Bot Token"
                                    return@Button
                                }
                                if (chatId.trim().isEmpty()) {
                                    validationError = "请填写 Telegram Chat ID"
                                    return@Button
                                }
                            } else {
                                val cleanUrl = url.trim()
                                if (!(isEdit && cleanUrl.isBlank()) && !cleanUrl.startsWith("http://", ignoreCase = true) &&
                                    !cleanUrl.startsWith("https://", ignoreCase = true)
                                ) {
                                    validationError = "请填写以 http:// 或 https:// 开头的有效地址"
                                    return@Button
                                }
                            }
                            submitted = true
                            onSave(
                                NotificationChannelInput(
                                    id = initial?.id,
                                    name = cleanName,
                                    type = selectedType,
                                    enabled = initial?.enabled ?: true,
                                    events = initial?.events,
                                    url = url.trim().takeIf { it.isNotEmpty() },
                                    secret = secret.trim().takeIf { it.isNotEmpty() },
                                    botToken = botToken.trim().takeIf { it.isNotEmpty() },
                                    chatId = chatId.trim().takeIf { it.isNotEmpty() },
                                    apiBaseUrl = apiBaseUrl.trim().takeIf { selectedType == NotificationChannelType.TELEGRAM },
                                ),
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.BgGreen,
                            contentColor = Everforest.Green,
                        ),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.testTag("notif_btn_save_channel"),
                    ) {
                        Text(if (saving) "保存中…" else "保存通道")
                    }
                }
            }
        }
    }
}

@Composable
private fun notificationSwitchColors(): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = Everforest.Bg0,
    checkedTrackColor = Everforest.Green,
    uncheckedThumbColor = Everforest.Grey1,
    uncheckedTrackColor = Everforest.Bg2,
    uncheckedBorderColor = Everforest.Bg3,
)

@Composable
private fun notificationFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Everforest.Fg,
    unfocusedTextColor = Everforest.Fg,
    focusedBorderColor = Everforest.Green,
    unfocusedBorderColor = Everforest.Bg3,
    focusedLabelColor = Everforest.Green,
    unfocusedLabelColor = Everforest.Grey1,
    cursorColor = Everforest.Green,
)
