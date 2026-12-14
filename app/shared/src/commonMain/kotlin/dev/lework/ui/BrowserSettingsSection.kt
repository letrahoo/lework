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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Language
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.protocol.BrowserCustomProviderInput
import dev.lework.protocol.BrowserCustomProviderKind
import dev.lework.protocol.BrowserProviderInfo
import dev.lework.protocol.BrowserProviderKind
import dev.lework.store.ConsoleUiState

@Composable
internal fun BrowserSettingsSection(
    state: ConsoleUiState,
    onRefresh: () -> Unit,
    onSelect: (enabled: Boolean, providerId: String?) -> Unit,
    onUpsertCustom: (BrowserCustomProviderInput, onSuccess: () -> Unit) -> Unit,
    onRemoveCustom: (providerId: String) -> Unit,
    onClearFeedback: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!state.activeHubSupportsBrowser) return

    val browserState = state.activeBrowserState
    val providers = browserState?.providers.orEmpty()
    val readyProviders = remember(providers) { providers.filter { it.ready } }
    val unavailableProviders = remember(providers) { providers.filterNot { it.ready } }
    val activeProvider = remember(providers, browserState?.activeProviderId) {
        providers.firstOrNull { it.id == browserState?.activeProviderId }
    }

    var showUnavailable by remember { mutableStateOf(false) }
    var editingCustom by remember { mutableStateOf<BrowserProviderInfo?>(null) }
    var creatingCustom by remember { mutableStateOf(false) }
    var confirmingRemove by remember { mutableStateOf<BrowserProviderInfo?>(null) }

    val statusText = when {
        browserState == null -> "未检测"
        readyProviders.isEmpty() -> "未检测到工具"
        browserState.enabled && activeProvider != null -> "已启用 · ${activeProvider.name}"
        browserState.enabled -> "已启用"
        else -> "已关闭"
    }
    val statusColor = when {
        browserState?.enabled == true && activeProvider?.ready == true -> Everforest.Green
        readyProviders.isNotEmpty() -> Everforest.BoldGold
        else -> Everforest.CommentGrey
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.Bg0,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = modifier
            .fillMaxWidth()
            .testTag("browser_settings_section"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Language,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "浏览器能力",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = statusColor.copy(alpha = 0.14f),
                    ) {
                        Text(
                            text = statusText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                                .testTag("browser_status_badge"),
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg2),
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(enabled = !state.browserBusy) { onRefresh() }
                            .testTag("browser_refresh_btn"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (state.browserBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(11.dp),
                                    strokeWidth = 1.6.dp,
                                    color = Everforest.BoldGold,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "重新检测",
                                    tint = Everforest.Grey2,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                            Text(
                                text = "重新检测",
                                fontSize = 11.sp,
                                color = Everforest.Grey2,
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(7.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg2),
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(enabled = !state.browserBusy) {
                                onClearFeedback()
                                creatingCustom = true
                            }
                            .testTag("browser_add_custom_btn"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = "添加自定义",
                                tint = Everforest.BoldGold,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = "自定义 MCP",
                                fontSize = 11.sp,
                                color = Everforest.BoldGold,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            Text(
                text = "在「${state.activeHostDisplayName}」上检测浏览器工具，供这台主机上的模型使用。关闭后不占用模型上下文。",
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = Everforest.CommentGrey,
            )

            state.browserActionError?.let { err ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.Red.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = err,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Everforest.Red,
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                            .testTag("browser_error_banner"),
                    )
                }
            }

            state.browserActionNotice?.let { notice ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.Green.copy(alpha = 0.10f),
                    border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.30f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = notice,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Everforest.Green,
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                            .testTag("browser_notice_banner"),
                    )
                }
            }

            if (readyProviders.isNotEmpty()) {
                val enabled = browserState?.enabled == true
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(Everforest.Bg1)
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "允许模型使用浏览器",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Fg,
                        )
                        Text(
                            text = if (enabled) {
                                "切换工具后对这台主机的会话即时生效，截图会自动归档至会话产物"
                            } else {
                                "已暂停注入浏览器工具，避免额外消耗上下文"
                            },
                            fontSize = 10.5.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                    Switch(
                        checked = enabled,
                        enabled = !state.browserBusy,
                        onCheckedChange = { checked ->
                            val targetId = browserState?.activeProviderId ?: readyProviders.firstOrNull()?.id
                            onSelect(checked, targetId)
                        },
                        modifier = Modifier.testTag("browser_enable_switch"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Everforest.Bg0,
                            checkedTrackColor = Everforest.Green,
                            uncheckedThumbColor = Everforest.Grey2,
                            uncheckedTrackColor = Everforest.Bg2,
                        ),
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    readyProviders.forEach { provider ->
                        val isSelected = browserState?.activeProviderId == provider.id
                        BrowserProviderRow(
                            provider = provider,
                            selected = isSelected,
                            enabledState = browserState?.enabled == true,
                            busy = state.browserBusy,
                            onSelect = {
                                onSelect(true, provider.id)
                            },
                            onEdit = if (!provider.builtIn) {
                                {
                                    onClearFeedback()
                                    editingCustom = provider
                                }
                            } else {
                                null
                            },
                            onDelete = if (!provider.builtIn) {
                                { confirmingRemove = provider }
                            } else {
                                null
                            },
                        )
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = Everforest.Bg1,
                    border = BorderStroke(1.dp, Everforest.Bg2),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("browser_empty_state"),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "当前主机尚未检测到可用的浏览器工具",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Fg,
                        )
                        Text(
                            text = "在主机安装 Ego Lite、Browser-Use、Vercel Agent Browser 或 PinchTab 后点击「重新检测」即可自动开启；也可以直接点右上角「自定义 MCP」接入任意兼容工具。",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                }
            }

            if (unavailableProviders.isNotEmpty()) {
                val expanded = showUnavailable || readyProviders.isEmpty()
                if (readyProviders.isNotEmpty()) {
                    Text(
                        text = if (expanded) {
                            "收起未安装工具（${unavailableProviders.size}）"
                        } else {
                            "查看其他支持的浏览器工具（${unavailableProviders.size}）"
                        },
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .clickable { showUnavailable = !showUnavailable }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("browser_toggle_unavailable_btn"),
                    )
                }
                if (expanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        unavailableProviders.forEach { provider ->
                            BrowserProviderRow(
                                provider = provider,
                                selected = false,
                                enabledState = false,
                                busy = state.browserBusy,
                                onSelect = null,
                                onEdit = if (!provider.builtIn) {
                                    {
                                        onClearFeedback()
                                        editingCustom = provider
                                    }
                                } else {
                                    null
                                },
                                onDelete = if (!provider.builtIn) {
                                    { confirmingRemove = provider }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (creatingCustom || editingCustom != null) {
        BrowserCustomProviderDialog(
            initial = editingCustom,
            busy = state.browserBusy,
            onDismiss = {
                creatingCustom = false
                editingCustom = null
            },
            onSave = { input ->
                onUpsertCustom(input) {
                    creatingCustom = false
                    editingCustom = null
                }
            },
        )
    }

    confirmingRemove?.let { target ->
        ModalEscapeEffect(onDismiss = { confirmingRemove = null })
        AlertDialog(
            onDismissRequest = { confirmingRemove = null },
            containerColor = Everforest.Bg1,
            titleContentColor = Everforest.Fg,
            textContentColor = Everforest.Grey2,
            title = {
                Text(
                    text = "移除自定义浏览器工具？",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = "将从「${state.activeHostDisplayName}」移除「${target.name}」配置。如果它是当前选中工具，会自动切换到其他可用工具或关闭浏览器能力。",
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val id = target.id
                        confirmingRemove = null
                        onRemoveCustom(id)
                    },
                    modifier = Modifier.testTag("browser_confirm_remove_btn"),
                ) {
                    Text("确认移除", color = Everforest.Red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRemove = null }) {
                    Text("取消", color = Everforest.Grey2)
                }
            },
        )
    }
}

@Composable
private fun BrowserProviderRow(
    provider: BrowserProviderInfo,
    selected: Boolean,
    enabledState: Boolean,
    busy: Boolean,
    onSelect: (() -> Unit)?,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val activeHighlight = selected && enabledState && provider.ready
    val borderColor = when {
        activeHighlight -> Everforest.Green.copy(alpha = 0.6f)
        selected -> Everforest.BoldGold.copy(alpha = 0.45f)
        else -> Everforest.Bg2
    }
    val kindLabel = when (provider.kind) {
        BrowserProviderKind.EGO -> "独立 Space"
        BrowserProviderKind.BROWSER_USE -> "MCP"
        BrowserProviderKind.AGENT_BROWSER -> "Rust CLI/MCP"
        BrowserProviderKind.PINCHTAB -> "Go MCP"
        BrowserProviderKind.MCP_STDIO -> "自定义 Stdio"
        BrowserProviderKind.MCP_HTTP -> "自定义 HTTP"
    }

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = if (activeHighlight) Everforest.Green.copy(alpha = 0.08f) else Everforest.Bg1,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .then(
                if (onSelect != null && provider.ready && !busy) {
                    Modifier.clickable { onSelect() }
                } else {
                    Modifier
                },
            )
            .testTag("browser_provider_${provider.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 11.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            activeHighlight -> Everforest.Green
                            selected -> Everforest.BoldGold.copy(alpha = 0.35f)
                            provider.ready -> Everforest.Bg2
                            else -> Everforest.Bg0
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (selected && provider.ready) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = Everforest.Bg0,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = provider.name,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (provider.ready) Everforest.Fg else Everforest.Grey2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Everforest.Bg2.copy(alpha = 0.7f),
                    ) {
                        Text(
                            text = kindLabel,
                            fontSize = 9.5.sp,
                            color = Everforest.CommentGrey,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                    provider.version?.takeIf { it.isNotBlank() }?.let { ver ->
                        Text(
                            text = "v$ver",
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.CommentGrey,
                        )
                    }
                }
                Text(
                    text = provider.description,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val subline = when {
                    !provider.ready && !provider.error.isNullOrBlank() -> provider.error
                    !provider.ready && !provider.installHint.isNullOrBlank() -> "安装提示：${provider.installHint}"
                    !provider.detail.isNullOrBlank() -> provider.detail
                    else -> null
                }
                if (!subline.isNullOrBlank()) {
                    Text(
                        text = subline,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (!provider.ready && !provider.error.isNullOrBlank()) {
                            Everforest.Red
                        } else {
                            Everforest.Grey0
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (onEdit != null || onDelete != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    onEdit?.let { edit ->
                        IconButton(
                            onClick = edit,
                            enabled = !busy,
                            modifier = Modifier
                                .size(28.dp)
                                .testTag("browser_edit_${provider.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Edit,
                                contentDescription = "编辑",
                                tint = Everforest.Grey2,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                    onDelete?.let { del ->
                        IconButton(
                            onClick = del,
                            enabled = !busy,
                            modifier = Modifier
                                .size(28.dp)
                                .testTag("browser_remove_${provider.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = "移除",
                                tint = Everforest.Red.copy(alpha = 0.85f),
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserCustomProviderDialog(
    initial: BrowserProviderInfo?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (BrowserCustomProviderInput) -> Unit,
) {
    val nameFocus = remember { FocusRequester() }
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var kind by remember(initial) {
        mutableStateOf(
            if (initial?.kind == BrowserProviderKind.MCP_HTTP) {
                BrowserCustomProviderKind.MCP_HTTP
            } else {
                BrowserCustomProviderKind.MCP_STDIO
            },
        )
    }
    var command by remember(initial) { mutableStateOf(initial?.command.orEmpty()) }
    var argsText by remember(initial) { mutableStateOf(initial?.args?.joinToString(" ").orEmpty()) }
    var url by remember(initial) { mutableStateOf(initial?.url.orEmpty()) }
    var authToken by remember(initial) { mutableStateOf("") }
    var description by remember(initial) { mutableStateOf(initial?.description.orEmpty()) }
    var validationError by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        LaunchedEffect(Unit) {
            runCatching { nameFocus.requestFocus() }
        }
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg2),
            modifier = Modifier
                .widthIn(min = 320.dp, max = 460.dp)
                .padding(16.dp)
                .dialogEscapeDismiss(onDismiss)
                .testTag("browser_custom_dialog"),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (initial != null) "编辑自定义浏览器工具" else "添加自定义 MCP 浏览器工具",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        BrowserCustomProviderKind.MCP_STDIO to "本地命令 (Stdio)",
                        BrowserCustomProviderKind.MCP_HTTP to "HTTP 端点 (MCP)",
                    ).forEach { (option, label) ->
                        val active = kind == option
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (active) Everforest.BoldGold.copy(alpha = 0.16f) else Everforest.Bg0,
                            border = BorderStroke(1.dp, if (active) Everforest.BoldGold else Everforest.Bg2),
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    kind = option
                                    validationError = null
                                }
                                .testTag("browser_kind_${option.name.lowercase()}"),
                        ) {
                            Text(
                                text = label,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) Everforest.BoldGold else Everforest.Grey2,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        validationError = null
                    },
                    label = { Text("显示名称", fontSize = 12.sp) },
                    placeholder = { Text("例如 Playwright MCP / OpenCode Browse", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(nameFocus)
                        .testTag("browser_custom_name_input"),
                )

                if (kind == BrowserCustomProviderKind.MCP_STDIO) {
                    OutlinedTextField(
                        value = command,
                        onValueChange = {
                            command = it
                            validationError = null
                        },
                        label = { Text("可执行命令", fontSize = 12.sp) },
                        placeholder = { Text("例如 npx 或工具绝对路径", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("browser_custom_command_input"),
                    )
                    OutlinedTextField(
                        value = argsText,
                        onValueChange = { argsText = it },
                        label = { Text("启动参数（空格分隔）", fontSize = 12.sp) },
                        placeholder = { Text("例如 -y @playwright/mcp@latest", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("browser_custom_args_input"),
                    )
                } else {
                    OutlinedTextField(
                        value = url,
                        onValueChange = {
                            url = it
                            validationError = null
                        },
                        label = { Text("MCP 服务地址", fontSize = 12.sp) },
                        placeholder = { Text("http://127.0.0.1:8931/mcp", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("browser_custom_url_input"),
                    )
                    OutlinedTextField(
                        value = authToken,
                        onValueChange = { authToken = it },
                        label = {
                            Text(
                                if (initial?.hasAuthToken == true) "访问 Token（留空保持不变）" else "访问 Token（可选）",
                                fontSize = 12.sp,
                            )
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("browser_custom_token_input"),
                    )
                }

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("备注说明（可选）", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                validationError?.let { err ->
                    Text(
                        text = err,
                        fontSize = 11.sp,
                        color = Everforest.Red,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, enabled = !busy) {
                        Text("取消", color = Everforest.Grey2)
                    }
                    Spacer(Modifier.width(6.dp))
                    Button(
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.BoldGold,
                            contentColor = Everforest.Bg0,
                        ),
                        modifier = Modifier.testTag("browser_custom_save_btn"),
                        onClick = {
                            val cleanName = name.trim()
                            if (cleanName.isEmpty()) {
                                validationError = "请填写显示名称"
                                return@Button
                            }
                            if (kind == BrowserCustomProviderKind.MCP_STDIO && command.trim().isEmpty()) {
                                validationError = "请填写可执行命令"
                                return@Button
                            }
                            if (kind == BrowserCustomProviderKind.MCP_HTTP && url.trim().isEmpty()) {
                                validationError = "请填写 MCP 服务地址"
                                return@Button
                            }
                            val parsedArgs = argsText
                                .trim()
                                .split(" ")
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                            onSave(
                                BrowserCustomProviderInput(
                                    id = initial?.id,
                                    name = cleanName,
                                    kind = kind,
                                    command = if (kind == BrowserCustomProviderKind.MCP_STDIO) command.trim() else null,
                                    args = if (kind == BrowserCustomProviderKind.MCP_STDIO) parsedArgs else emptyList(),
                                    url = if (kind == BrowserCustomProviderKind.MCP_HTTP) url.trim() else null,
                                    authToken = if (kind == BrowserCustomProviderKind.MCP_HTTP && authToken.isNotBlank()) {
                                        authToken.trim()
                                    } else {
                                        null
                                    },
                                    description = description.trim().takeIf { it.isNotEmpty() },
                                ),
                            )
                        },
                    ) {
                        Text(if (busy) "保存中…" else "保存并探测", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
internal fun MobileBrowserSettingsDialog(
    state: ConsoleUiState,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (enabled: Boolean, providerId: String?) -> Unit,
    onUpsertCustom: (BrowserCustomProviderInput, onSuccess: () -> Unit) -> Unit,
    onRemoveCustom: (providerId: String) -> Unit,
    onClearFeedback: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg2),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp)
                .dialogEscapeDismiss(onDismiss)
                .testTag("mobile_browser_settings_dialog"),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${state.activeHostDisplayName} · 浏览器能力",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                BrowserSettingsSection(
                    state = state,
                    onRefresh = onRefresh,
                    onSelect = onSelect,
                    onUpsertCustom = onUpsertCustom,
                    onRemoveCustom = onRemoveCustom,
                    onClearFeedback = onClearFeedback,
                )
            }
        }
    }
}
