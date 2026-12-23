package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.protocol.SearchMatchRole
import dev.lework.protocol.SharePreviewParams
import dev.lework.protocol.SharedMessage
import dev.lework.store.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Observe just availability here, not every streamed delta in either shell. */
@Composable
internal fun rememberShareAction(store: ConsoleStore, state: ConsoleUiState): (() -> Unit)? {
    val session = state.activeSession ?: return null
    val hubId = state.effectiveActiveHostId ?: return null
    if (SHARE_CAPABILITY !in state.hubCapabilities || state.connectionStatus != ConnectionStatus.CONNECTED) return null
    val available by remember(store, hubId, session.id) {
        store.activeTranscript.map { transcript ->
            transcript.hasMoreBefore || transcript.items.any {
                (it is ChatTimelineItem.User && it.text.isNotBlank()) ||
                    (it is ChatTimelineItem.Assistant && !it.isProgress && it.text.isNotBlank())
            }
        }.distinctUntilChanged()
    }.collectAsState(false)
    if (!available) return null
    return { store.sharing.preview(SharePreviewParams(hubId, session.id)) }
}

@Composable
internal fun ConversationShareDialog(store: ConsoleStore, state: ConsoleUiState) {
    val sharing = store.sharing
    val panel = sharing.panel.collectAsState().value
    val detectedClipboard = sharing.detectedClipboardShare.collectAsState().value
    if (panel == null) {
        if (detectedClipboard != null) {
            ClipboardSharePromptDialog(
                detected = detectedClipboard,
                hostDisplayName = state.hostDisplayNameFor(detectedClipboard.ref.hubId),
                onOpen = sharing::confirmDetectedClipboardShare,
                onPairAnotherHost = {
                    sharing.dismissDetectedClipboardShare()
                    store.preparePairAnotherHost()
                },
                onDismiss = sharing::dismissDetectedClipboardShare,
            )
        }
        return
    }
    val snapshot = panel as? SharePanel.Snapshot
    val preview = panel as? SharePanel.Preview
    val hasMessages = snapshot != null || !preview?.data?.messages.isNullOrEmpty()
    var confirmRevoke by remember(snapshot?.ref) { mutableStateOf(false) }
    val dismiss: () -> Unit = { if (confirmRevoke) confirmRevoke = false else sharing.dismiss() }
    ModalEscapeEffect(onDismiss = dismiss)
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(16.dp).widthIn(max = 660.dp).fillMaxWidth()
                .then(if (hasMessages) Modifier.fillMaxHeight(0.9f) else Modifier)
                .dialogEscapeDismiss(dismiss).testTag("conversation_share_dialog"),
            color = Everforest.Bg0, shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            when {
                                preview != null -> "分享对话"
                                snapshot?.data?.canRevoke == true -> "已分享的对话"
                                else -> "对话分享"
                            },
                            fontWeight = FontWeight.SemiBold, color = Everforest.BoldFg, fontSize = 18.sp,
                        )
                        val hub = snapshot?.ref?.hubId ?: preview?.source?.hubId
                        state.hostDisplayNameFor(hub)?.let {
                            Text(it, fontSize = 12.sp, color = Everforest.Grey2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    IconButton(onClick = dismiss, modifier = Modifier.testTag("share_close")) {
                        Icon(Icons.Rounded.Close, "关闭", tint = Everforest.Grey2)
                    }
                }
                when (panel) {
                    SharePanel.Loading -> ShareNotice("正在加载对话…", loading = true)
                    SharePanel.Revoked -> ShareNotice("已撤销分享，原对话不受影响。")
                    is SharePanel.Error -> ShareNotice(panel.message, retry = panel.retry)
                    is SharePanel.Preview -> SharePreviewContent(panel, sharing::create)
                    is SharePanel.Snapshot -> {
                        val expires = formatMessageTimestamp(panel.data.expiresAt)
                        Text("只读快照 · $expires 到期", color = Everforest.Aqua, fontSize = 13.sp)
                        ShareMessages(panel.data.messages)
                        if (confirmRevoke) {
                            Text("撤销后，所有人都不能再用此链接打开对话。已读或复制的内容无法收回。", color = Everforest.Fg, fontSize = 13.sp)
                            Row(Modifier.align(Alignment.End)) {
                                TextButton(onClick = dismiss) { Text("取消") }
                                TextButton(onClick = { confirmRevoke = false; sharing.revoke() }) {
                                    Text("确认撤销", color = Everforest.Red)
                                }
                            }
                        } else {
                            if (panel.copyFailed) {
                                Text("复制失败，请长按或选中链接手动复制。", color = Everforest.Orange, fontSize = 12.sp)
                                SelectionContainer { Text(panel.ref.link(), color = Everforest.Fg, fontSize = 12.sp) }
                            } else if (panel.data.canRevoke) {
                                Text("对方复制链接后打开 Lework 即可识别查看，也可粘贴到侧栏搜索框。", color = Everforest.Grey2, fontSize = 12.sp)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (panel.data.canRevoke) TextButton(onClick = { confirmRevoke = true }, enabled = !panel.revoking) {
                                    Text(if (panel.revoking) "正在撤销…" else "撤销分享", color = Everforest.Orange)
                                }
                                Spacer(Modifier.weight(1f))
                                Button(onClick = sharing::copyLink, enabled = !panel.revoking, modifier = Modifier.testTag("share_copy")) {
                                    Text(if (panel.copied) "已复制" else "复制链接")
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
private fun ColumnScope.SharePreviewContent(panel: SharePanel.Preview, onCreate: (Set<Int>) -> Unit) {
    val messages = panel.data.messages
    if (messages.isEmpty()) {
        ShareNotice("这段对话还没有可分享的文字。图片、附件和工具记录不会被分享。")
        return
    }
    val all = remember(panel.data) { messages.indices.toSet() }
    var selected by remember(panel.data) { mutableStateOf(all) }
    Text("已连接这台主机的人可凭链接查看所选文字，7 天内有效。不会分享附件、工具记录或后续消息。",
        color = Everforest.Grey2, fontSize = 13.sp, lineHeight = 19.sp)
    if (panel.data.truncated) Text("对话较长，仅分享下方预览中选中的内容。", color = Everforest.BoldGold, fontSize = 12.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("已选 ${selected.size} / ${messages.size} 条", color = Everforest.Aqua, fontSize = 13.sp)
        Spacer(Modifier.weight(1f))
        TextButton(enabled = !panel.creating, onClick = { selected = if (selected == all) emptySet() else all }) {
            Text(if (selected == all) "取消全选" else "全选")
        }
    }
    ShareMessages(messages, selected, !panel.creating) { index ->
        selected = if (index in selected) selected - index else selected + index
    }
    Button(
        enabled = selected.isNotEmpty() && !panel.creating,
        onClick = { onCreate(selected) },
        modifier = Modifier.align(Alignment.End).testTag("share_create"),
    ) { Text(if (panel.creating) "正在创建…" else "创建并复制链接") }
}

@Composable
private fun ColumnScope.ShareMessages(
    messages: List<SharedMessage>,
    selected: Set<Int>? = null,
    enabled: Boolean = true,
    onToggle: (Int) -> Unit = {},
) {
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth(),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        itemsIndexed(messages) { index, message ->
            val user = message.role == SearchMatchRole.USER
            val checked = selected == null || index in selected
            Surface(color = if (user) Everforest.BgGreen else Everforest.Bg1, shape = RoundedCornerShape(12.dp)) {
                val row = Modifier.fillMaxWidth().testTag("share_message_$index")
                Row(if (selected == null) row else row.toggleable(checked, enabled, Role.Checkbox) { onToggle(index) }) {
                    if (selected != null) Checkbox(checked = checked, enabled = enabled, onCheckedChange = null, modifier = Modifier.padding(start = 12.dp, top = 12.dp))
                    Column(Modifier.weight(1f).padding(12.dp)) {
                        Text(if (user) "提问" else "回答", color = if (user) Everforest.CodeGreen else Everforest.BoldGold,
                            fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(5.dp))
                        // Plain text only: never resolve Markdown files, images, commands or links on another user's host.
                        val body = @Composable { Text(message.text, color = if (checked) Everforest.Fg else Everforest.Grey2, fontSize = 15.sp, lineHeight = 23.sp) }
                        if (selected == null) SelectionContainer { body() } else body()
                    }
                }
            }
        }
    }
}

@Composable
private fun ClipboardSharePromptDialog(
    detected: DetectedClipboardShare,
    hostDisplayName: String?,
    onOpen: () -> Unit,
    onPairAnotherHost: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalEscapeEffect(onDismiss = onDismiss)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        modifier = Modifier.testTag("clipboard_share_prompt_dialog"),
        title = {
            Text(
                text = "检测到对话分享",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = if (hostDisplayName != null) {
                        "剪贴板中有一条来自主机「$hostDisplayName」的对话分享。"
                    } else {
                        "剪贴板中有一条对话分享链接，但尚未连接对应的 Lework Hub 主机。"
                    },
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = Everforest.Fg,
                )
                Text(
                    text = if (hostDisplayName != null) {
                        "将以只读快照打开，不会切换当前会话或影响草稿。"
                    } else {
                        "请先在 Lework 中连接分享所在的主机，再打开链接。"
                    },
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = Everforest.Grey1,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = if (hostDisplayName != null) onOpen else onPairAnotherHost,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Everforest.Green,
                    contentColor = Everforest.BgDim,
                ),
                modifier = Modifier.testTag(
                    if (hostDisplayName != null) "clipboard_share_open_btn" else "clipboard_share_pair_btn",
                ),
            ) {
                Text(
                    text = if (hostDisplayName != null) "查看分享" else "去连接主机",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("clipboard_share_dismiss_btn"),
            ) {
                Text("忽略", color = Everforest.Grey1)
            }
        },
    )
}

@Composable
private fun ShareNotice(text: String, loading: Boolean = false, retry: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (loading) {
            CircularProgressIndicator(Modifier.size(22.dp), color = Everforest.Green)
            Spacer(Modifier.width(12.dp))
        }
        Text(text, modifier = Modifier.weight(1f), color = Everforest.Fg, fontSize = 14.sp, lineHeight = 22.sp)
        if (retry != null) TextButton(onClick = retry) { Text("重试") }
    }
}
