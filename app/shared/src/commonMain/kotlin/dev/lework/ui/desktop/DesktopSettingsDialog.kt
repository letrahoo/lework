package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Terminal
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
import dev.lework.platform.GlobalCliInstallStatus
import dev.lework.platform.PairedHost
import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.inspectClientDiagnostics
import dev.lework.platform.inspectGlobalCliStatus
import dev.lework.platform.installGlobalCliCommand
import dev.lework.platform.runtimeLogFilePath
import dev.lework.platform.uninstallGlobalCliCommand
import dev.lework.protocol.BrowserCustomProviderInput
import dev.lework.protocol.HubUpdateApplyMode
import dev.lework.protocol.NotificationChannelInput
import dev.lework.protocol.NotificationSettingsPatch
import dev.lework.store.ConnectionStatus
import dev.lework.ui.NotificationSettingsSection
import dev.lework.protocol.ProviderConfigInput
import dev.lework.store.SidebarGroupingMode
import dev.lework.store.ConsoleUiState
import dev.lework.store.workspaceOwnerId
import dev.lework.store.HostConnectionPhase
import dev.lework.store.buildChannelLabelZh
import dev.lework.store.evaluateHubCapabilityHint
import dev.lework.store.formatClientDiagnosticReport
import dev.lework.store.formatHubVersionBadge
import dev.lework.ui.BrowserSettingsSection
import dev.lework.ui.ConsoleThemeMode
import dev.lework.ui.DesktopAppUpdateSection
import dev.lework.ui.EngineGlyphIcon
import dev.lework.ui.Everforest
import dev.lework.ui.HubSelfUpdateCard
import dev.lework.ui.HubUpdateInlineBadge
import dev.lework.ui.ModalEscapeEffect
import dev.lework.ui.RenameHostDialog
import dev.lework.ui.connectionChannelLabel
import dev.lework.ui.shortEngineLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun DesktopSettingsDialog(
    state: ConsoleUiState,
    onDismiss: () -> Unit,
    onSwitchHost: (String) -> Unit,
    onRenameHost: (hubId: String, newName: String) -> Unit = { _, _ -> },
    onRemoveHost: (String) -> Unit,
    onPairAnotherHost: () -> Unit,
    onRefreshProviders: (String, String?) -> Unit = { _, _ -> },
    onProbeProviderDraft: (String, ProviderConfigInput) -> Unit = { _, _ -> },
    onUpsertProvider: (String, ProviderConfigInput, () -> Unit) -> Unit = { _, _, _ -> },
    onRemoveProvider: (String, String) -> Unit = { _, _ -> },
    onClearProviderFeedback: (String) -> Unit = {},
    onRefreshBrowser: (String) -> Unit = {},
    onSelectBrowser: (String, Boolean, String?) -> Unit = { _, _, _ -> },
    onUpsertCustomBrowser: (String, BrowserCustomProviderInput, () -> Unit) -> Unit = { _, _, _ -> },
    onRemoveCustomBrowser: (String, String) -> Unit = { _, _ -> },
    onClearBrowserFeedback: (String) -> Unit = {},
    onCheckForUpdates: () -> Unit = {},
    onOpenAppUpdateDialog: () -> Unit = {},
    onCheckHubUpdate: (String) -> Unit = {},
    onApplyHubUpdate: (String, HubUpdateApplyMode, Boolean) -> Unit = { _, _, _ -> },
    onCancelHubUpdate: (String) -> Unit = {},
    onToggleHubAutoUpdate: (String, Boolean) -> Unit = { _, _ -> },
    onSelectThemeMode: (ConsoleThemeMode) -> Unit = {},
    sidebarExpanded: Boolean = true,
    onExpandSidebar: (Boolean) -> Unit = {},
    onSelectGrouping: (SidebarGroupingMode) -> Unit = {},
    sidebarWidth: Float = DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP,
    onSetSidebarWidth: (Float) -> Unit = {},
    onRefreshNotifications: () -> Unit = {},
    onSetLocalNotificationsEnabled: (Boolean) -> Unit = {},
    onSetNotifyFocusedOtherSession: (Boolean) -> Unit = {},
    onRequestLocalNotificationPermission: () -> Unit = {},
    onTestLocalNotification: () -> Unit = {},
    onUpdateHubNotificationSettings: (NotificationSettingsPatch) -> Unit = {},
    onUpsertHubNotificationChannel: (NotificationChannelInput, onSuccess: () -> Unit) -> Unit = { _, _ -> },
    onRemoveHubNotificationChannel: (String) -> Unit = {},
    onTestHubNotification: (channelId: String?, includeClientPush: Boolean?) -> Unit = { _, _ -> },
    autoInstallGlobalCliNonce: Int = 0,
    onLogout: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pathExportCopyCount by remember { mutableIntStateOf(0) }
    var copiedPathExport by remember { mutableStateOf(false) }
    var cliStatus by remember { mutableStateOf(inspectGlobalCliStatus()) }
    var cliBusy by remember { mutableStateOf(false) }
    var cliFeedback by remember { mutableStateOf<String?>(null) }
    var cliFeedbackIsError by remember { mutableStateOf(false) }

    LaunchedEffect(pathExportCopyCount) {
        if (pathExportCopyCount > 0) {
            copiedPathExport = true
            delay(1_600L)
            copiedPathExport = false
        }
    }

    fun triggerGlobalCliInstall() {
        if (cliBusy) return
        cliBusy = true
        cliFeedback = null
        cliFeedbackIsError = false
        copiedPathExport = false
        scope.launch {
            val result = installGlobalCliCommand()
            result.onSuccess { next ->
                cliStatus = next
                cliFeedback = next.detail ?: "已注册全局 lework 命令"
                cliFeedbackIsError = false
            }.onFailure { err ->
                cliStatus = inspectGlobalCliStatus()
                cliFeedback = err.message ?: "注册全局 lework 命令失败"
                cliFeedbackIsError = true
            }
            cliBusy = false
        }
    }

    fun triggerGlobalCliUninstall() {
        if (cliBusy) return
        cliBusy = true
        cliFeedback = null
        cliFeedbackIsError = false
        copiedPathExport = false
        scope.launch {
            val result = uninstallGlobalCliCommand()
            result.onSuccess { next ->
                cliStatus = next
                cliFeedback = "已移除全局 lework 命令链接"
                cliFeedbackIsError = false
            }.onFailure { err ->
                cliStatus = inspectGlobalCliStatus()
                cliFeedback = err.message ?: "移除全局 lework 命令失败"
                cliFeedbackIsError = true
            }
            cliBusy = false
        }
    }

    LaunchedEffect(autoInstallGlobalCliNonce) {
        if (autoInstallGlobalCliNonce > 0 && cliStatus.supported) {
            triggerGlobalCliInstall()
        }
    }

    val hosts = state.settingsHosts()
    DesktopSettingsFrame(
        hosts = hosts,
        workspaceHostId = state.workspaceOwnerId,
        onPairAnotherHost = {
            onDismiss()
            onPairAnotherHost()
        },
        showPairAnotherHost = state.hasEnteredWorkspace,
        cliSupported = cliStatus.supported,
        cliRequest = autoInstallGlobalCliNonce,
        updateAvailable = state.appUpdate.hasUpdate || state.appUpdate.installing,
        onDismiss = onDismiss,
    ) { destination, query, navigate ->
        when (destination.page) {
            SettingsPage.GENERAL -> GeneralSettings(
                state, sidebarExpanded, onExpandSidebar, onSelectGrouping, sidebarWidth, onSetSidebarWidth, navigate,
            )
            SettingsPage.APPEARANCE -> AppearanceSettings(state.themeMode, onSelectThemeMode)
            SettingsPage.NOTIFICATIONS -> key(state.workspaceOwnerId) {
                LaunchedEffect(state.connectionStatus, state.notificationCenter.hubSupported) {
                    onRefreshNotifications()
                }
                NotificationSettingsSection(
                    state = state.notificationCenter,
                    hostDisplayName = state.activeHostDisplayName,
                    isConnected = state.connectionStatus == ConnectionStatus.CONNECTED,
                    onRefresh = onRefreshNotifications,
                    onSetLocalEnabled = onSetLocalNotificationsEnabled,
                    onSetNotifyFocusedOther = onSetNotifyFocusedOtherSession,
                    onRequestLocalPermission = onRequestLocalNotificationPermission,
                    onTestLocalNotification = onTestLocalNotification,
                    onUpdateHubSettings = onUpdateHubNotificationSettings,
                    onUpsertChannel = onUpsertHubNotificationChannel,
                    onRemoveChannel = onRemoveHubNotificationChannel,
                    onTestHubNotification = onTestHubNotification,
                )
            }
            SettingsPage.SHORTCUTS -> ShortcutSettings(query)
            SettingsPage.HOSTS, SettingsPage.PROVIDERS, SettingsPage.BROWSER, SettingsPage.HUB_UPDATES -> {
                val id = requireNotNull(destination.hostId)
                val target = state.forSettingsHost(id)
                when (destination.page) {
                    SettingsPage.HOSTS -> {
                        val host = hosts.first { it.id == id }
                        val isWorkspaceHost = state.hub != null &&
                            !state.oauthEnabled &&
                            id == state.workspaceOwnerId &&
                            (state.hasEnteredWorkspace || !state.canReturnToWorkspace || host.phase == HostConnectionPhase.CONNECTED)
                        HostSettings(
                            state = target,
                            host = host,
                            isWorkspaceHost = isWorkspaceHost,
                            onDismiss = onDismiss,
                            onSwitchHost = onSwitchHost,
                            onRenameHost = onRenameHost,
                            onRemoveHost = onRemoveHost,
                            onLogout = onLogout,
                        )
                    }
                    SettingsPage.PROVIDERS -> DesktopProvidersSection(
                        state = target,
                        onRefreshProviders = { onRefreshProviders(id, it) },
                        onProbeDraft = { onProbeProviderDraft(id, it) },
                        onUpsertProvider = { input, done -> onUpsertProvider(id, input, done) },
                        onRemoveProvider = { onRemoveProvider(id, it) },
                        onClearFeedback = { onClearProviderFeedback(id) },
                    )
                    SettingsPage.BROWSER -> BrowserSettingsSection(
                        state = target,
                        onRefresh = { onRefreshBrowser(id) },
                        onSelect = { enabled, tool -> onSelectBrowser(id, enabled, tool) },
                        onUpsertCustom = { input, done -> onUpsertCustomBrowser(id, input, done) },
                        onRemoveCustom = { onRemoveCustomBrowser(id, it) },
                        onClearFeedback = { onClearBrowserFeedback(id) },
                    )
                    SettingsPage.HUB_UPDATES -> HubSelfUpdateCard(
                        hostDisplayName = target.activeHostDisplayName,
                        hubVersion = requireNotNull(target.hub).version,
                        uiState = state.hubUpdateStateFor(id),
                        onCheckUpdate = { onCheckHubUpdate(id) },
                        onApplyUpdate = { mode, force -> onApplyHubUpdate(id, mode, force) },
                        onCancelUpdate = { onCancelHubUpdate(id) },
                        onToggleAutoUpdate = { onToggleHubAutoUpdate(id, it) },
                    )
                    else -> Unit
                }
            }
            SettingsPage.CLI -> DesktopGlobalCliSection(
                status = cliStatus,
                busy = cliBusy,
                feedback = cliFeedback,
                feedbackIsError = cliFeedbackIsError,
                copiedPathExport = copiedPathExport,
                onInstall = ::triggerGlobalCliInstall,
                onUninstall = ::triggerGlobalCliUninstall,
                onCopyPathExport = { exportLine ->
                    if (copyTextToClipboard(exportLine)) {
                        pathExportCopyCount++
                    }
                },
            )
            SettingsPage.UPDATES -> DesktopAppUpdateSection(
                updateState = state.appUpdate,
                onCheckForUpdates = onCheckForUpdates,
                onOpenUpdateDialog = onOpenAppUpdateDialog,
            )
            SettingsPage.ABOUT -> DiagnosticSettings(state)
        }
    }
}

