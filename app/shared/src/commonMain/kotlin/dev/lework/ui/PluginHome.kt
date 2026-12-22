package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.protocol.*
import dev.lework.security.isSafeExternalLink
import dev.lework.store.*

@Composable
internal fun PluginHomeButton(state: ConsoleUiState, onClick: () -> Unit) {
    val scope = state.sidebarPluginScope()
    val waiting = scope.sessions.count {
        it.engineId in scope.pluginEngineIds && !it.archived && it.state == SessionState.WAITING_PERMISSION
    }
    val summary = remember(scope.portals.size, scope.quickActions.size) {
        buildList {
            if (scope.portals.isNotEmpty()) add("${scope.portals.size} 个服务")
            if (scope.quickActions.isNotEmpty()) add("${scope.quickActions.size} 项快捷操作")
        }.joinToString(" · ")
    }
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("plugin_home_button"),
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgGreen.copy(alpha = 0.72f),
        contentColor = Everforest.Fg,
        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.35f)),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 7.dp).heightIn(min = 34.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Everforest.Green.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Home, null, tint = Everforest.Green, modifier = Modifier.size(16.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = scope.homeTitle,
                    fontSize = 13.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.BoldFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (summary.isNotEmpty()) {
                    Text(
                        text = summary,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = Everforest.Grey2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (waiting > 0) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Everforest.BgYellow,
                    border = BorderStroke(0.8.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
                ) {
                    Text(
                        text = "$waiting 待确认",
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldGold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
            Icon(Icons.Rounded.ChevronRight, null, tint = Everforest.Grey1, modifier = Modifier.size(17.dp))
        }
    }
}

@Composable
internal fun PluginDialogs(state: ConsoleUiState, store: ConsoleStore) {
    if (!state.hasEnteredWorkspace) return
    val action = state.activeQuickAction
    val panel = state.pluginPanel
    key(state.effectiveActiveHostId, state.viewerRole) {
        when {
            action != null -> QuickActionModalDialog(
                spec = action,
                busy = state.quickActionBusy,
                errorText = state.quickActionError,
                onSubmit = { store.submitQuickAction(action.id, it) },
                onDismiss = store::dismissQuickAction,
            )
            panel.receipt != null -> ActionReceiptDialog(state, panel.receipt, store)
            panel.homeOpen && state.hasPluginHome -> PluginHome(state, store)
        }
    }
}

@Composable
private fun ActionReceiptDialog(state: ConsoleUiState, receipt: ActionReceipt, store: ConsoleStore) {
    val result = receipt.result
    val portal = state.receiptTarget(result)
    val legacy = result.portalId == null && result.portalPath == null && result.url?.let(::isSafeExternalLink) == true
    val actionLabel = when {
        portal == null -> if (legacy) "打开链接" else null
        else -> result.actionLabel?.trim()?.takeIf { it.isNotEmpty() } ?: "打开${portal.title}"
    }
    ModalEscapeEffect(enabled = true, onDismiss = store::dismissActionReceipt)
    AlertDialog(
        modifier = Modifier.testTag("action_receipt"),
        containerColor = Everforest.Bg1,
        onDismissRequest = store::dismissActionReceipt,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.CheckCircle, null, tint = Everforest.Green)
                Text(receipt.title + "已完成", fontSize = 18.sp, color = Everforest.Fg, fontWeight = FontWeight.SemiBold)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(result.message, color = Everforest.Fg, fontSize = 15.sp, lineHeight = 23.sp)
                if (actionLabel == null && result.portalId != null) {
                    Text("当前无法打开对应应用", color = Everforest.Grey2, modifier = Modifier.padding(top = 8.dp))
                }
                if (actionLabel != null) {
                    Button(
                        onClick = store::openReceiptTarget,
                        colors = ButtonDefaults.buttonColors(containerColor = Everforest.Green, contentColor = Everforest.BgDim),
                        modifier = Modifier.padding(top = 16.dp).fillMaxWidth().testTag("receipt_open"),
                    ) { Text(actionLabel) }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = store::dismissActionReceipt) {
                Text(if (state.pluginPanel.homeOpen) "返回首页" else "关闭", color = Everforest.Fg)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                store.showPluginHome(false)
                store.addReceiptToDraft()
            }, modifier = Modifier.testTag("receipt_to_draft")) {
                Text("将回执加入草稿", color = Everforest.Green)
            }
        },
    )
}

