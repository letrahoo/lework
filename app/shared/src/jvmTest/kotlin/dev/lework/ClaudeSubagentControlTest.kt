package dev.lework

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.transport.HubTransport
import dev.lework.ui.SubagentControls
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ClaudeSubagentControlTest {
    private val child = SubagentSummary(id = "live:claude-subagent:one", title = "检查依赖", state = SessionState.RUNNING,
        updatedAt = 1, stopToken = "current-delegation")
    private val parent = SessionMeta(id = "root", engineId = "claude", title = "处理任务", cwd = "/project",
        createdAt = 1, updatedAt = 1, lastSeq = -1, state = SessionState.IDLE, subagents = listOf(child))

    @Test
    fun requiresCurrentMembershipAndWritableConnectedOwner() {
        val state = ConsoleUiState(connectionStatus = ConnectionStatus.CONNECTED, sessions = listOf(parent),
            activeSessionId = parent.id, inspectedSubagent = child)
        assertEquals(child, state.controllableSubagent(child.id)) // an idle parent can have running children
        assertNull(state.copy(viewerRole = ViewerRole.VIEWER).controllableSubagent(child.id))
        assertNull(state.copy(connectionStatus = ConnectionStatus.RECONNECTING).controllableSubagent(child.id))
        for (p in listOf(parent.copy(archived = true), parent.copy(subagents = emptyList()),
            parent.copy(subagents = listOf(child.copy(state = SessionState.CLOSED))))) {
            assertNull(state.copy(sessions = listOf(p)).controllableSubagent(child.id))
        }
        val disk = child.copy(id = "host:claude-subagent:root:agent-one")
        assertNull(state.copy(inspectedSubagent = disk, sessions = listOf(parent.copy(subagents = listOf(disk)))).controllableSubagent(disk.id))
    }

    @Test
    fun requiresConfirmationAndShowsTheHubResultWithoutCancellingTheRoot() = runComposeUiTest {
        JvmPlatformTestHooks.reset()
        val fake = FakeHubTransport().also { it.sessions.add(parent) }
        val sent = mutableListOf<List<String>>()
        val transport = object : HubTransport by fake {
            override suspend fun stopSubagent(sessionId: String, subagentId: String, stopToken: String) {
                sent.add(listOf(sessionId, subagentId, stopToken))
                error("子任务已自行结束")
            }
            override suspend fun cancelSession(sessionId: String): Unit = error("不能取消主会话")
        }
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            val state by store.state.collectAsState()
            SubagentControls(state, store, child.id)
        }
        runOnIdle { store.bootstrapOrConnect() }; waitForIdle()
        runOnIdle { store.selectSession(parent.id) }; waitForIdle()
        runOnIdle { store.openSubagentInspector(child) }; waitForIdle()
        onNodeWithTag("stop_subagent").performClick()
        onNodeWithText("继续运行").performClick()
        assertTrue(sent.isEmpty())
        onNodeWithTag("stop_subagent").performClick()
        onNodeWithTag("confirm_stop_subagent").performClick()
        waitForIdle()
        assertEquals(listOf(listOf(parent.id, child.id, child.stopToken!!)), sent)
        onNodeWithText("子任务已自行结束").assertExists()
        onNodeWithText("已停止此子任务。").assertDoesNotExist()
    }
}
