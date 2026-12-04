@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    androidx.compose.ui.test.ExperimentalTestApi::class,
)

package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import dev.lework.ui.AutomationScheduleDraft
import dev.lework.ui.AutomationSchedulePreset
import dev.lework.ui.AutomationsSheet
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.buildScheduleFromDraft
import dev.lework.ui.describeAutomationScheduleZh
import dev.lework.ui.parseScheduleToDraft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AutomationsTest {

    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun scheduleDraftRoundTripsPresetsAndFormatsChineseLabels() {
        val weekdays = buildScheduleFromDraft(
            AutomationScheduleDraft(
                preset = AutomationSchedulePreset.WEEKDAYS,
                hour = 9,
                minute = 30,
            ),
            timezone = "Asia/Shanghai",
        )
        assertEquals(AutomationScheduleKind.RECURRING, weekdays.kind)
        assertEquals("30 9 * * 1-5", weekdays.cron)
        assertEquals("每个工作日 09:30", describeAutomationScheduleZh(weekdays))

        val parsed = parseScheduleToDraft(weekdays)
        assertEquals(AutomationSchedulePreset.WEEKDAYS, parsed.preset)
        assertEquals(9, parsed.hour)
        assertEquals(30, parsed.minute)

        val hourly = buildScheduleFromDraft(
            AutomationScheduleDraft(
                preset = AutomationSchedulePreset.HOURLY,
                minute = 0,
                hourlyInterval = 4,
            ),
            timezone = "Asia/Shanghai",
        )
        assertEquals("0 */4 * * *", hourly.cron)
        assertEquals("每 4 小时", describeAutomationScheduleZh(hourly))
    }

    @Test
    fun protocolJsonDecodesAutomationNotifications() {
        val raw = """
            {
              "jsonrpc": "2.0",
              "method": "automation.runUpdated",
              "params": {
                "run": {
                  "id": "run_101",
                  "automationId": "auto_1",
                  "automationName": "每日巡检",
                  "trigger": "schedule",
                  "status": "needs_attention",
                  "sessionId": "sess_101",
                  "cwd": "/repo",
                  "changedFilesCount": 2,
                  "summary": "发现 2 处变更需要确认",
                  "needsReview": true,
                  "startedAt": 1764811800000
                },
                "inboxCount": 1,
                "runningCount": 0
              }
            }
        """.trimIndent()
        val frame = decodeIncomingRpcFrame(raw)
        assertTrue(frame is IncomingRpcFrame.AutomationRunUpdated)
        assertEquals("run_101", frame.notification.run.id)
        assertEquals(AutomationRunStatus.NEEDS_ATTENTION, frame.notification.run.status)
        assertEquals(1, frame.notification.inboxCount)
    }

    @Test
    fun consoleStoreLoadsRunsUpdatesAndGracefullyDegradesOnOlderHub() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val base = FakeHubTransport()
            val autoUpdates = MutableSharedFlow<AutomationUpdatedNotification>(extraBufferCapacity = 8)
            val runUpdates = MutableSharedFlow<AutomationRunUpdatedNotification>(extraBufferCapacity = 8)
            val stored = mutableListOf<AutomationDefinition>()
            val storedRuns = mutableListOf<AutomationRun>()

            val transport = object : HubTransport by base {
                override val automationUpdates: SharedFlow<AutomationUpdatedNotification> = autoUpdates.asSharedFlow()
                override val automationRunUpdates: SharedFlow<AutomationRunUpdatedNotification> = runUpdates.asSharedFlow()

                override suspend fun connectAndHello(
                    wsUrl: String,
                    token: String,
                    platformName: String,
                ): HubHelloResult {
                    val res = base.connectAndHello(wsUrl, token, platformName)
                    return res.copy(capabilities = res.capabilities + "feature.automations.v1")
                }

                override suspend fun listAutomations(): AutomationListResult =
                    AutomationListResult(
                        automations = stored.toList(),
                        inboxCount = storedRuns.count { it.needsReview && it.reviewedAt == null },
                        runningCount = 0,
                        hostTimezone = "Asia/Shanghai",
                    )

                override suspend fun upsertAutomation(input: AutomationInput): AutomationUpsertResult {
                    val def = AutomationDefinition(
                        id = input.id ?: "auto_new_1",
                        name = input.name,
                        prompt = input.prompt,
                        enabled = input.enabled ?: true,
                        schedule = input.schedule,
                        cwd = input.cwd,
                        mode = input.mode ?: SessionMode.AUTO,
                        workspaceStrategy = input.workspaceStrategy ?: AutomationWorkspaceStrategy.WORKTREE,
                    )
                    stored.removeAll { it.id == def.id }
                    stored.add(def)
                    return AutomationUpsertResult(automation = def, automations = stored.toList())
                }

                override suspend fun listAutomationRuns(
                    automationId: String?,
                    onlyInbox: Boolean?,
                    limit: Int?,
                ): AutomationRunsResult =
                    AutomationRunsResult(
                        runs = storedRuns.toList(),
                        inboxCount = storedRuns.count { it.needsReview && it.reviewedAt == null },
                    )

                override suspend fun markAutomationRunReviewed(
                    runId: String?,
                    all: Boolean?,
                ): AutomationMarkReviewedResult {
                    val updatedIds = mutableListOf<String>()
                    for (i in storedRuns.indices) {
                        val r = storedRuns[i]
                        if (r.needsReview && (all == true || r.id == runId)) {
                            storedRuns[i] = r.copy(needsReview = false, reviewedAt = 123456L)
                            updatedIds.add(r.id)
                        }
                    }
                    return AutomationMarkReviewedResult(
                        ok = true,
                        inboxCount = storedRuns.count { it.needsReview && it.reviewedAt == null },
                        updatedRunIds = updatedIds,
                    )
                }
            }

            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            var saved = false
            store.upsertAutomation(
                AutomationInput(
                    name = "每日回归",
                    prompt = "跑单测",
                    schedule = AutomationSchedule(kind = AutomationScheduleKind.RECURRING, cron = "30 8 * * 1-5"),
                    cwd = "/repo",
                ),
            ) {
                saved = true
            }
            runCurrent()
            assertTrue(saved)
            assertEquals(1, store.state.value.automations.size)
            assertEquals("Asia/Shanghai", store.state.value.automationHostTimezone)

            // Push live run notification into Inbox
            val liveRun = AutomationRun(
                id = "run_live_1",
                automationId = "auto_new_1",
                automationName = "每日回归",
                trigger = AutomationTriggerSource.SCHEDULE,
                status = AutomationRunStatus.NEEDS_ATTENTION,
                sessionId = "sess_live_1",
                cwd = "/repo",
                summary = "发现 1 个失败用例",
                needsReview = true,
                startedAt = 1764811800000L,
            )
            storedRuns.add(liveRun)
            runUpdates.emit(AutomationRunUpdatedNotification(run = liveRun, inboxCount = 1, runningCount = 0))
            runCurrent()
            assertEquals(1, store.state.value.automationInboxCount)
            assertEquals(1, store.state.value.automationRuns.size)

            // Mark reviewed clears Inbox
            store.markAutomationRunReviewed(runId = "run_live_1")
            runCurrent()
            assertEquals(0, store.state.value.automationInboxCount)
            assertFalse(store.state.value.automationRuns.first().needsReview)

            // Older Hub returning METHOD_NOT_FOUND sets automationSupported = false without crashing
            val legacyTransport = object : HubTransport by FakeHubTransport() {
                override suspend fun listAutomations(): AutomationListResult {
                    throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "Unknown method: automation.list")
                }
            }
            val legacyStore = ConsoleStore(scope, legacyTransport)
            legacyStore.bootstrapOrConnect()
            runCurrent()
            legacyStore.refreshAutomations()
            runCurrent()
            assertFalse(legacyStore.state.value.automationSupported)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun automationsSheetCreatesFromTemplateAndGuardsDeletionAndInboxReview() = runComposeUiTest {
        var createdInput: AutomationInput? = null
        var deletedId: String? = null
        var openedSessionId: String? = null
        var markedAll = false

        val existingTask = AutomationDefinition(
            id = "auto_existing",
            name = "工作日回归测试",
            prompt = "运行核心单测",
            enabled = true,
            schedule = AutomationSchedule(kind = AutomationScheduleKind.RECURRING, cron = "30 8 * * 1-5"),
            cwd = "/Users/dev/lework",
            mode = SessionMode.AUTO,
            workspaceStrategy = AutomationWorkspaceStrategy.WORKTREE,
        )
        val inboxRun = AutomationRun(
            id = "run_inbox_1",
            automationId = "auto_existing",
            automationName = "工作日回归测试",
            trigger = AutomationTriggerSource.SCHEDULE,
            status = AutomationRunStatus.NEEDS_ATTENTION,
            sessionId = "sess_auto_run_1",
            cwd = "/Users/dev/lework",
            changedFilesCount = 1,
            summary = "修复了 1 个边界失败测试",
            needsReview = true,
            startedAt = 1764811800000L,
        )

        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            workspaces = listOf(Workspace(id = "ws_1", name = "lework", path = "/Users/dev/lework")),
            selectedWorkspacePath = "/Users/dev/lework",
            automations = listOf(existingTask),
            automationRuns = listOf(inboxRun),
            automationInboxCount = 1,
            automationHostTimezone = "Asia/Shanghai",
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(720.dp, 640.dp)) {
                    AutomationsSheet(
                        state = state,
                        onRefresh = {},
                        onUpsertAutomation = { input, onDone ->
                            createdInput = input
                            onDone()
                        },
                        onDeleteAutomation = { id -> deletedId = id },
                        onToggleAutomation = { _, _ -> },
                        onRunNow = {},
                        onCancelRun = {},
                        onMarkRunReviewed = { _, all -> if (all) markedAll = true },
                        onOpenRunSession = { sid -> openedSessionId = sid },
                        onClearError = {},
                    )
                }
            }
        }

        // Default opens on Inbox tab when inboxCount > 0!
        onNodeWithTag("automation_run_card_run_inbox_1").assertIsDisplayed()
        onNodeWithTag("automation_open_session_run_inbox_1").performClick()
        assertEquals("sess_auto_run_1", openedSessionId)
        onNodeWithTag("automations_btn_mark_all_reviewed").performClick()
        assertTrue(markedAll)

        // Switch to Tasks tab and verify two-step delete guardrail
        onNodeWithTag("automations_tab_tasks").performClick()
        onNodeWithTag("automation_card_auto_existing").assertIsDisplayed()
        onNodeWithTag("automation_delete_auto_existing").performClick()
        onNodeWithText("确认删除").assertIsDisplayed()
        onNodeWithText("确认删除").performClick()
        assertEquals("auto_existing", deletedId)

        // Open create editor, click template, and save
        onNodeWithTag("automations_btn_new").performClick()
        onNodeWithTag("automation_template_daily_summary").performClick()
        onNodeWithTag("automation_editor_save").performClick()
        val saved = createdInput
        assertNotNull(saved)
        assertEquals("每日代码与提交汇总", saved.name)
        assertEquals("30 9 * * *", saved.schedule.cron)
    }
}