@Composable
private fun PluginHome(state: ConsoleUiState, store: ConsoleStore) {
    val dismiss = { store.showPluginHome(false) }
    val panel = state.pluginPanel
    val portals = state.portals.filter { it.roles.isEmpty() || state.viewerRole in it.roles }
    val actions = state.quickActions.filter { it.roles.isEmpty() || state.viewerRole in it.roles }
    val pluginEngines = state.pluginEngineIds()
    val sessions = state.sessions.filter { it.engineId in pluginEngines && !it.archived }
        .sortedWith(
            compareByDescending<SessionMeta> { it.state == SessionState.WAITING_PERMISSION }
                .thenByDescending { it.updatedAt },
        )
        .take(3)
    var query by remember { mutableStateOf("") }
    val filter = query.trim()
    val filteredPortals = portals.filter { item ->
        filter.isEmpty() ||
            listOfNotNull(item.title, item.subtitle, item.category).any { it.contains(filter, ignoreCase = true) }
    }
    val filteredActions = actions.filter { action ->
        filter.isEmpty() ||
            listOfNotNull(action.title, action.description).any { it.contains(filter, ignoreCase = true) }
    }
    val pinned = filteredPortals.filter { it.id in panel.pinned }
    val recent = panel.recent.mapNotNull { id -> filteredPortals.find { it.id == id && id !in panel.pinned } }
    val pinnedOrRecentIds = (pinned.map { it.id } + recent.map { it.id }).toSet()
    val groups = filteredPortals
        .filterNot { it.id in pinnedOrRecentIds }
        .groupBy { it.category?.trim()?.ifBlank { null } ?: "其他应用" }
    val onlineCount = portals.count { it.health == PortalHealthState.ONLINE }
    val offlineCount = portals.count { it.health == PortalHealthState.OFFLINE }
    val headerSummary = buildList {
        if (portals.isNotEmpty()) add("${portals.size} 个服务")
        if (onlineCount > 0) add("$onlineCount 在线")
        if (offlineCount > 0) add("$offlineCount 离线")
        if (actions.isNotEmpty()) add("${actions.size} 项快捷操作")
    }.joinToString(" · ")

    ModalEscapeEffect(enabled = true, onDismiss = dismiss)
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .widthIn(max = 660.dp)
                .fillMaxWidth()
                .heightIn(max = 720.dp)
                .testTag("plugin_home"),
            shape = RoundedCornerShape(18.dp),
            color = Everforest.Bg0,
            contentColor = Everforest.Fg,
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val useTwoColumns = maxWidth >= 480.dp
                Column(modifier = Modifier.fillMaxWidth()) {
                    // ── Fixed Top Header & Optional Search Bar ──
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Everforest.BgGreen,
                                border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.35f)),
                                modifier = Modifier.size(34.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.Home,
                                        contentDescription = null,
                                        tint = Everforest.Green,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                Text(
                                    text = state.pluginHomeTitle(),
                                    fontSize = 18.sp,
                                    lineHeight = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Everforest.BoldFg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (headerSummary.isNotEmpty()) {
                                    Text(
                                        text = headerSummary,
                                        fontSize = 11.5.sp,
                                        lineHeight = 15.sp,
                                        color = Everforest.CommentGrey,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (portals.isNotEmpty()) {
                                HeaderActionIconButton(
                                    onClick = { store.refreshPortals() },
                                    enabled = !state.portalsRefreshing,
                                    testTag = "plugin_home_refresh",
                                ) {
                                    if (state.portalsRefreshing) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(15.dp),
                                            strokeWidth = 1.8.dp,
                                            color = Everforest.Green,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = "刷新应用状态",
                                            tint = Everforest.Grey2,
                                            modifier = Modifier.size(17.dp),
                                        )
                                    }
                                }
                            }
                            HeaderActionIconButton(
                                onClick = dismiss,
                                enabled = true,
                                testTag = "plugin_home_close",
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "关闭首页",
                                    tint = Everforest.Grey2,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }

                        if (panel.refreshFailed) {
                            Surface(
                                shape = RoundedCornerShape(9.dp),
                                color = Everforest.BgRed,
                                border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.4f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = Everforest.Red,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "状态刷新失败，已保留上次结果",
                                        color = Everforest.Fg,
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                        }

                        if (portals.size > 5) {
                            PluginHomeSearchBar(
                                query = query,
                                onQueryChange = { query = it },
                            )
                        }
                    }

                    HorizontalDivider(color = Everforest.Bg2)

                    // ── Scrollable Body ──
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (filteredActions.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                PluginHomeSectionHeader(
                                    title = "快捷操作",
                                    count = filteredActions.size,
                                    accent = Everforest.Green,
                                    icon = Icons.Rounded.Bolt,
                                )
                                QuickActionGrid(
                                    actions = filteredActions,
                                    useTwoColumns = useTwoColumns,
                                    onOpen = store::openQuickAction,
                                )
                            }
                        }

                        if (sessions.isNotEmpty() && filter.isEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                PluginHomeSectionHeader(
                                    title = "继续对话",
                                    count = sessions.size,
                                    accent = Everforest.Aqua,
                                    icon = Icons.Rounded.Forum,
                                )
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = Everforest.Bg1,
                                    border = BorderStroke(1.dp, Everforest.Bg2),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        sessions.forEachIndexed { idx, session ->
                                            if (idx > 0) {
                                                HorizontalDivider(
                                                    color = Everforest.Bg2.copy(alpha = 0.75f),
                                                    modifier = Modifier.padding(horizontal = 12.dp),
                                                )
                                            }
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        dismiss()
                                                        store.selectSession(session.id, state.effectiveActiveHostId)
                                                    }
                                                    .heightIn(min = 42.dp)
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                                            ) {
                                                EngineGlyphIcon(engineId = session.engineId, size = 15.dp)
                                                Text(
                                                    text = session.customTitle
                                                        ?: session.autoTitle
                                                        ?: session.title.ifBlank { "未命名对话" },
                                                    modifier = Modifier.weight(1f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = Everforest.Fg,
                                                )
                                                when (session.state) {
                                                    SessionState.WAITING_PERMISSION -> SessionStatusPill(
                                                        label = "待确认",
                                                        bg = Everforest.BgYellow,
                                                        fg = Everforest.BoldGold,
                                                    )
                                                    SessionState.RUNNING -> SessionStatusPill(
                                                        label = "进行中",
                                                        bg = Everforest.BgGreen,
                                                        fg = Everforest.Green,
                                                    )
                                                    else -> Icon(
                                                        imageVector = Icons.Rounded.ChevronRight,
                                                        contentDescription = null,
                                                        tint = Everforest.CommentGrey,
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (filter.isNotEmpty() && filteredPortals.isEmpty() && filteredActions.isEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = Everforest.Bg1,
                                border = BorderStroke(1.dp, Everforest.Bg2),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 22.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Search,
                                        contentDescription = null,
                                        tint = Everforest.CommentGrey,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Text(
                                        text = "没有匹配「$filter」的服务",
                                        fontSize = 13.sp,
                                        color = Everforest.Grey2,
                                    )
                                    TextButton(
                                        onClick = { query = "" },
                                        modifier = Modifier.testTag("home_search_reset"),
                                    ) {
                                        Text("清空搜索", color = Everforest.Green, fontSize = 12.5.sp)
                                    }
                                }
                            }
                        }

                        val hideSoleCategoryHeader = pinned.isEmpty() &&
                            recent.isEmpty() &&
                            groups.size == 1 &&
                            filter.isEmpty() &&
                            filteredActions.isEmpty() &&
                            sessions.isEmpty()
                        val sections = buildList {
                            if (pinned.isNotEmpty()) {
                                add(PortalSection("已置顶", pinned, Everforest.BoldGold, Icons.Rounded.Star, showHeader = true))
                            }
                            if (recent.isNotEmpty()) {
                                add(PortalSection("最近打开", recent, Everforest.Aqua, Icons.Rounded.History, showHeader = true))
                            }
                            for ((category, items) in groups) {
                                add(
                                    PortalSection(
                                        title = category,
                                        items = items,
                                        accent = Everforest.Grey2,
                                        icon = null,
                                        showHeader = !hideSoleCategoryHeader,
                                    ),
                                )
                            }
                        }
                        for (section in sections) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (section.showHeader) {
                                    PluginHomeSectionHeader(
                                        title = section.title,
                                        count = section.items.size,
                                        accent = section.accent,
                                        icon = section.icon,
                                    )
                                }
                                PortalCardGrid(
                                    items = section.items,
                                    pinnedIds = panel.pinned,
                                    useTwoColumns = useTwoColumns,
                                    onOpen = store::openPortalItem,
                                    onTogglePin = store::togglePinnedPortal,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class PortalSection(
    val title: String,
    val items: List<PortalItem>,
    val accent: Color,
    val icon: ImageVector?,
    val showHeader: Boolean,
)

@Composable
private fun HeaderActionIconButton(
    onClick: () -> Unit,
    enabled: Boolean,
    testTag: String,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(testTag),
    ) {
        Box(contentAlignment = Alignment.Center) {
            content()
        }
    }
}

@Composable
private fun PluginHomeSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = Everforest.CommentGrey,
                modifier = Modifier.size(16.dp),
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = "搜索服务、说明或分类…",
                        fontSize = 12.5.sp,
                        color = Everforest.Grey0,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = Everforest.Fg,
                    ),
                    cursorBrush = SolidColor(Everforest.Green),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_search"),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "清空搜索",
                    tint = Everforest.CommentGrey,
                    modifier = Modifier
                        .size(15.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") }
                        .testTag("home_search_clear"),
                )
            }
        }
    }
}

