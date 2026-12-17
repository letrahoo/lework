package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.lework.protocol.*
import dev.lework.security.isSafeExternalLink
import dev.lework.store.*

@Composable
internal fun PluginHomeButton(state: ConsoleUiState, onClick: () -> Unit) {
    val scope = state.sidebarPluginScope()
    val waiting = scope.sessions.count {
        it.engineId in scope.pluginEngineIds && !it.archived && it.state == SessionState.WAITING_PERMISSION
    }
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("plugin_home_button"),
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgGreen,
        contentColor = Everforest.Fg,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp).heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.Home, null, tint = Everforest.Green, modifier = Modifier.size(18.dp))
            Text(scope.homeTitle, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (waiting > 0) Text("$waiting 待确认", fontSize = 12.sp, color = Everforest.Fg)
            Icon(Icons.Rounded.ChevronRight, null, modifier = Modifier.size(18.dp))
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
        .sortedWith(compareByDescending<SessionMeta> { it.state == SessionState.WAITING_PERMISSION }
            .thenByDescending { it.updatedAt }).take(3)
    var query by remember { mutableStateOf("") }
    val filter = query.trim()
    val filtered = portals.filter { item ->
        listOfNotNull(item.title, item.subtitle, item.category).any { it.contains(filter, ignoreCase = true) }
    }
    val pinned = filtered.filter { it.id in panel.pinned }
    val recent = panel.recent.mapNotNull { id -> filtered.find { it.id == id && id !in panel.pinned } }
    val groups = (filtered - pinned.toSet() - recent.toSet()).groupBy { it.category?.ifBlank { null } ?: "其他应用" }
    ModalEscapeEffect(enabled = true, onDismiss = dismiss)
    Dialog(onDismissRequest = dismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(max = 680.dp).testTag("plugin_home"),
            shape = RoundedCornerShape(18.dp),
            color = Everforest.Bg1,
            contentColor = Everforest.Fg,
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state.pluginHomeTitle(), fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    if (portals.isNotEmpty()) {
                        IconButton(onClick = { store.refreshPortals() }, enabled = !state.portalsRefreshing) {
                            if (state.portalsRefreshing) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Everforest.Green)
                            } else Icon(Icons.Rounded.Refresh, "刷新应用状态")
                        }
                    }
                    IconButton(onClick = dismiss, modifier = Modifier.testTag("plugin_home_close")) {
                        Icon(Icons.Rounded.Close, "关闭首页")
                    }
                }
                if (panel.refreshFailed) Text("状态刷新失败，已保留上次结果", color = Everforest.Red, fontSize = 13.sp)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    if (actions.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (action in actions) {
                                FilledTonalButton(
                                    onClick = { store.openQuickAction(action) },
                                    modifier = Modifier.testTag("home_action_${action.id}"),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = Everforest.BgGreen, contentColor = Everforest.Fg,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Icon(
                                        quickActionIcon(action.icon),
                                        null, Modifier.size(18.dp), tint = Everforest.Green,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(action.title)
                                }
                            }
                        }
                    }
                    if (sessions.isNotEmpty() && filter.isEmpty()) {
                        SectionLabel("继续对话")
                        for (session in sessions) {
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    dismiss()
                                    store.selectSession(session.id, state.effectiveActiveHostId)
                                }.heightIn(min = 44.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    session.customTitle ?: session.autoTitle ?: session.title.ifBlank { "未命名对话" },
                                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    fontSize = 14.sp,
                                )
                                when (session.state) {
                                    SessionState.WAITING_PERMISSION -> Text("待确认", color = Everforest.BoldGold)
                                    SessionState.RUNNING -> Text("进行中", color = Everforest.Green)
                                    else -> Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                    if (portals.size > 5) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it }, singleLine = true,
                            placeholder = { Text("搜索应用或分类", color = Everforest.Grey2) },
                            leadingIcon = { Icon(Icons.Rounded.Search, null) },
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp).testTag("home_search"),
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = Everforest.Fg, unfocusedTextColor = Everforest.Fg,
                                focusedBorderColor = Everforest.Green, unfocusedBorderColor = Everforest.Bg3,
                                cursorColor = Everforest.Green,
                            ),
                        )
                    }
                    if (filtered.isEmpty() && filter.isNotEmpty()) {
                        Text("没有匹配的应用", modifier = Modifier.padding(vertical = 16.dp))
                    }
                    val sections = listOf("已置顶" to pinned, "最近打开" to recent) + groups.toList()
                    for ((title, items) in sections) {
                        if (items.isEmpty()) continue
                        SectionLabel(title)
                        for (item in items) {
                            PortalRow(item, item.id in panel.pinned, store)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(label: String) {
    Text(
        label, fontWeight = FontWeight.SemiBold, color = Everforest.Green, fontSize = 13.sp,
        modifier = Modifier.padding(top = 16.dp, bottom = 5.dp),
    )
}

@Composable
private fun PortalRow(item: PortalItem, pinned: Boolean, store: ConsoleStore) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        color = Everforest.Bg2, contentColor = Everforest.Fg, shape = RoundedCornerShape(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.weight(1f).clickable { store.openPortalItem(item) }
                    .testTag("home_portal_${item.id}").padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (item.requireBiometric) Icon(Icons.Rounded.Lock, "需要身份验证", Modifier.size(14.dp))
                    Text(
                        item.title, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    when (item.health) {
                        PortalHealthState.ONLINE -> Text("在线", color = Everforest.Green, fontSize = 12.sp)
                        PortalHealthState.OFFLINE -> Text("离线", color = Everforest.Red, fontSize = 12.sp)
                        else -> Unit
                    }
                }
                if (!item.subtitle.isNullOrBlank()) {
                    Text(item.subtitle, fontSize = 12.sp, color = Everforest.Grey2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(onClick = { store.togglePinnedPortal(item.id) }, modifier = Modifier.testTag("pin_${item.id}")) {
                Icon(
                    if (pinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    if (pinned) "取消置顶${item.title}" else "置顶${item.title}",
                    modifier = Modifier.size(19.dp), tint = if (pinned) Everforest.BoldGold else Everforest.Grey2,
                )
            }
        }
    }
}
