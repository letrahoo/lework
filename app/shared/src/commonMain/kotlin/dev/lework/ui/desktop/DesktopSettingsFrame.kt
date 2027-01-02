package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.store.HostConnectionPhase
import dev.lework.ui.Everforest
import dev.lework.ui.ModalEscapeEffect

private val NavItemInset = 12.dp
private val NavIconSize = 17.dp
private val NavIconGap = 11.dp

private enum class SettingsGroup(val label: String) {
    PREFERENCES("偏好设置"),
    SERVICES("主机与服务"),
    SYSTEM("系统"),
}

internal enum class SettingsPage(
    val title: String,
    val icon: ImageVector,
    private val group: SettingsGroup,
    private val keywords: String,
) {
    GENERAL("通用", Icons.Rounded.Tune, SettingsGroup.PREFERENCES, "侧边栏 宽度 分组 会话 项目 时间 显示 sidebar grouping"),
    APPEARANCE("外观", Icons.Rounded.Palette, SettingsGroup.PREFERENCES, "主题 配色 颜色 暗色 亮色 浅色 深色 高对比度 everforest theme"),
    NOTIFICATIONS("通知", Icons.Rounded.Notifications, SettingsGroup.PREFERENCES, "消息 推送 提醒 飞书 企业微信 Telegram Bark Webhook"),
    SHORTCUTS("快捷键", Icons.Rounded.Keyboard, SettingsGroup.PREFERENCES, "键盘 快捷方式 keybindings keyboard"),
    HOSTS("概览与连接", Icons.Rounded.Computer, SettingsGroup.SERVICES, "主机与连接 地址 切换 配对 登录 身份 断开连接 重命名 移除 凭证 安全 加密 指纹 引擎 hub ssh tailscale tls connection"),
    PROVIDERS("模型服务", Icons.Rounded.Hub, SettingsGroup.SERVICES, "模型筛选 添加服务 代理 自定义 密钥 model api key cpa openrouter litellm ollama"),
    BROWSER("浏览器", Icons.Rounded.Language, SettingsGroup.SERVICES, "浏览器工具 自定义 ego lite browser-use mcp"),
    HUB_UPDATES("Hub 更新", Icons.Rounded.SystemUpdateAlt, SettingsGroup.SERVICES, "主机更新 主机服务 检查更新 版本 升级 空闲时自动更新 下载安装 回滚 hub version"),
    CLI("命令行", Icons.Rounded.Terminal, SettingsGroup.SYSTEM, "终端 全局命令 工具 注册 安装 移除 路径 lework path terminal"),
    UPDATES("客户端更新", Icons.Rounded.SystemUpdateAlt, SettingsGroup.SYSTEM, "软件更新 检查更新 客户端 版本 升级 下载安装 app version"),
    ABOUT("关于与诊断", Icons.Rounded.Info, SettingsGroup.SYSTEM, "运行日志 路径 复制诊断摘要 签名 版本 客户端 log diagnostics version");

    val groupTitle get() = group.label

    fun matches(query: String): Boolean =
        matchesPage(query) || (this == SHORTCUTS && shortcutGroups.values.any { group ->
            group.any { it.matchesShortcut(query) }
        })

    fun matchesPage(query: String, hostName: String = ""): Boolean =
        matchesSettingsText("$title $name $keywords $hostName", query)
}

internal fun matchesSettingsText(text: String, query: String): Boolean =
    query.split(' ').all { text.contains(it, ignoreCase = true) }