@Composable
private fun PluginHomeSectionHeader(
    title: String,
    count: Int,
    accent: Color,
    icon: ImageVector?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(13.5.dp),
            )
        }
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = accent,
        )
        Text(
            text = "$count",
            fontSize = 11.sp,
            color = Everforest.CommentGrey,
        )
    }
}

@Composable
private fun SessionStatusPill(
    label: String,
    bg: Color,
    fg: Color,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bg,
        border = BorderStroke(0.8.dp, fg.copy(alpha = 0.4f)),
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun QuickActionGrid(
    actions: List<QuickActionSpec>,
    useTwoColumns: Boolean,
    onOpen: (QuickActionSpec) -> Unit,
) {
    if (actions.size <= 2) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (action in actions) {
                QuickActionCard(
                    action = action,
                    onClick = { onOpen(action) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    } else if (useTwoColumns) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (rowItems in actions.chunked(2)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (action in rowItems) {
                        QuickActionCard(
                            action = action,
                            onClick = { onOpen(action) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (rowItems.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (action in actions) {
                QuickActionCard(
                    action = action,
                    onClick = { onOpen(action) },
                    modifier = Modifier.widthIn(min = 156.dp, max = 210.dp),
                )
            }
        }
    }
}

@Composable
private fun QuickActionCard(
    action: QuickActionSpec,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = Everforest.BgGreen.copy(alpha = 0.52f),
        contentColor = Everforest.Fg,
        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.35f)),
        modifier = modifier
            .heightIn(min = 54.dp)
            .clip(RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .testTag("home_action_${action.id}"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Everforest.Green.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = quickActionIcon(action.icon),
                    contentDescription = null,
                    tint = Everforest.Green,
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = action.title,
                    fontSize = 13.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.BoldFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val desc = action.description?.trim()?.takeIf { it.isNotEmpty() }
                if (desc != null) {
                    Text(
                        text = desc,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = Everforest.Grey2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = Everforest.Green.copy(alpha = 0.78f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun PortalCardGrid(
    items: List<PortalItem>,
    pinnedIds: Set<String>,
    useTwoColumns: Boolean,
    onOpen: (PortalItem) -> Unit,
    onTogglePin: (String) -> Unit,
) {
    if (useTwoColumns) {
        Column(
            modifier = Modifier.fillMaxWidth().testTag("plugin_home_grid_2col"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (rowItems in items.chunked(2)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (item in rowItems) {
                        PortalCard(
                            item = item,
                            pinned = item.id in pinnedIds,
                            compactSubtitle = true,
                            onOpen = { onOpen(item) },
                            onTogglePin = { onTogglePin(item.id) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (rowItems.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            for (item in items) {
                PortalCard(
                    item = item,
                    pinned = item.id in pinnedIds,
                    compactSubtitle = false,
                    onOpen = { onOpen(item) },
                    onTogglePin = { onTogglePin(item.id) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun PortalCard(
    item: PortalItem,
    pinned: Boolean,
    compactSubtitle: Boolean,
    onOpen: () -> Unit,
    onTogglePin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val iconTint = portalIconTint(item.icon)
    val healthDotColor = when (item.health) {
        PortalHealthState.ONLINE -> Everforest.Green
        PortalHealthState.OFFLINE -> Everforest.Red
        PortalHealthState.UNKNOWN, null -> null
    }
    Surface(
        modifier = modifier.heightIn(min = 62.dp),
        color = Everforest.Bg1,
        contentColor = Everforest.Fg,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (pinned) Everforest.BoldGold.copy(alpha = 0.38f) else Everforest.Bg2,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onOpen)
                    .testTag("home_portal_${item.id}")
                    .padding(start = 11.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(modifier = Modifier.size(36.dp)) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = iconTint.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, iconTint.copy(alpha = 0.28f)),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = portalIcon(item.icon),
                                contentDescription = null,
                                tint = iconTint,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    if (healthDotColor != null) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(Everforest.Bg1)
                                .padding(1.5.dp)
                                .clip(CircleShape)
                                .background(healthDotColor),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = item.title,
                            fontSize = 13.5.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (item.requireBiometric) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = "需要身份验证",
                                tint = Everforest.BoldGold,
                                modifier = Modifier.size(12.5.dp),
                            )
                        }
                        if (item.health == PortalHealthState.OFFLINE) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = Everforest.BgRed,
                            ) {
                                Text(
                                    text = "离线",
                                    fontSize = 9.5.sp,
                                    lineHeight = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Everforest.Red,
                                    modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    val subtitle = item.subtitle?.trim()?.takeIf { it.isNotEmpty() }
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            color = Everforest.CommentGrey,
                            maxLines = if (compactSubtitle) 1 else 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            IconButton(
                onClick = onTogglePin,
                modifier = Modifier
                    .size(38.dp)
                    .padding(end = 4.dp)
                    .testTag("pin_${item.id}"),
            ) {
                Icon(
                    imageVector = if (pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    contentDescription = if (pinned) "取消置顶${item.title}" else "置顶${item.title}",
                    modifier = Modifier.size(17.dp),
                    tint = if (pinned) Everforest.BoldGold else Everforest.Grey0,
                )
            }
        }
    }
}
