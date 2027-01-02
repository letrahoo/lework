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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.platform.appVersionLabel
import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.inspectClientDiagnostics
import dev.lework.protocol.BrowserCustomProviderInput
import dev.lework.protocol.HubUpdateApplyMode
import dev.lework.store.*
import kotlinx.coroutines.delay

@Composable
internal fun MobileDrawerActions(
    state: ConsoleUiState,
    onSettings: () -> Unit,
    onUsage: () -> Unit,
    onAutomations: () -> Unit,
    onNotifications: () -> Unit = {},
    onRefresh: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val update = state.appUpdate.hasVisibleBanner || state.appUpdate.installing ||
            state.activeHubUpdateState.status?.hasUpdate == true
        DrawerAction("设置", "drawer_btn_settings", Icons.Rounded.Settings, onSettings, dot = update)
        if (!state.isFamilyMemberRole) {
            DrawerAction("用量", "drawer_btn_usage", Icons.Rounded.QueryStats, onUsage)
        }
        if (!state.isFamilyMemberRole || "client.attention.v1" in state.hubCapabilities) {
            DrawerAction("通知", "drawer_btn_notifications", Icons.Rounded.Notifications, onNotifications)
        }
        if (!state.isFamilyMemberRole || state.automationSupported) {
            val badges = remember(state.connectedHosts, state.automations, state.automationInboxCount, state.automationRunningCount) {
                resolveAggregatedAutomationBadges(state)
            }
            DrawerAction(
                "定时", "drawer_btn_automations", Icons.Rounded.Schedule, onAutomations,
                count = badges.totalInboxCount,
                dot = badges.totalRunningCount > 0,
            )
        }
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onRefresh, enabled = !state.sessionsRefreshing, modifier = Modifier.size(48.dp).testTag("drawer_btn_refresh")) {
            if (state.sessionsRefreshing) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Everforest.Green, strokeWidth = 2.dp)
            } else {
                Icon(Icons.Rounded.Refresh, "刷新会话列表", tint = Everforest.Fg, modifier = Modifier.size(19.dp))
            }
        }
    }
}

@Composable
private fun DrawerAction(
    label: String,
    tag: String,
    icon: ImageVector,
    onClick: () -> Unit,
    count: Int = 0,
    dot: Boolean = false,
) {
    Row(
        Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick).testTag(tag).padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box {
            Icon(icon, null, tint = Everforest.Fg, modifier = Modifier.size(18.dp))
            if (dot && count == 0) {
                Box(Modifier.align(Alignment.TopEnd).offset(2.dp, (-2).dp).size(6.dp).background(Everforest.Green, CircleShape))
            }
        }
        Text(label, color = Everforest.Fg, fontSize = 13.sp, maxLines = 1)
        if (count > 0) {
            Text(if (count > 99) "99+" else count.toString(), color = Everforest.BoldGold, fontSize = 12.sp)
        }
    }
}