@Composable
private fun HostSettings(
    state: ConsoleUiState,
    host: SettingsHost,
    isWorkspaceHost: Boolean,
    onDismiss: () -> Unit,
    onSwitchHost: (String) -> Unit,
    onRenameHost: (String, String) -> Unit,
    onRemoveHost: (String) -> Unit,
    onLogout: () -> Unit,
) {
    var fingerprintCopyCount by remember { mutableIntStateOf(0) }
    var copiedFingerprint by remember { mutableStateOf(false) }
    var renamingHost by remember { mutableStateOf<PairedHost?>(null) }
    var confirmingRemoveHost by remember { mutableStateOf<PairedHost?>(null) }
    var confirmingLogout by remember { mutableStateOf(false) }
    val paired = state.pairedHosts.firstOrNull { it.hubId == host.id }
    val online = host.phase == HostConnectionPhase.CONNECTED
    val disconnectLabel = if (state.connectedHosts.size > 1) "断开所有主机连接" else "断开连接"
    val onlineCount = state.engines.count { it.status.ready }
    val hubCapabilityHint = remember(state.hubCapabilities, state.viewerRole) {
        evaluateHubCapabilityHint(state.hubCapabilities, state.viewerRole)
    }

    LaunchedEffect(fingerprintCopyCount) {
        if (fingerprintCopyCount > 0) {
            copiedFingerprint = true
            delay(1_600L)
            copiedFingerprint = false
        }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                    Icon(
                        imageVector = Icons.Rounded.Computer,
                        contentDescription = null,
                        tint = if (online) Everforest.Green else Everforest.Grey1,
                        modifier = Modifier.size(17.dp),
                    )
                    Text(
                        text = host.name,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (paired != null || state.hub != null) {
                        LeworkIconActionButton(
                            icon = Icons.Rounded.Edit,
                            tooltip = "重命名主机",
                            size = 24.dp,
                            iconSize = 13.5.dp,
                            testTag = "settings_btn_rename_current_host",
                            onClick = {
                                renamingHost = paired ?: PairedHost(hubId = host.id, name = host.name)
                            },
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (online) Everforest.BgGreen else Everforest.Bg2,
                ) {
                    Text(
                        text = when (host.phase) {
                            HostConnectionPhase.CONNECTED -> "${connectionChannelLabel(state.discoveredBaseUrl, state.tsnetStatus)} · $onlineCount 个引擎就绪"
                            HostConnectionPhase.OFFLINE -> "未连接"
                            else -> "正在连接…"
                        },
                        fontSize = 11.sp,
                        color = if (online) Everforest.Green else Everforest.Grey2,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            if (paired != null && paired.name != host.name) {
                Text("默认名称：${paired.name}", fontSize = 11.sp, lineHeight = 14.sp, color = Everforest.Grey2)
            }
            val address = state.discoveredBaseUrl.ifBlank { paired?.endpoints?.firstOrNull().orEmpty() }
            if (address.isNotBlank()) {
                Text(
                    text = address,
                    lineHeight = 15.sp,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            (state.hub?.version ?: paired?.lastKnownVersion)?.let { version ->
                val hubVerBadge = formatHubVersionBadge(version) ?: version
                val clientCountPart = if (state.connectedClients.isNotEmpty()) {
                    " · ${state.connectedClients.size} 台客户端在线"
                } else {
                    ""
                }
                val versionText = if (online) "主机版本：$hubVerBadge · 协议 v${state.hubProtocolVersion}$clientCountPart"
                    else "上次连接的版本：$hubVerBadge"
                Text(
                    text = versionText,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("settings_host_version_${host.id}"),
                )
            }

            if (host.canManage && host.updates) {
                HubUpdateInlineBadge(uiState = state.hubUpdateStateFor(host.id))
            }
            if (!online) {
                Text(
                    "连接后可查看这台主机的可用服务。", fontSize = 12.sp, color = Everforest.Grey2,
                )
            }
            if (online && hubCapabilityHint != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgYellow,
                    border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_hub_upgrade_hint"),
                ) {
                    Text(
                        text = hubCapabilityHint.summaryZh,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = Everforest.BoldGold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }

            state.hubFingerprint?.let { fp ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "端到端加密指纹：$fp",
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.BoldGold,
                    )
                    Text(
                        text = if (copiedFingerprint) "已复制" else "复制指纹",
                        fontSize = 11.5.sp,
                        color = Everforest.Green,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                if (copyTextToClipboard(fp)) {
                                    fingerprintCopyCount++
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            if (online && state.engines.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (eng in state.engines) {
                        val ready = eng.status.ready
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.Bg1,
                            border = BorderStroke(1.dp, Everforest.Bg2),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                EngineGlyphIcon(
                                    engineId = eng.id,
                                    size = 13.dp,
                                    tintOverride = if (ready) null else Everforest.Grey0.copy(alpha = 0.5f),
                                )
                                Text(
                                    text = shortEngineLabel(eng.id),
                                    fontSize = 11.sp,
                                    color = if (ready) Everforest.Fg else Everforest.Grey0,
                                )
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(if (ready) Everforest.Green else Everforest.Grey0.copy(alpha = 0.55f)),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = if (online) "登录身份：${state.authUserName ?: "本人"}" else "",
            fontSize = 11.5.sp, color = Everforest.Grey2, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (isWorkspaceHost) {
            TextButton(
                onClick = { confirmingLogout = true },
                modifier = Modifier.testTag("settings_btn_logout"),
            ) {
                Text(disconnectLabel, fontSize = 12.5.sp, color = Everforest.Red)
            }
        } else {
            if (paired != null) {
                TextButton(
                    onClick = { confirmingRemoveHost = paired },
                    modifier = Modifier.testTag("settings_btn_remove_host_${host.id}"),
                ) {
                    Text("移除主机记录", color = Everforest.Red)
                }
            }
            if (online || host.phase == HostConnectionPhase.OFFLINE) {
                TextButton(
                    onClick = {
                        onDismiss()
                        onSwitchHost(host.id)
                    },
                    modifier = Modifier.testTag("settings_switch_host_${host.id}"),
                ) {
                    Text(if (online) "切换到此主机" else "连接此主机", color = Everforest.Green)
                }
            }
        }
    }

    if (isWorkspaceHost && confirmingLogout) {
        ModalEscapeEffect(onDismiss = { confirmingLogout = false })
        AlertDialog(
            onDismissRequest = { confirmingLogout = false },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            title = { Text("确认$disconnectLabel？", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "断开后将退出工作区并清空未发送的草稿。历史会话和项目文件仍保留在主机上，可随时重新连接。",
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
                    modifier = Modifier.testTag("settings_confirm_logout_btn"),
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

    val hostToRemove = confirmingRemoveHost
    if (!isWorkspaceHost && hostToRemove != null) {
        ModalEscapeEffect(onDismiss = { confirmingRemoveHost = null })
        AlertDialog(
            onDismissRequest = { confirmingRemoveHost = null },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            title = { Text("移除主机记录？", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "将移除「${hostToRemove.displayName}」的本地配对记录与访问凭证，主机上的历史会话与项目文件会保留。下次连接需重新配对。",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmingRemoveHost = null
                        onRemoveHost(hostToRemove.hubId)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.Red,
                        contentColor = Everforest.BgDim,
                    ),
                    modifier = Modifier.testTag("settings_confirm_remove_host_btn"),
                ) {
                    Text("确认移除", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRemoveHost = null }) {
                    Text("取消", color = Everforest.Grey1)
                }
            },
        )
    }

    val targetHost = renamingHost
    if (targetHost != null) {
        RenameHostDialog(
            host = targetHost,
            onDismiss = { renamingHost = null },
            onConfirm = { nextName ->
                renamingHost = null
                onRenameHost(targetHost.hubId, nextName)
            },
        )
    }
}

@Composable
private fun DiagnosticSettings(state: ConsoleUiState) {
    var logPathCopyCount by remember { mutableIntStateOf(0) }
    var copiedLogPath by remember { mutableStateOf(false) }
    var diagnosticCopyCount by remember { mutableIntStateOf(0) }
    var copiedDiagnostic by remember { mutableStateOf(false) }
    val logPath = remember { runtimeLogFilePath() }
    val diagnostics = remember { inspectClientDiagnostics() }
    LaunchedEffect(logPathCopyCount) {
        if (logPathCopyCount > 0) {
            copiedLogPath = true
            delay(1_600L)
            copiedLogPath = false
        }
    }
    LaunchedEffect(diagnosticCopyCount) {
        if (diagnosticCopyCount > 0) {
            copiedDiagnostic = true
            delay(1_600L)
            copiedDiagnostic = false
        }
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_diagnostic_summary_card"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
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
                ) {
                    Text(
                        text = "版本与诊断摘要",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg2,
                    ) {
                        Text(
                            text = buildChannelLabelZh(diagnostics.buildChannel),
                            fontSize = 10.sp,
                            color = Everforest.BoldGold,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.5.dp),
                        )
                    }
                }
                Text(
                    text = if (copiedDiagnostic) "已复制" else "复制诊断摘要",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Green,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            val report = formatClientDiagnosticReport(
                                diagnostics = diagnostics,
                                state = state,
                                channelLabel = connectionChannelLabel(state.discoveredBaseUrl, state.tsnetStatus),
                            )
                            if (copyTextToClipboard(report)) {
                                diagnosticCopyCount++
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("settings_btn_copy_diagnostic_summary"),
                )
            }
            Text(
                text = "客户端：${diagnostics.appVersion} · ${diagnostics.signingSummary.ifBlank { diagnostics.platform }}",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = Everforest.Grey2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            state.hub?.let { activeHub ->
                val hubVer = formatHubVersionBadge(activeHub.version) ?: activeHub.version
                Text(
                    text = "当前主机：${state.activeHostDisplayName} $hubVer（协议 v${state.hubProtocolVersion}）",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (state.connectedClients.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "当前主机活跃客户端（${state.connectedClients.size}）",
                        fontSize = 10.5.sp,
                        color = Everforest.CommentGrey,
                    )
                    for (client in state.connectedClients.take(4)) {
                        Text(
                            text = "· ${client.name} [${client.platform}] v${client.version} · ${client.channel}",
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Grey1,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    if (!logPath.isNullOrBlank()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Everforest.Bg0,
            border = BorderStroke(1.dp, Everforest.Bg2),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "运行日志",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                    )
                    Text(
                        text = logPath,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Grey0,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = if (copiedLogPath) "已复制路径" else "复制路径",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Green,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            if (copyTextToClipboard(logPath)) {
                                logPathCopyCount++
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("settings_btn_copy_runtime_log_path"),
                )
            }
        }
    }
}

@Composable
private fun DesktopGlobalCliSection(
    status: GlobalCliInstallStatus,
    busy: Boolean,
    feedback: String?,
    feedbackIsError: Boolean,
    copiedPathExport: Boolean,
    onInstall: () -> Unit,
    onUninstall: () -> Unit,
    onCopyPathExport: (String) -> Unit,
) {
    val badgeBg = when {
        status.installed && status.inShellPath -> Everforest.BgGreen
        status.installed -> Everforest.Bg2
        else -> Everforest.Bg1
    }
    val badgeBorder = when {
        status.installed && status.inShellPath -> Everforest.Green.copy(alpha = 0.35f)
        status.installed -> Everforest.BoldGold.copy(alpha = 0.45f)
        else -> Everforest.Bg3
    }
    val badgeColor = when {
        status.installed && status.inShellPath -> Everforest.Green
        status.installed -> Everforest.BoldGold
        else -> Everforest.Grey0
    }
    val badgeText = when {
        status.installed && status.inShellPath -> "已注册"
        status.installed -> "需配置 PATH"
        else -> "未注册"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_global_cli_section"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = Everforest.BoldGold,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "全局命令行工具 (lework)",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeBg,
                    border = BorderStroke(1.dp, badgeBorder),
                ) {
                    Text(
                        text = badgeText,
                        fontSize = 11.sp,
                        color = badgeColor,
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                            .testTag("settings_global_cli_badge"),
                    )
                }
            }

            Text(
                text = "注册后可在任意终端直接执行 lework pair、lework tsnet status、lework serve 等命令，无需手动启动后台服务。",
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = Everforest.Grey1,
            )

            status.installedPath?.takeIf { it.isNotBlank() }?.let { path ->
                Text(
                    text = "命令路径：$path",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("settings_global_cli_path"),
                )
            }

            if (status.installed && !status.inShellPath) {
                val dir = status.installDirectory?.takeIf { it.isNotBlank() }
                if (dir != null) {
                    val exportLine = "export PATH=\"$dir:\$PATH\""
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = exportLine,
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.BoldGold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (copiedPathExport) "已复制" else "复制 PATH 配置",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Green,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onCopyPathExport(exportLine) }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                .testTag("settings_btn_copy_cli_path_export"),
                        )
                    }
                }
            }

            val feedbackText = feedback?.takeIf { it.isNotBlank() }
                ?: status.detail?.takeIf { !status.installed && it.isNotBlank() }
            if (feedbackText != null) {
                val feedbackColor = when {
                    feedbackIsError -> Everforest.Red
                    !feedback.isNullOrBlank() -> Everforest.Green
                    else -> Everforest.Grey1
                }
                Text(
                    text = feedbackText,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = feedbackColor,
                    modifier = Modifier.testTag("settings_global_cli_feedback"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onInstall,
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (status.installed && status.inShellPath) Everforest.Bg2 else Everforest.BgGreen,
                        contentColor = if (status.installed && status.inShellPath) Everforest.Fg else Everforest.Green,
                    ),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("settings_btn_install_global_cli"),
                ) {
                    Text(
                        text = when {
                            busy -> "正在处理…"
                            status.installed && status.inShellPath -> "重新注册命令"
                            else -> "注册全局 lework 命令"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                if (status.installed) {
                    TextButton(
                        onClick = onUninstall,
                        enabled = !busy,
                        modifier = Modifier.testTag("settings_btn_uninstall_global_cli"),
                    ) {
                        Text(
                            text = "移除命令",
                            fontSize = 12.sp,
                            color = Everforest.Grey1,
                        )
                    }
                }
            }
        }
    }
}