@Composable
internal fun DesktopSettingsFrame(
    hosts: List<SettingsHost>,
    workspaceHostId: String?,
    onPairAnotherHost: () -> Unit,
    showPairAnotherHost: Boolean = true,
    cliSupported: Boolean,
    cliRequest: Int,
    updateAvailable: Boolean,
    onDismiss: () -> Unit,
    content: @Composable (SettingsDestination, String, (SettingsPage) -> Unit) -> Unit,
) {
    val byId = hosts.associateBy { it.id }
    val primaryId = workspaceHostId?.takeIf { it in byId } ?: hosts.firstOrNull()?.id
    var expanded by remember { mutableStateOf<String?>(null) }
    val expandedId = expanded?.takeIf { it in byId } ?: primaryId
    var selected by remember(cliRequest) {
        mutableStateOf(SettingsDestination(if (cliRequest > 0 && cliSupported) SettingsPage.CLI else SettingsPage.GENERAL))
    }
    var search by remember(cliRequest) { mutableStateOf(TextFieldValue()) }
    val query = search.text.trim()
    val results = remember(hosts, expandedId, cliSupported, query) {
        settingsDestinations(hosts, expandedId, cliSupported, query)
    }
    var highlighted by remember(query) { mutableStateOf<SettingsDestination?>(null) }
    val current = (if (query.isEmpty()) selected else highlighted)?.takeIf { it in results }
        ?: results.firstOrNull { query.isNotEmpty() && it.hostId == expandedId && it.page.title.contains(query, ignoreCase = true) }
        ?: results.firstOrNull { query.isNotEmpty() && it.page.title.contains(query, ignoreCase = true) }
        ?: results.firstOrNull()
    val searchFocus = remember { FocusRequester() }
    val scrollPositions = remember { mutableMapOf<SettingsDestination, ScrollState>() }

    fun select(target: SettingsDestination) {
        target.hostId?.let { expanded = it }
        selected = target
        search = TextFieldValue()
        searchFocus.requestFocus()
    }

    fun navigate(page: SettingsPage) {
        val id = if (page == SettingsPage.HOSTS || page == SettingsPage.PROVIDERS) primaryId else null
        select(SettingsDestination(page, id))
    }

    fun escape() {
        when {
            search.composition != null -> Unit
            search.text.isNotEmpty() -> search = TextFieldValue()
            else -> onDismiss()
        }
    }

    ModalEscapeEffect(onDismiss = ::escape)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = search.text.isEmpty()),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
            shadowElevation = 16.dp,
            modifier = Modifier
                .size(960.dp, 680.dp)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || search.composition != null) return@onPreviewKeyEvent false
                    when {
                        event.key == Key.Escape -> {
                            escape()
                            true
                        }
                        (event.isMetaPressed || event.isCtrlPressed) && event.key == Key.F -> {
                            searchFocus.requestFocus()
                            search = search.copy(selection = TextRange(0, search.text.length))
                            true
                        }
                        else -> false
                    }
                }
                .testTag("desktop_settings_dialog"),
        ) {
            BoxWithConstraints {
                LaunchedEffect(Unit) { searchFocus.requestFocus() }
                val compact = maxWidth < 840.dp
                val short = maxHeight < 570.dp || results.size >= 12
                Row(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.width(if (compact) 174.dp else 212.dp).fillMaxHeight()
                            .background(Everforest.Bg0).padding(horizontal = 10.dp),
                    ) {
                        Box(Modifier.fillMaxWidth().height(62.dp), contentAlignment = Alignment.Center) {
                            SettingsSearch(
                                value = search,
                                onChange = { search = it },
                                onClear = { select(selected) },
                                modifier = Modifier.focusRequester(searchFocus).onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown || search.composition != null || current == null) {
                                        return@onPreviewKeyEvent false
                                    }
                                    when (event.key) {
                                        Key.DirectionDown, Key.DirectionUp -> {
                                            val step = if (event.key == Key.DirectionDown) 1 else -1
                                            val next = results[(results.indexOf(current) + step + results.size) % results.size]
                                            if (query.isEmpty()) select(next) else highlighted = next
                                            true
                                        }
                                        Key.Enter, Key.NumPadEnter -> {
                                            select(current)
                                            true
                                        }
                                        else -> false
                                    }
                                },
                            )
                        }
                        val navScroll = rememberScrollState()
                        Column(
                            Modifier.fillMaxWidth().weight(1f).verticalScroll(navScroll)
                                .selectableGroup().padding(bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            for ((group, items) in results.groupBy { it.page.groupTitle }) {
                                Text(
                                    group, color = Everforest.Grey2, fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(start = 12.dp, top = if (short) 4.dp else 12.dp, bottom = 6.dp),
                                )
                                for ((index, target) in items.withIndex()) {
                                    val page = target.page
                                    val host = byId[target.hostId]
                                    val root = page == SettingsPage.HOSTS
                                    val nested = host != null && !root
                                    val suffix = if (host != null && host.id != primaryId) "_${host.id}" else ""
                                    if (host != null && nested && items.getOrNull(index - 1)?.hostId != host.id) {
                                        Text(
                                            host.name, color = Everforest.Grey2, fontSize = 12.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 3.dp),
                                        )
                                    }
                                    key(target) {
                                        SettingsTab(
                                            page, current == target, short, suffix,
                                            host = host.takeIf { root },
                                            nested = nested,
                                            expandable = root && host?.canManage == true && host.id != expandedId && query.isEmpty(),
                                            hasUpdate = when (page) {
                                                SettingsPage.UPDATES -> updateAvailable
                                                SettingsPage.HOSTS -> host?.updateAvailable == true
                                                SettingsPage.HUB_UPDATES -> host?.updateAvailable == true && query.isNotEmpty()
                                                else -> false
                                            },
                                        ) { select(target) }
                                    }
                                }
                                if (showPairAnotherHost && group == SettingsPage.HOSTS.groupTitle && query.isEmpty()) {
                                    TextButton(
                                        onClick = onPairAnotherHost,
                                        modifier = Modifier.fillMaxWidth().height(36.dp).testTag("settings_btn_pair_another"),
                                        contentPadding = PaddingValues(horizontal = NavItemInset),
                                    ) {
                                        Icon(Icons.Rounded.Add, null, tint = Everforest.BoldGold, modifier = Modifier.size(NavIconSize))
                                        Spacer(Modifier.width(NavIconGap))
                                        Text("连接其他主机", Modifier.weight(1f), color = Everforest.BoldGold, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                    VerticalDivider(color = Everforest.Bg3)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        val inset = if (compact) 18.dp else 28.dp
                        Row(
                            modifier = Modifier.fillMaxWidth().height(62.dp).padding(start = inset, end = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("设置", fontSize = 14.sp, color = Everforest.Grey2)
                            Icon(Icons.Rounded.ChevronRight, null, tint = Everforest.Grey1, modifier = Modifier.size(16.dp))
                            byId[current?.hostId]?.let { host ->
                                Text(
                                    host.name, color = Everforest.Fg, fontSize = 14.sp,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 200.dp),
                                )
                                Icon(Icons.Rounded.ChevronRight, null, tint = Everforest.Grey1, modifier = Modifier.size(16.dp))
                            }
                            Text(
                                current?.page?.title ?: "搜索结果", fontSize = 16.sp, color = Everforest.BoldFg,
                                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                            )
                            LeworkIconActionButton(
                                icon = Icons.Rounded.Close, tooltip = "关闭设置", shortcut = "Esc",
                                testTag = "desktop_settings_close_btn", onClick = onDismiss,
                            )
                        }
                        HorizontalDivider(color = Everforest.Bg3)
                        if (current == null) {
                            Column(
                                Modifier.fillMaxSize().padding(20.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Icon(Icons.Rounded.Search, null, tint = Everforest.Grey2, modifier = Modifier.size(28.dp))
                                Spacer(Modifier.height(12.dp))
                                Text("没有匹配的设置", color = Everforest.Fg, fontSize = 15.sp)
                                TextButton(onClick = { select(selected) }) { Text("清空搜索", color = Everforest.Green) }
                            }
                        } else {
                            key(current) {
                                val scroll = if (query.isEmpty()) scrollPositions.getOrPut(current) { ScrollState(0) } else rememberScrollState()
                                Column(
                                    Modifier.fillMaxSize().settingsScroll(scroll)
                                        .padding(horizontal = inset, vertical = 24.dp).testTag("settings_page_${current.page.name.lowercase()}"),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    content(current, query, ::navigate)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSearch(
    value: TextFieldValue,
    onChange: (TextFieldValue) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val searchStyle = TextStyle(color = Everforest.Fg, fontSize = 13.sp, lineHeight = 18.sp)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = searchStyle,
        cursorBrush = SolidColor(Everforest.CodeGreen),
        modifier = modifier.fillMaxWidth().height(34.dp).onFocusChanged { focused = it.isFocused }
            .background(Everforest.Bg1, shape)
            .border(1.dp, if (focused) Everforest.Aqua else Everforest.Bg3, shape)
            .semantics { contentDescription = "搜索设置" }.testTag("settings_search"),
        decorationBox = { inner ->
            Row(Modifier.fillMaxSize().padding(start = NavItemInset, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Search, null, tint = Everforest.Grey2, modifier = Modifier.size(NavIconSize))
                Spacer(Modifier.width(NavIconGap))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.text.isEmpty()) Text("搜索设置", style = searchStyle, color = Everforest.Grey2, maxLines = 1)
                    inner()
                }
                if (value.text.isNotEmpty()) {
                    LeworkIconActionButton(
                        icon = Icons.Rounded.Close, tooltip = "清空搜索", shortcut = "Esc",
                        size = 24.dp, iconSize = 14.dp, testTag = "settings_clear_search",
                        onClick = onClear,
                    )
                }
            }
        },
    )
}

@Composable
private fun SettingsTab(
    page: SettingsPage,
    selected: Boolean,
    short: Boolean,
    suffix: String,
    host: SettingsHost?,
    nested: Boolean,
    expandable: Boolean,
    hasUpdate: Boolean,
    onSelect: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(selected) {
        if (selected) bringIntoView.bringIntoView()
    }
    val tint = if (selected) Everforest.CodeGreen else Everforest.Fg
    Row(
        modifier = Modifier.fillMaxWidth()
            .padding(start = if (nested) 18.dp else 0.dp)
            .height(if (short || nested) 33.dp else 38.dp)
            .bringIntoViewRequester(bringIntoView)
            .clip(RoundedCornerShape(8.dp))
            .background(when {
                selected -> Everforest.BgGreen
                hovered -> Everforest.Bg2
                else -> Color.Transparent
            })
            .selectable(
                selected = selected, role = Role.Tab, interactionSource = interaction,
                indication = null, onClick = onSelect,
            )
            .testTag("settings_tab_${page.name.lowercase()}$suffix").padding(horizontal = NavItemInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NavIconGap),
    ) {
        if (host == null) {
            Icon(page.icon, null, tint = tint, modifier = Modifier.size(if (nested) 15.dp else NavIconSize))
        } else {
            val (status, color) = when (host.phase) {
                HostConnectionPhase.CONNECTED -> "已连接" to Everforest.Green
                HostConnectionPhase.OFFLINE -> "未连接" to Everforest.Grey1
                else -> "连接中" to Everforest.BoldGold
            }
            Box(Modifier.size(NavIconSize).semantics { contentDescription = status }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(7.dp).background(color, CircleShape))
            }
        }
        Text(
            host?.name ?: page.title, color = tint, fontSize = 13.5.sp, lineHeight = 17.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (expandable && !hasUpdate) {
            Icon(Icons.Rounded.ChevronRight, null, tint = Everforest.Grey2, modifier = Modifier.size(15.dp))
        }
        if (hasUpdate) {
            Box(Modifier.size(7.dp).background(Everforest.BoldGold, CircleShape)
                .semantics { contentDescription = "有可用更新或下载正在进行" }.testTag(if (page == SettingsPage.UPDATES) "settings_update_dot" else "settings_${page.name.lowercase()}_dot$suffix"))
        }
    }
}

private fun Modifier.settingsScroll(state: ScrollState): Modifier = drawWithContent {
    drawContent()
    if (state.maxValue > 0 && state.viewportSize > 0) {
        val track = size.height - 12.dp.toPx()
        val height = (track * state.viewportSize / (state.maxValue + state.viewportSize)).coerceAtLeast(28.dp.toPx())
        val top = 6.dp.toPx() + (track - height) * state.value / state.maxValue
        drawRoundRect(
            color = Everforest.Grey1.copy(alpha = 0.55f),
            topLeft = Offset(size.width - 8.dp.toPx(), top),
            size = Size(4.dp.toPx(), height),
            cornerRadius = CornerRadius(2.dp.toPx()),
        )
    }
}.verticalScroll(state)
