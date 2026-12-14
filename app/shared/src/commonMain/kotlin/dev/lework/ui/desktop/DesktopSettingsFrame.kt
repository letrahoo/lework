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
import dev.lework.ui.Everforest
import dev.lework.ui.ModalEscapeEffect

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
    SHORTCUTS("快捷键", Icons.Rounded.Keyboard, SettingsGroup.PREFERENCES, "键盘 快捷方式 keybindings keyboard"),
    HOSTS("主机与连接", Icons.Rounded.Computer, SettingsGroup.SERVICES, "地址 切换 配对 登录 身份 断开连接 重命名 移除 凭证 安全 加密 指纹 引擎 hub ssh tailscale tls connection"),
    PROVIDERS("模型服务", Icons.Rounded.Hub, SettingsGroup.SERVICES, "模型筛选 添加服务 代理 自定义 密钥 model api key cpa openrouter litellm ollama"),
    BROWSER("浏览器", Icons.Rounded.Language, SettingsGroup.SERVICES, "浏览器工具 自定义 ego lite browser-use mcp"),
    CLI("命令行", Icons.Rounded.Terminal, SettingsGroup.SYSTEM, "终端 全局命令 工具 注册 安装 移除 路径 lework path terminal"),
    UPDATES("软件更新", Icons.Rounded.SystemUpdateAlt, SettingsGroup.SYSTEM, "检查更新 客户端 版本 升级 主机服务 空闲时自动更新 下载安装 回滚 hub version"),
    ABOUT("关于与诊断", Icons.Rounded.Info, SettingsGroup.SYSTEM, "运行日志 路径 复制诊断摘要 签名 版本 客户端 log diagnostics version");

    val groupTitle get() = group.label

    fun matches(query: String): Boolean =
        matchesPage(query) || (this == SHORTCUTS && shortcutGroups.values.any { group ->
            group.any { it.matchesShortcut(query) }
        })

    fun matchesPage(query: String): Boolean = matchesSettingsText("$title $name $keywords", query)
}

internal fun matchesSettingsText(text: String, query: String): Boolean =
    query.split(' ').all { text.contains(it, ignoreCase = true) }

@Composable
internal fun DesktopSettingsFrame(
    browserSupported: Boolean,
    cliSupported: Boolean,
    cliRequest: Int,
    updateAvailable: Boolean,
    onDismiss: () -> Unit,
    content: @Composable (SettingsPage, String, (SettingsPage) -> Unit) -> Unit,
) {
    val pages = remember(browserSupported, cliSupported) {
        SettingsPage.entries.filter { page ->
            when (page) {
                SettingsPage.BROWSER -> browserSupported
                SettingsPage.CLI -> cliSupported
                else -> true
            }
        }
    }
    var selected by remember(cliRequest) {
        mutableStateOf(if (cliRequest > 0 && cliSupported) SettingsPage.CLI else SettingsPage.GENERAL)
    }
    var search by remember(cliRequest) { mutableStateOf(TextFieldValue()) }
    val query = search.text.trim()
    val results = remember(pages, query) {
        if (query.isEmpty()) pages else pages.filter { it.matches(query) }
    }
    var highlighted by remember(query) { mutableStateOf<SettingsPage?>(null) }
    val current = (if (query.isEmpty()) selected else highlighted)?.takeIf { it in results }
        ?: results.firstOrNull { it.title.contains(query, ignoreCase = true) }
        ?: results.firstOrNull()
    val searchFocus = remember { FocusRequester() }
    val scrollPositions = remember { SettingsPage.entries.associateWith { ScrollState(0) } }

    fun select(page: SettingsPage) {
        selected = page
        search = TextFieldValue()
        searchFocus.requestFocus()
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
                val short = maxHeight < 570.dp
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
                                            if (query.isEmpty()) selected = next else highlighted = next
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
                            for ((group, items) in results.groupBy { it.groupTitle }) {
                                Text(
                                    group, color = Everforest.Grey2, fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(start = 12.dp, top = if (short) 4.dp else 12.dp, bottom = 6.dp),
                                )
                                for (page in items) {
                                    key(page) {
                                        SettingsTab(page, current == page, page == SettingsPage.UPDATES && updateAvailable, short) {
                                            select(page)
                                        }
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
                            Text(
                                current?.title ?: "搜索结果", fontSize = 16.sp, color = Everforest.BoldFg,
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
                                val scroll = if (query.isEmpty()) scrollPositions.getValue(current) else rememberScrollState()
                                Column(
                                    Modifier.fillMaxSize().settingsScroll(scroll)
                                        .padding(horizontal = inset, vertical = 24.dp).testTag("settings_page_${current.name.lowercase()}"),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    content(current, query, ::select)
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
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(color = Everforest.Fg, fontSize = 13.sp),
        cursorBrush = SolidColor(Everforest.CodeGreen),
        modifier = modifier.fillMaxWidth().height(34.dp).onFocusChanged { focused = it.isFocused }
            .background(Everforest.Bg1, shape)
            .border(1.dp, if (focused) Everforest.Aqua else Everforest.Bg3, shape)
            .semantics { contentDescription = "搜索设置" }.testTag("settings_search"),
        decorationBox = { inner ->
            Row(Modifier.fillMaxSize().padding(start = 10.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Search, null, tint = Everforest.Grey2, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(7.dp))
                Box(Modifier.weight(1f)) {
                    if (value.text.isEmpty()) Text("搜索设置", color = Everforest.Grey2, fontSize = 13.sp)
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
private fun SettingsTab(page: SettingsPage, selected: Boolean, hasUpdate: Boolean, short: Boolean, onSelect: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(selected) {
        if (selected) bringIntoView.bringIntoView()
    }
    val tint = if (selected) Everforest.CodeGreen else Everforest.Fg
    Row(
        modifier = Modifier.fillMaxWidth().height(if (short) 34.dp else 38.dp).bringIntoViewRequester(bringIntoView)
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
            .testTag("settings_tab_${page.name.lowercase()}").padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Icon(page.icon, null, tint = tint, modifier = Modifier.size(17.dp))
        Text(
            page.title, color = tint, fontSize = 13.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (hasUpdate) {
            Box(Modifier.size(7.dp).background(Everforest.BoldGold, CircleShape)
                .semantics { contentDescription = "有可用更新或下载正在进行" }.testTag("settings_update_dot"))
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