@Composable
internal fun MobileSettingsDialog(
    state: ConsoleUiState,
    mobileAccounts: MobileAccounts?,
    onLogoutTsnet: () -> Unit,
    isDrawerVisible: Boolean,
    onDismiss: () -> Unit,
    onPairAnotherHost: () -> Unit,
    onLogout: () -> Unit,
    onOpenAppUpdate: () -> Unit,
    onCheckAppUpdate: () -> Unit,
    onCheckHubUpdate: () -> Unit,
    onApplyHubUpdate: (mode: HubUpdateApplyMode, forceWhenBusy: Boolean) -> Unit,
    onCancelHubUpdate: () -> Unit,
    onToggleHubAutoUpdate: (enabled: Boolean) -> Unit,
    onSelectThemeMode: (ConsoleThemeMode) -> Unit,
    onToggleAutoDetectClipboardShare: (Boolean) -> Unit = {},
    onRefreshBrowser: () -> Unit,
    onSelectBrowser: (enabled: Boolean, providerId: String?) -> Unit,
    onUpsertCustomBrowser: (BrowserCustomProviderInput, onSuccess: () -> Unit) -> Unit,
    onRemoveCustomBrowser: (providerId: String) -> Unit,
    onClearBrowserFeedback: () -> Unit,
) {
    var confirmingLogout by remember { mutableStateOf(false) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }
    var showMobileHubUpdateDialog by remember { mutableStateOf(false) }
    var showMobileBrowserDialog by remember { mutableStateOf(false) }
    var mobileDiagCopyCount by remember { mutableIntStateOf(0) }
    var copiedMobileDiag by remember { mutableStateOf(false) }
    var pendingManualUpdateCheckFromSeq by remember { mutableStateOf<Int?>(null) }
    var showInlineUpToDate by remember { mutableStateOf(false) }
    var showInlineUpdateError by remember { mutableStateOf(false) }
    val mobileDiagnostics = remember { inspectClientDiagnostics() }
    val hubCapabilityHint = remember(state.hubCapabilities, state.viewerRole) {
        evaluateHubCapabilityHint(state.hubCapabilities, state.viewerRole)
    }
    LaunchedEffect(mobileDiagCopyCount) {
        if (mobileDiagCopyCount > 0) {
            copiedMobileDiag = true
            delay(1_600L)
            copiedMobileDiag = false
        }
    }
    val latestDrawerVisible by rememberUpdatedState(isDrawerVisible)
    val latestOpenAppUpdate by rememberUpdatedState(onOpenAppUpdate)
    LaunchedEffect(
        pendingManualUpdateCheckFromSeq,
        state.appUpdate.checking,
        state.appUpdate.manualCheckSeq,
        state.appUpdate.hasUpdate,
        state.appUpdate.latestRelease,
        state.appUpdate.checkError,
    ) {
        val startSeq = pendingManualUpdateCheckFromSeq ?: return@LaunchedEffect
        if (state.appUpdate.checking || state.appUpdate.manualCheckSeq <= startSeq) {
            return@LaunchedEffect
        }
        pendingManualUpdateCheckFromSeq = null
        when {
            state.appUpdate.hasUpdate && state.appUpdate.latestRelease != null -> {
                showInlineUpToDate = false
                showInlineUpdateError = false
                if (latestDrawerVisible) {
                    latestOpenAppUpdate()
                }
            }
            state.appUpdate.checkError != null -> {
                showInlineUpToDate = false
                showInlineUpdateError = true
            }
            else -> {
                showInlineUpToDate = true
                showInlineUpdateError = false
            }
        }
    }

    ModalEscapeEffect(onDismiss = onDismiss)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(14.dp).widthIn(max = 420.dp).fillMaxWidth().heightIn(max = 640.dp)
                .dialogEscapeDismiss(onDismiss = onDismiss).testTag("mobile_settings_dialog"),
            shape = RoundedCornerShape(20.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("设置", color = Everforest.Fg, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    IconButton(onDismiss, Modifier.testTag("mobile_settings_close_btn")) {
                        Icon(Icons.Rounded.Close, "关闭设置", tint = Everforest.Fg, modifier = Modifier.size(21.dp))
                    }
                }
                HorizontalDivider(color = Everforest.Bg3)
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val showConnectedHostSection = state.hasEnteredWorkspace && state.hub != null
                    if (mobileAccounts != null) {
                        MobileAccountSettings(state, mobileAccounts, onLogoutTsnet)
                    }
                    if (showConnectedHostSection) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            SettingsHeading("Lework Hub 主机", Modifier.weight(1f))
                            TextButton(
                                onClick = onPairAnotherHost,
                                modifier = Modifier.testTag("settings_btn_pair_another"),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) {
                                Text("＋ 连接其他", color = Everforest.BoldGold, fontSize = 13.sp)
                            }
                        }
                        SettingsGroup {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                Text(
                                    state.activeHostDisplayName,
                                    color = Everforest.Fg,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 15.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val version = state.hub?.version?.let { formatHubVersionBadge(it) ?: it }
                                val online = state.engines.count { it.status.ready }
                                Text(
                                    listOfNotNull(version, "${online} 个引擎在线").joinToString(" · "),
                                    fontSize = 12.sp, color = Everforest.Grey1,
                                )
                                state.hubFingerprint?.let {
                                    Text("主机指纹 $it", fontSize = 12.sp, color = Everforest.Grey1)
                                }
                            }
                            if (state.activeHubSupportsSelfUpdate) {
                                HorizontalDivider(color = Everforest.Bg2)
                                SettingsAction("主机更新", "drawer_hub_update_btn", Icons.Rounded.SystemUpdateAlt, {
                                    showMobileHubUpdateDialog = true
                                }) { HubUpdateInlineBadge(state.activeHubUpdateState) }
                            }
                            if (state.activeHubSupportsBrowser) {
                                HorizontalDivider(color = Everforest.Bg2)
                                SettingsAction("浏览器", "drawer_browser_btn", Icons.Rounded.Language, {
                                    showMobileBrowserDialog = true
                                }) {
                                    val enabled = state.activeBrowserState?.enabled == true && state.hasReadyBrowserProvider
                                    Text(if (enabled) "已开启" else "未开启", color = if (enabled) Everforest.Green else Everforest.Grey1, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                    SettingsHeading("外观主题")
                    ThemeModeSelector(state.themeMode, onSelectThemeMode, compact = true)
                    SettingsHeading("客户端")
                    SettingsGroup {
                        val update = state.appUpdate
                        val latest = update.latestRelease
                        if (update.hasUpdate && latest != null) {
                            SettingsAction("新版本 ${latest.tagName}", "drawer_update_pill", Icons.Rounded.SystemUpdateAlt, onOpenAppUpdate) {
                                if (update.installing) {
                                    val pct = formatInstallProgressPercent(update.installProgressFraction)
                                    Text(pct?.let { "下载中 $it" } ?: "下载中…", color = Everforest.Green, fontSize = 13.sp)
                                }
                            }
                        } else {
                            val error = update.checkError?.takeIf { showInlineUpdateError && !update.checking }
                            val title = when {
                                update.checking -> "检查中…"
                                error != null -> "重试"
                                showInlineUpToDate && update.checkError == null -> "已是最新"
                                else -> "检查更新"
                            }
                            SettingsAction(title, "drawer_check_update_btn", Icons.Rounded.SystemUpdateAlt, {
                                pendingManualUpdateCheckFromSeq = update.manualCheckSeq
                                showInlineUpToDate = false
                                showInlineUpdateError = false
                                onCheckAppUpdate()
                            }, enabled = !update.checking) {
                                if (update.checking) {
                                    CircularProgressIndicator(Modifier.size(16.dp), color = Everforest.Green, strokeWidth = 2.dp)
                                }
                            }
                            if (error != null) {
                                Text(
                                    error, color = Everforest.Red, fontSize = 13.sp,
                                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp).testTag("drawer_update_error"),
                                )
                            }
                        }
                        HorizontalDivider(color = Everforest.Bg2)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 54.dp)
                                .clickable(role = Role.Switch) {
                                    onToggleAutoDetectClipboardShare(!state.autoDetectClipboardShare)
                                }
                                .testTag("drawer_clipboard_share_toggle")
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(Icons.Rounded.ContentPaste, null, tint = Everforest.Green, modifier = Modifier.size(19.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("自动识别剪贴板分享链接", color = Everforest.Fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    "回到 App 时检测有效分享链接并弹窗提示",
                                    color = Everforest.Grey1,
                                    fontSize = 11.5.sp,
                                    lineHeight = 15.sp,
                                )
                            }
                            Switch(
                                checked = state.autoDetectClipboardShare,
                                onCheckedChange = null,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Everforest.BgDim,
                                    checkedTrackColor = Everforest.Green,
                                    uncheckedThumbColor = Everforest.Grey1,
                                    uncheckedTrackColor = Everforest.Bg2,
                                    uncheckedBorderColor = Everforest.Bg3,
                                ),
                            )
                        }
                        HorizontalDivider(color = Everforest.Bg2)
                        SettingsAction("版本与诊断", "drawer_diagnostics_btn", Icons.Rounded.Info, {
                            showDiagnosticsDialog = true
                        }) { Text(appVersionLabel(), fontSize = 12.sp, color = Everforest.Grey1) }
                    }
                    if (showConnectedHostSection) {
                        TextButton(
                            onClick = { confirmingLogout = true },
                            modifier = Modifier.fillMaxWidth().testTag("drawer_btn_logout"),
                        ) {
                            Text("断开连接", color = Everforest.Red, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }

    if (showMobileHubUpdateDialog) {
        state.hub?.let { activeHub ->
            MobileHubUpdateDialog(
                hostDisplayName = state.activeHostDisplayName,
                hubVersion = activeHub.version,
                uiState = state.activeHubUpdateState,
                onDismiss = { showMobileHubUpdateDialog = false },
                onCheckUpdate = onCheckHubUpdate,
                onApplyUpdate = onApplyHubUpdate,
                onCancelUpdate = onCancelHubUpdate,
                onToggleAutoUpdate = onToggleHubAutoUpdate,
            )
        }
    }

    if (showMobileBrowserDialog) {
        MobileBrowserSettingsDialog(
            state = state,
            onDismiss = {
                onClearBrowserFeedback()
                showMobileBrowserDialog = false
            },
            onRefresh = onRefreshBrowser,
            onSelect = onSelectBrowser,
            onUpsertCustom = onUpsertCustomBrowser,
            onRemoveCustom = onRemoveCustomBrowser,
            onClearFeedback = onClearBrowserFeedback,
        )
    }

    if (showDiagnosticsDialog) {
        ModalEscapeEffect(onDismiss = { showDiagnosticsDialog = false })
        AlertDialog(
            onDismissRequest = { showDiagnosticsDialog = false },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            modifier = Modifier.testTag("mobile_diagnostics_dialog"),
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("版本与诊断摘要", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg2,
                    ) {
                        Text(
                            text = buildChannelLabelZh(mobileDiagnostics.buildChannel),
                            fontSize = 10.sp,
                            color = Everforest.BoldGold,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.5.dp),
                        )
                    }
                }
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "客户端：${mobileDiagnostics.appVersion}",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Fg,
                    )
                    if (mobileDiagnostics.signingSummary.isNotBlank()) {
                        Text(
                            text = "签名：${mobileDiagnostics.signingSummary}",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Grey2,
                        )
                    }
                    state.hub?.let { activeHub ->
                        val hubVer = formatHubVersionBadge(activeHub.version) ?: activeHub.version
                        Text(
                            text = "当前主机：${state.activeHostDisplayName} $hubVer（协议 v${state.hubProtocolVersion}）",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Grey2,
                        )
                    }
                    if (hubCapabilityHint != null) {
                        Text(
                            text = hubCapabilityHint.summaryZh,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = Everforest.BoldGold,
                        )
                    }
                    if (state.connectedClients.isNotEmpty()) {
                        Text(
                            text = "当前主机活跃客户端（${state.connectedClients.size}）：",
                            fontSize = 11.sp,
                            color = Everforest.CommentGrey,
                        )
                        for (c in state.connectedClients.take(4)) {
                            Text(
                                text = "· ${c.name} [${c.platform}] v${c.version} · ${c.channel}",
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.Grey1,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val report = formatClientDiagnosticReport(
                            diagnostics = mobileDiagnostics,
                            state = state,
                            channelLabel = connectionChannelLabel(state.discoveredBaseUrl, state.tsnetStatus),
                        )
                        if (copyTextToClipboard(report)) {
                            mobileDiagCopyCount++
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.Green,
                        contentColor = Everforest.Bg0,
                    ),
                    modifier = Modifier.testTag("mobile_btn_copy_diagnostic_summary"),
                ) {
                    Text(if (copiedMobileDiag) "已复制" else "复制诊断摘要")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiagnosticsDialog = false }) {
                    Text("关闭", color = Everforest.Grey1)
                }
            },
        )
    }

    if (confirmingLogout) {
        ModalEscapeEffect(onDismiss = { confirmingLogout = false })
        AlertDialog(
            onDismissRequest = { confirmingLogout = false },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            title = { Text("确认断开当前主机连接？", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "断开后将退出当前连接，主机上的历史会话和项目文件均不受影响。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmingLogout = false
                        onDismiss()
                        onLogout()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.Red,
                        contentColor = Everforest.BgDim,
                    ),
                    modifier = Modifier.testTag("drawer_confirm_logout_btn"),
                ) {
                    Text("确认断开", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingLogout = false }) {
                    Text("取消", color = Everforest.Grey1)
                }
            },
        )
    }

}

@Composable
internal fun SettingsHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(start = 3.dp, top = 4.dp), color = Everforest.Grey2, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    Surface(color = Everforest.Bg0, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
        Column(content = content)
    }
}

@Composable
private fun SettingsAction(
    title: String,
    tag: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    detail: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 50.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, tint = Everforest.Green, modifier = Modifier.size(19.dp))
        Text(title, Modifier.weight(1f), color = Everforest.Fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        detail()
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = Everforest.Grey1, modifier = Modifier.size(18.dp))
    }
}
