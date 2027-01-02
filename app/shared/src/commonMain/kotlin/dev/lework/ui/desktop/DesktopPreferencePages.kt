package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.store.ConsoleUiState
import dev.lework.store.SidebarGroupingMode
import dev.lework.ui.ConsoleThemeMode
import dev.lework.ui.Everforest
import dev.lework.ui.ThemeModeSelector
import dev.lework.ui.connectionChannelLabel

@Composable
private fun PreferenceGroup(
    title: String,
    reset: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth().height(28.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Everforest.BoldFg,
                modifier = Modifier.weight(1f))
            if (reset != null) {
                Text(
                    "恢复默认", color = Everforest.CodeGreen, fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = reset)
                        .padding(horizontal = 6.dp, vertical = 4.dp).testTag("settings_restore_defaults"),
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(12.dp), color = Everforest.Bg0,
            border = BorderStroke(1.dp, Everforest.Bg3), modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(horizontal = 18.dp), content = content)
        }
    }
}

@Composable
private fun PreferenceRow(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    control: @Composable () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = Everforest.Fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(detail, color = Everforest.Grey2, fontSize = 12.sp, lineHeight = 17.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        control()
    }
}

@Composable
internal fun GeneralSettings(
    state: ConsoleUiState,
    sidebarExpanded: Boolean,
    onExpandSidebar: (Boolean) -> Unit,
    onSelectGrouping: (SidebarGroupingMode) -> Unit,
    sidebarWidth: Float,
    onSetSidebarWidth: (Float) -> Unit,
    onNavigate: (SettingsPage) -> Unit,
) {
    val mode = state.sidebarGroupingMode
    val customized = !sidebarExpanded || mode != SidebarGroupingMode.PROJECT || sidebarWidth != DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP
    PreferenceGroup(
        title = "侧边栏",
        reset = if (!customized) null else ({
            onExpandSidebar(true)
            onSelectGrouping(SidebarGroupingMode.PROJECT)
            onSetSidebarWidth(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP)
        }),
    ) {
        PreferenceRow("显示侧边栏", "也可按 ⌘B 展开或收起会话列表") {
            Switch(
                checked = sidebarExpanded, onCheckedChange = onExpandSidebar,
                modifier = Modifier.semantics { contentDescription = "显示侧边栏" }.testTag("settings_sidebar_visible"),
            )
        }
        HorizontalDivider(color = Everforest.Bg2)
        PreferenceRow("会话排列", "按项目分组，或按最近活动时间排序") {
            Row(
                Modifier.selectableGroup().background(Everforest.Bg1, RoundedCornerShape(8.dp)).padding(3.dp),
            ) {
                for (choice in SidebarGroupingMode.entries) {
                    val selected = mode == choice
                    Text(
                        if (choice == SidebarGroupingMode.PROJECT) "按项目" else "按时间",
                        fontSize = 12.5.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) Everforest.CodeGreen else Everforest.Grey2,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp))
                            .background(if (selected) Everforest.BgGreen else Color.Transparent)
                            .selectable(selected, role = Role.RadioButton, onClick = { onSelectGrouping(choice) })
                            .padding(horizontal = 13.dp, vertical = 6.dp)
                            .testTag("settings_group_${choice.name.lowercase()}"),
                    )
                }
            }
        }
        HorizontalDivider(color = Everforest.Bg2)
        var width by remember(sidebarWidth) { mutableFloatStateOf(sidebarWidth) }
        PreferenceRow("侧边栏宽度", "窗口较窄时会自动缩小") {
            Slider(
                value = width, onValueChange = { width = sanitizeDesktopSidebarWidthDp(it) },
                onValueChangeFinished = { onSetSidebarWidth(width) },
                valueRange = DESKTOP_SIDEBAR_MIN_WIDTH_DP..DESKTOP_SIDEBAR_MAX_WIDTH_DP,
                colors = SliderDefaults.colors(
                    activeTrackColor = Everforest.CodeGreen, inactiveTrackColor = Everforest.Bg3,
                    thumbColor = Everforest.CodeGreen,
                ),
                modifier = Modifier.width(150.dp).semantics { contentDescription = "侧边栏宽度" }
                    .testTag("settings_sidebar_width"),
            )
            Text(width.toInt().toString(), color = Everforest.Fg, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
        }
    }
    if (state.hasEnteredWorkspace && state.hub != null) {
        PreferenceGroup("当前工作区") {
            PreferenceRow(
                "Lework Hub 主机",
                "${state.activeHostDisplayName} · ${connectionChannelLabel(state.discoveredBaseUrl, state.tsnetStatus)}",
                modifier = Modifier.clickable { onNavigate(SettingsPage.HOSTS) }.testTag("settings_manage_hosts"),
            ) {
                Text("管理连接", fontSize = 12.5.sp, color = Everforest.Grey2)
                Icon(Icons.Rounded.ChevronRight, null, tint = Everforest.Grey2, modifier = Modifier.size(16.dp))
            }
            if (state.settingsHosts().none { it.id == state.effectiveActiveHostId && it.canManage }) return@PreferenceGroup
            HorizontalDivider(color = Everforest.Bg2)
            val count = state.externalProviders.size
            PreferenceRow(
                "模型服务", if (count == 0) "当前主机尚未配置外部模型服务" else "当前主机已配置 $count 个外部模型服务",
                modifier = Modifier.clickable { onNavigate(SettingsPage.PROVIDERS) }.testTag("settings_manage_providers"),
            ) {
                Text("管理服务", fontSize = 12.5.sp, color = Everforest.Grey2)
                Icon(Icons.Rounded.ChevronRight, null, tint = Everforest.Grey2, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun AppearanceSettings(mode: ConsoleThemeMode, onSelect: (ConsoleThemeMode) -> Unit) {
    PreferenceGroup(
        title = "界面主题",
        reset = if (mode == ConsoleThemeMode.EVERFOREST) null else ({ onSelect(ConsoleThemeMode.EVERFOREST) }),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 18.dp).testTag("settings_appearance_section"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ThemeModeSelector(selectedMode = mode, onSelectMode = onSelect)
            Text("选择后立即应用于本机的工作区、会话和代码视图。", fontSize = 12.sp, color = Everforest.Grey2)
        }
    }
    PreferenceGroup("效果预览") {
        Column(Modifier.padding(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("代码变更与快照", color = Everforest.BoldGold, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text("示例改动将会话从按时间排列改为按项目分组。", color = Everforest.Fg, fontSize = 14.sp)
            Column(
                Modifier.fillMaxWidth().background(Everforest.BgDim, RoundedCornerShape(8.dp)).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("  // Sidebar.kt", color = Everforest.Grey2, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Text("− val groupBy = TIME", color = Everforest.Red, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                Text("+ val groupBy = PROJECT", color = Everforest.CodeGreen, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
        }
    }
}

internal val shortcutGroups = linkedMapOf(
    "窗口与导航" to listOf(
        "显示 / 隐藏 Lework" to "⇧⌘E",
        "关闭窗口到后台" to "⌘W",
        "打开设置" to "⌘,",
        "切换全屏" to "双击顶栏空白处",
        "关闭当前弹层" to "Esc",
        "展开 / 收起侧边栏" to "⌘B",
        "显示 / 隐藏终端" to "⌘J  /  Ctrl + `",
        "连接其他 Lework Hub 主机" to "⇧⌘P",
        "粘贴配对链接" to "⇧⌘V",
    ),
    "会话与搜索" to listOf(
        "新建会话" to "⌘N",
        "刷新会话列表" to "⌘R",
        "切换相邻会话" to "⌥↑  /  ⌥↓",
        "切换前 9 个会话" to "⌘1 – 9",
        "历史后退 / 前进" to "⌘[  /  ⌘]",
        "全局搜索" to "⇧⌘F",
        "会话内查找" to "⌘F",
        "切换引擎与模型" to "⌘K",
    ),
    "工作区" to listOf(
        "代码变更与快照" to "⇧⌘D",
        "GitHub 拉取请求" to "⇧⌘G",
        "会话产物" to "⇧⌘A",
        "定时任务" to "⇧⌘T",
    ),
    "消息输入" to listOf(
        "命令面板" to "/",
        "引用文件" to "@",
        "发送" to "Enter",
        "换行" to "⇧Enter",
    ),
)

internal fun Pair<String, String>.matchesShortcut(query: String): Boolean =
    matchesSettingsText("$first $second", query)

@Composable
internal fun ShortcutSettings(query: String) {
    val showAll = SettingsPage.SHORTCUTS.matchesPage(query)
    for ((title, group) in shortcutGroups) {
        val shortcuts = if (showAll) group else group.filter { it.matchesShortcut(query) }
        if (shortcuts.isEmpty()) continue
        PreferenceGroup(title) {
            shortcuts.forEachIndexed { index, (action, keys) ->
                if (index > 0) HorizontalDivider(color = Everforest.Bg2)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 42.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(action, color = Everforest.Fg, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text(
                        keys, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Everforest.BoldGold,
                        modifier = Modifier.background(Everforest.Bg1, RoundedCornerShape(5.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}
