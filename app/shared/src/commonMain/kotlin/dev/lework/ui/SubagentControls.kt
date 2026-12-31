package dev.lework.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Shared by the mobile and desktop inspector; history remains inspectable but never actionable. */
@Composable
internal fun SubagentControls(state: ConsoleUiState, store: ConsoleStore, childId: String) {
    val parentId = state.activeSessionId ?: return
    val hostId = state.effectiveActiveHostId
    key(hostId, parentId, childId) {
        val child = state.controllableSubagent(childId)
        val token = child?.stopToken
        val scope = rememberCoroutineScope()
        var confirmToken by remember { mutableStateOf<String?>(null) }
        var stopping by remember { mutableStateOf(false) }
        var notice by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf(false) }
        LaunchedEffect(token) {
            if (token != null) notice = null
            if (token != confirmToken) confirmToken = null
        }
        if (token != null || stopping || notice != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(notice.orEmpty(), Modifier.weight(1f), color = if (error) Everforest.SoftRed else Everforest.Green)
                if (token != null || stopping) TextButton(onClick = { confirmToken = token }, enabled = !stopping,
                    modifier = Modifier.testTag("stop_subagent")) {
                    Text(if (stopping) "正在停止…" else "停止此子任务", color = Everforest.SoftRed)
                }
            }
        }
        if (token != null && confirmToken == token) {
            val dismiss = { confirmToken = null }
            ModalEscapeEffect(onDismiss = dismiss)
            AlertDialog(onDismissRequest = dismiss, containerColor = Everforest.Bg1,
                title = { Text("停止「${child.title}」？") },
                text = { Text("主会话、其他并行子任务和待发消息都会保留。此子任务正在等待的下级任务也可能停止。") },
                dismissButton = { TextButton(onClick = dismiss) { Text("继续运行") } },
                confirmButton = { TextButton(onClick = {
                    dismiss()
                    stopping = true
                    notice = null
                    scope.launch {
                        try {
                            store.stopInspectedSubagent(hostId, parentId, childId, token)
                            error = false
                            notice = "已停止此子任务。"
                        } catch (ce: CancellationException) { throw ce }
                        catch (t: Throwable) { error = true; notice = t.message ?: "未确认子任务已停止。" }
                        finally { stopping = false }
                    }
                }, modifier = Modifier.testTag("confirm_stop_subagent")) { Text("确认停止", color = Everforest.SoftRed) } },
            )
        }
        val request = state.inspectedSubagentTranscript.pendingPermissions.lastOrNull()
        if (child != null && request != null) key(request.requestId) {
            var busy by remember { mutableStateOf(false) }
            var failure by remember { mutableStateOf<String?>(null) }
            fun respond(option: String?, text: String?, options: List<String>?) {
                if (busy) return
                busy = true
                failure = null
                scope.launch {
                    try { store.answerInspectedSubagent(hostId, parentId, childId, request.requestId, option, text, options) }
                    catch (ce: CancellationException) { throw ce }
                    catch (t: Throwable) { failure = t.message ?: "未能提交，请重新查看子任务。" }
                    finally { busy = false }
                }
            }
            InlineApprovalBanner(permission = request, isSubmitting = busy, errorText = failure,
                onDecision = { _, option, _ -> respond(option, null, null) },
                onCustomAnswer = { _, text, _ -> respond("__custom__", text, null) },
                onMultiSelectSubmit = { _, options, text, _ -> respond(options.firstOrNull() ?: if (!text.isNullOrBlank()) "__custom__" else null, text, options) })
        }
    }
}
