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
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.*
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.resolveAggregatedAutomationBadges
import dev.lework.store.resolveAutomationsView
import dev.lework.transport.HubTransport
import dev.lework.ui.AutomationScheduleDraft
import dev.lework.ui.AutomationSchedulePreset
import dev.lework.ui.AutomationsSheet
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.convertTimeAcrossTimezones
import dev.lework.ui.describeAutomationScheduleForClientZh
import dev.lework.ui.formatHostTimezoneConversionHintZh
import dev.lework.ui.parseScheduleToClientDraft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiHostAutomationsTest {

    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.localTimezoneOverride = "Asia/Shanghai"
    }

    @After
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    // 2026-12-10T12:00:00Z (winter, deterministic DST offsets)
    private val fixedNowMs = 1796904000000L

    @Test
    fun timezoneConversionHandlesSameDayPreviousDayNextDayAndWeekdayRollover() {
        // 09:30 Asia/Shanghai (+8) -> 01:30 UTC (same day)
        val sameDay = convertTimeAcrossTimezones(
            hour = 9,
            minute = 30,
            weekdays = setOf(1, 2, 3, 4, 5),
            fromTimezone = "Asia/Shanghai",
            toTimezone = "UTC",
            nowMs = fixedNowMs,
        )
        assertNotNull(sameDay)
        assertEquals(1, sameDay.hour)
        assertEquals(30, sameDay.minute)
        assertEquals(0, sameDay.dayDelta)
        assertEquals(setOf(1, 2, 3, 4, 5), sameDay.weekdays)

        // 02:00 Monday Asia/Shanghai (+8) -> 18:00 Sunday UTC (previous day)
        val prevDay = convertTimeAcrossTimezones(
            hour = 2,
            minute = 0,
            weekdays = setOf(1),
            fromTimezone = "Asia/Shanghai",
            toTimezone = "UTC",
            nowMs = fixedNowMs,
        )
        assertNotNull(prevDay)
        assertEquals(18, prevDay.hour)
        assertEquals(0, prevDay.minute)
        assertEquals(-1, prevDay.dayDelta)
        assertEquals(setOf(0), prevDay.weekdays)

        // 22:00 America/Los_Angeles (-8 in Dec) -> 14:00 next day Asia/Shanghai (+8)
        val nextDay = convertTimeAcrossTimezones(
            hour = 22,
            minute = 0,
            weekdays = setOf(5),
            fromTimezone = "America/Los_Angeles",
            toTimezone = "Asia/Shanghai",
            nowMs = fixedNowMs,
        )
        assertNotNull(nextDay)
        assertEquals(14, nextDay.hour)
        assertEquals(0, nextDay.minute)
        assertEquals(1, nextDay.dayDelta)
        assertEquals(setOf(6), nextDay.weekdays)
    }

    @Test
    fun timezoneHintsAndLegacyClientDisplayConvertCleanlyWithoutNoise() {
        val dailyDraft = AutomationScheduleDraft(
            preset = AutomationSchedulePreset.DAILY,
            hour = 9,
            minute = 30,
        )
        // Same timezone -> suppressed (UX Principle 2)
        assertNull(
            formatHostTimezoneConversionHintZh(
                draft = dailyDraft,
                scheduleTimezone = "Asia/Shanghai",
                hostDisplayName = "MacBook",
                hostTimezone = "Asia/Shanghai",
                nowMs = fixedNowMs,
            ),
        )
        // Different timezone -> exact converted host wall-clock time
        val utcHint = formatHostTimezoneConversionHintZh(
            draft = dailyDraft,
            scheduleTimezone = "Asia/Shanghai",
            hostDisplayName = "devbox",
            hostTimezone = "UTC",
            nowMs = fixedNowMs,
        )
        assertEquals("主机「devbox」时区为 UTC，将自动换算为该机 01:30 执行", utcHint)

        // Previous-day rollover preview
        val earlyMorningHint = formatHostTimezoneConversionHintZh(
            draft = dailyDraft.copy(hour = 2, minute = 0),
            scheduleTimezone = "Asia/Shanghai",
            hostDisplayName = "devbox",
            hostTimezone = "UTC",
            nowMs = fixedNowMs,
        )
        assertEquals("主机「devbox」时区为 UTC，将自动换算为该机 前一日 18:00 执行", earlyMorningHint)

        // Legacy UTC schedule displayed in Asia/Shanghai client
        val legacyUtcSchedule = AutomationSchedule(
            kind = AutomationScheduleKind.RECURRING,
            cron = "30 1 * * *",
            timezone = "UTC",
        )
        assertEquals(
            "每天 09:30（原设 UTC 01:30）",
            describeAutomationScheduleForClientZh(
                schedule = legacyUtcSchedule,
                fallbackHostTimezone = "UTC",
                clientTimezone = "Asia/Shanghai",
                nowMs = fixedNowMs,
            ),
        )

        // Editing a legacy UTC weekdays schedule crossing midnight converts into exact shifted client weekdays
        val legacyCrossMidnight = AutomationSchedule(
            kind = AutomationScheduleKind.RECURRING,
            cron = "0 20 * * 1-5",
            timezone = "UTC",
        )
        val (convertedDraft, effectiveTz) = parseScheduleToClientDraft(
            schedule = legacyCrossMidnight,
            fallbackHostTimezone = "UTC",
            clientTimezone = "Asia/Shanghai",
            nowMs = fixedNowMs,
        )
        assertEquals("Asia/Shanghai", effectiveTz)
        assertEquals(AutomationSchedulePreset.WEEKLY, convertedDraft.preset)
        assertEquals(4, convertedDraft.hour)
        assertEquals(0, convertedDraft.minute)
        assertEquals(setOf(2, 3, 4, 5, 6), convertedDraft.weekdays)

        // Custom cron preserves source timezone so prompt edits never silently shift execution
        val customUtc = AutomationSchedule(
            kind = AutomationScheduleKind.RECURRING,
            cron = "15 9 1 * *",
            timezone = "UTC",
        )
        val (customDraft, customTz) = parseScheduleToClientDraft(
            schedule = customUtc,
            fallbackHostTimezone = "UTC",
            clientTimezone = "Asia/Shanghai",
            nowMs = fixedNowMs,
        )
        assertEquals(AutomationSchedulePreset.CUSTOM, customDraft.preset)
        assertEquals("UTC", customTz)
    }

    @Test
    fun aggregatorSumsBadgesAcrossHostsAndFiltersByScope() {
        val macTask = AutomationDefinition(
            id = "auto_mac",
            name = "本地 Xcode 巡检",
            prompt = "检查 iOS 编译",
            enabled = true,
            schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "0 10 * * *", timezone = "Asia/Shanghai"),
            cwd = "/Users/dev/lework",
            nextRunAt = fixedNowMs + 3_600_000L,
        )
        val devboxTask = AutomationDefinition(
            id = "auto_devbox",
            name = "夜间回归",
            prompt = "跑全量测试",
            enabled = true,
            schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "0 2 * * *", timezone = "Asia/Shanghai"),
            cwd = "/home/dev/lework",
            nextRunAt = fixedNowMs + 1_800_000L,
        )
        val devboxInboxRun = AutomationRun(
            id = "run_devbox_1",
            automationId = "auto_devbox",
            automationName = "夜间回归",
            trigger = AutomationTriggerSource.SCHEDULE,
            status = AutomationRunStatus.NEEDS_ATTENTION,
            sessionId = "sess_devbox_auto",
            cwd = "/home/dev/lework",
            summary = "发现 1 个失败用例",
            needsReview = true,
            startedAt = fixedNowMs - 60_000L,
        )

        val macHost = HostConnectionState(
            hubId = "hub_mac",
            hub = HubInfo(id = "hub_mac", name = "MacBook", role = HubRole.STANDALONE, platform = PlatformType.DARWIN, version = "0.10.14"),
            displayName = "MacBook",
            phase = HostConnectionPhase.CONNECTED,
            automations = listOf(macTask),
            automationInboxCount = 0,
            automationRunningCount = 0,
            automationHostTimezone = "Asia/Shanghai",
        )
        val devboxHost = HostConnectionState(
            hubId = "hub_devbox",
            hub = HubInfo(id = "hub_devbox", name = "devbox", role = HubRole.STANDALONE, platform = PlatformType.LINUX, version = "0.10.14"),
            displayName = "devbox",
            phase = HostConnectionPhase.CONNECTED,
            automations = listOf(devboxTask),
            automationRuns = listOf(devboxInboxRun),
            automationInboxCount = 1,
            automationRunningCount = 1,
            automationHostTimezone = "UTC",
        )

        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = macHost.hub,
            activeHostId = "hub_mac",
            activeSessionHostId = "hub_mac",
            connectedHosts = mapOf("hub_mac" to macHost, "hub_devbox" to devboxHost),
        )

        // Badges aggregate across both hosts even though active host (Mac) has 0 inbox!
        val badges = resolveAggregatedAutomationBadges(state)
        assertEquals(2, badges.totalEnabledCount)
        assertEquals(1, badges.totalInboxCount)
        assertEquals(1, badges.totalRunningCount)
        assertEquals(2, badges.hostCount)

        // All-hosts view merges and orders tasks (earliest nextRunAt first)
        val allView = resolveAutomationsView(state, clientTimezone = "Asia/Shanghai")
        assertTrue(allView.isMultiHostMode)
        assertNull(allView.effectiveScopeHostId)
        assertEquals(listOf("auto_devbox", "auto_mac"), allView.automations.map { it.definition.id })
        assertEquals(1, allView.inboxCount)
        assertEquals(1, allView.inboxRuns.size)
        assertEquals("hub_devbox", allView.inboxRuns.first().hubId)

        // Scoped to devbox
        val devboxView = resolveAutomationsView(
            state.copy(automationHostScopeId = "hub_devbox"),
            clientTimezone = "Asia/Shanghai",
        )
        assertEquals("hub_devbox", devboxView.effectiveScopeHostId)
        assertEquals("hub_devbox", devboxView.defaultTargetHostId)
        assertEquals(listOf("auto_devbox"), devboxView.automations.map { it.definition.id })
        assertEquals(1, devboxView.inboxCount)
    }

    @Test
    fun consoleStoreHydratesBackgroundHostRoutesDirectedRpcsAndMigratesSafely() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val macAutomations = mutableListOf(
                AutomationDefinition(
                    id = "auto_mac_1",
                    name = "本机巡检",
                    prompt = "检查本地改动",
                    enabled = true,
                    schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "30 9 * * *", timezone = "Asia/Shanghai"),
                    cwd = "/Users/dev/lework",
                ),
            )
            val macRuns = mutableListOf(
                AutomationRun(
                    id = "run_mac_1",
                    automationId = "auto_mac_1",
                    automationName = "本机巡检",
                    trigger = AutomationTriggerSource.SCHEDULE,
                    status = AutomationRunStatus.NEEDS_ATTENTION,
                    sessionId = "sess_mac_1",
                    cwd = "/Users/dev/lework",
                    needsReview = true,
                    startedAt = fixedNowMs - 10_000L,
                ),
            )

            val devboxAutomations = mutableListOf(
                AutomationDefinition(
                    id = "auto_devbox_1",
                    name = "远端夜跑",
                    prompt = "跑全量回归",
                    enabled = true,
                    schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "0 2 * * *", timezone = "Asia/Shanghai"),
                    cwd = "/home/dev/lework",
                ),
            )
            val devboxRuns = mutableListOf(
                AutomationRun(
                    id = "run_devbox_1",
                    automationId = "auto_devbox_1",
                    automationName = "远端夜跑",
                    trigger = AutomationTriggerSource.SCHEDULE,
                    status = AutomationRunStatus.NEEDS_ATTENTION,
                    sessionId = "sess_devbox_1",
                    cwd = "/home/dev/lework",
                    needsReview = true,
                    startedAt = fixedNowMs - 5_000L,
                ),
            )

            val macTransport = makeHostTransport(
                hub = HubInfo(id = "hub_mac", name = "MacBook", role = HubRole.STANDALONE, platform = PlatformType.DARWIN, version = "0.10.14"),
                workspaces = listOf(Workspace(id = "ws_mac", name = "lework-mac", path = "/Users/dev/lework")),
                sessions = listOf(
                    SessionMeta(
                        id = "sess_mac_1",
                        engineId = "claude",
                        cwd = "/Users/dev/lework",
                        title = "Mac Task",
                        state = SessionState.IDLE,
                        createdAt = fixedNowMs,
                        updatedAt = fixedNowMs,
                        lastSeq = 0,
                    ),
                ),
                hostTimezone = "Asia/Shanghai",
                automations = macAutomations,
                runs = macRuns,
            )
            val devboxTransport = makeHostTransport(
                hub = HubInfo(id = "hub_devbox", name = "devbox", role = HubRole.STANDALONE, platform = PlatformType.LINUX, version = "0.10.14"),
                workspaces = listOf(Workspace(id = "ws_dev", name = "lework-devbox", path = "/home/dev/lework")),
                sessions = listOf(
                    SessionMeta(
                        id = "sess_devbox_1",
                        engineId = "claude",
                        cwd = "/home/dev/lework",
                        title = "Devbox Task",
                        state = SessionState.IDLE,
                        createdAt = fixedNowMs,
                        updatedAt = fixedNowMs,
                        lastSeq = 0,
                    ),
                ),
                hostTimezone = "UTC",
                automations = devboxAutomations,
                runs = devboxRuns,
            )

            JvmPlatformTestHooks.pairedHosts = listOf(
                PairedHost(
                    hubId = "hub_mac",
                    name = "MacBook",
                    endpoints = listOf("https://127.0.0.1:64450"),
                ),
                PairedHost(
                    hubId = "hub_devbox",
                    name = "devbox",
                    endpoints = listOf("https://10.37.34.14:64450"),
                ),
            )
            JvmPlatformTestHooks.activeHostId = "hub_mac"
            JvmPlatformTestHooks.hostTokens["hub_mac"] = "tok-mac"
            JvmPlatformTestHooks.hostTokens["hub_devbox"] = "tok-devbox"

            val store = ConsoleStore(
                scope = scope,
                rpc = macTransport,
                transportFactory = { devboxTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()

            // Background host devbox was hydrated with automations, runs, inbox count, and UTC timezone!
            val devboxState = store.state.value.connectedHosts["hub_devbox"]
            assertNotNull(devboxState)
            assertEquals("UTC", devboxState.automationHostTimezone)
            assertEquals(1, devboxState.automations.size)
            assertEquals(1, devboxState.automationInboxCount)
            assertEquals("hub_mac", store.state.value.effectiveActiveHostId)

            // Create a new automation directed explicitly at hub_devbox WITHOUT switching active host!
            var createdOnDevbox = false
            store.upsertAutomation(
                input = AutomationInput(
                    name = "Devbox 新巡检",
                    prompt = "检查服务健康",
                    schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "30 9 * * *", timezone = "Asia/Shanghai"),
                    cwd = "/home/dev/lework",
                ),
                hostId = "hub_devbox",
            ) {
                createdOnDevbox = true
            }
            runCurrent()
            assertTrue(createdOnDevbox)
            assertEquals("hub_mac", store.state.value.effectiveActiveHostId)
            assertEquals(1, macAutomations.size)
            assertEquals(2, devboxAutomations.size)
            assertEquals("Asia/Shanghai", devboxAutomations.last().schedule.timezone)

            // Toggle on devbox directly
            store.toggleAutomation("auto_devbox_1", enabled = false, hostId = "hub_devbox")
            runCurrent()
            assertFalse(devboxAutomations.first { it.id == "auto_devbox_1" }.enabled)
            assertTrue(macAutomations.first { it.id == "auto_mac_1" }.enabled)

            // Mark all reviewed across all hosts clears both Mac and Devbox inboxes
            store.markAutomationRunReviewed(all = true)
            runCurrent()
            assertEquals(0, store.state.value.connectedHosts["hub_mac"]?.automationInboxCount)
            assertEquals(0, store.state.value.connectedHosts["hub_devbox"]?.automationInboxCount)

            // Safe two-phase migration from hub_mac -> hub_devbox
            var migrated = false
            store.migrateAutomationToHost(
                sourceHostId = "hub_mac",
                sourceAutomationId = "auto_mac_1",
                targetHostId = "hub_devbox",
                input = AutomationInput(
                    name = "本机巡检",
                    prompt = "检查本地改动",
                    schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "30 9 * * *", timezone = "Asia/Shanghai"),
                    cwd = "/home/dev/lework",
                ),
                deleteSourceAfterSuccess = true,
            ) {
                migrated = true
            }
            runCurrent()
            assertTrue(migrated)
            assertEquals(0, macAutomations.size)
            assertEquals(3, devboxAutomations.size)

            // Cross-host deep link jumps directly to background host session
            store.handleSessionDeepLink(sessionId = "sess_devbox_1", hubId = "hub_devbox")
            runCurrent()
            assertEquals("hub_devbox", store.state.value.effectiveActiveHostId)
            assertEquals("sess_devbox_1", store.state.value.activeSessionId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun automationsSheetMultiHostEditorSwitchesTargetHostLinksWorkspacesAndShowsTimezoneConversion() = runComposeUiTest {
        val macTask = AutomationDefinition(
            id = "auto_mac",
            name = "本机检查",
            prompt = "检查本机仓库",
            enabled = true,
            schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "30 9 * * *", timezone = "Asia/Shanghai"),
            cwd = "/Users/dev/lework",
        )
        val devboxTask = AutomationDefinition(
            id = "auto_devbox",
            name = "远端巡检",
            prompt = "检查远端服务",
            enabled = true,
            schedule = AutomationSchedule(AutomationScheduleKind.RECURRING, cron = "30 1 * * *", timezone = "UTC"),
            cwd = "/home/dev/backend",
        )

        val defaultCaps = EngineCapabilities(
            permissions = true,
            images = false,
            modelSwitch = true,
            modes = true,
            history = true,
            cancel = true,
        )
        val macHost = HostConnectionState(
            hubId = "hub_mac",
            hub = HubInfo(id = "hub_mac", name = "MacBook", role = HubRole.STANDALONE, platform = PlatformType.DARWIN, version = "0.10.14"),
            displayName = "MacBook",
            phase = HostConnectionPhase.CONNECTED,
            workspaces = listOf(Workspace(id = "ws_mac", name = "lework-mac", path = "/Users/dev/lework")),
            engines = listOf(
                EngineInfo(
                    id = "claude",
                    displayName = "Claude Code",
                    kind = EngineKind.CLI,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = defaultCaps,
                ),
            ),
            automations = listOf(macTask),
            automationHostTimezone = "Asia/Shanghai",
        )
        val devboxHost = HostConnectionState(
            hubId = "hub_devbox",
            hub = HubInfo(id = "hub_devbox", name = "devbox", role = HubRole.STANDALONE, platform = PlatformType.LINUX, version = "0.10.14"),
            displayName = "devbox",
            phase = HostConnectionPhase.CONNECTED,
            workspaces = listOf(Workspace(id = "ws_dev", name = "backend-svc", path = "/home/dev/backend")),
            engines = listOf(
                EngineInfo(
                    id = "codex",
                    displayName = "Codex",
                    kind = EngineKind.SERVER,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = defaultCaps,
                ),
            ),
            automations = listOf(devboxTask),
            automationHostTimezone = "UTC",
        )

        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = macHost.hub,
            activeHostId = "hub_mac",
            activeSessionHostId = "hub_mac",
            workspaces = macHost.workspaces,
            selectedWorkspacePath = "/Users/dev/lework",
            engines = macHost.engines,
            connectedHosts = mapOf("hub_mac" to macHost, "hub_devbox" to devboxHost),
            automationHostTimezone = "Asia/Shanghai",
        )

        var savedTargetHostId: String? = null
        var savedInput: AutomationInput? = null
        var migratedSourceHost: String? = null
        var migratedTargetHost: String? = null

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(760.dp, 680.dp)) {
                    AutomationsSheet(
                        state = state,
                        onSelectHostScope = {},
                        onRefresh = {},
                        onUpsertAutomation = { hostId, input, onDone ->
                            savedTargetHostId = hostId
                            savedInput = input
                            onDone()
                        },
                        onMigrateAutomation = { srcHost, _, dstHost, input, _, onDone ->
                            migratedSourceHost = srcHost
                            migratedTargetHost = dstHost
                            savedInput = input
                            onDone()
                        },
                        onDeleteAutomation = { _, _ -> },
                        onToggleAutomation = { _, _, _ -> },
                        onRunNow = { _, _ -> },
                        onCancelRun = { _, _ -> },
                        onMarkRunReviewed = { _, _, _ -> },
                        onOpenRunSession = { _, _ -> },
                        onClearError = {},
                    )
                }
            }
        }

        // Multi-host filter bar & host badges are shown in All-Hosts mode
        onNodeWithTag("automations_host_scope_all").assertIsDisplayed()
        onNodeWithTag("automations_host_scope_hub_mac").assertIsDisplayed()
        onNodeWithTag("automations_host_scope_hub_devbox").assertIsDisplayed()
        onNodeWithTag("automation_card_host_auto_mac").assertIsDisplayed()
        onNodeWithTag("automation_card_host_auto_devbox").assertIsDisplayed()

        // Create a new task: starts on MacBook (shows macOS sleep hint), switch to devbox (UTC)
        onNodeWithTag("automations_btn_new").performClick()
        onNodeWithTag("automation_editor_macos_sleep_hint").assertIsDisplayed()

        onNodeWithTag("automation_editor_host_hub_devbox").performClick()
        // Switching to UTC devbox shows exact conversion hint for default 09:30 Asia/Shanghai -> 01:30 UTC
        onNodeWithTag("automation_editor_tz_conversion_hint").assertIsDisplayed()
        onNodeWithText("主机「devbox」时区为 UTC，将自动换算为该机 01:30 执行").assertIsDisplayed()

        onNodeWithTag("automation_template_daily_summary").performClick()
        onNodeWithTag("automation_editor_save").performClick()

        assertEquals("hub_devbox", savedTargetHostId)
        val created = savedInput
        assertNotNull(created)
        assertEquals("/home/dev/backend", created.cwd)
        assertEquals("Asia/Shanghai", created.schedule.timezone)
        assertEquals("30 9 * * *", created.schedule.cron)

        // Edit Mac task and switch target host to devbox -> triggers migration
        onNodeWithTag("automation_edit_auto_mac").performClick()
        onNodeWithTag("automation_editor_host_hub_devbox").performClick()
        onNodeWithTag("automation_editor_migration_banner").assertIsDisplayed()
        onNodeWithText("迁移并保存").assertIsDisplayed()
        onNodeWithTag("automation_editor_save").performClick()
        assertEquals("hub_mac", migratedSourceHost)
        assertEquals("hub_devbox", migratedTargetHost)
    }

    private fun makeHostTransport(
        hub: HubInfo,
        workspaces: List<Workspace>,
        sessions: List<SessionMeta>,
        hostTimezone: String,
        automations: MutableList<AutomationDefinition>,
        runs: MutableList<AutomationRun>,
    ): HubTransport {
        val base = FakeHubTransport()
        var nextAutoSeq = 100
        return object : HubTransport by base {
            override suspend fun connectAndHello(
                wsUrl: String,
                token: String,
                platformName: String,
            ): HubHelloResult =
                base.connectAndHello(wsUrl, token, platformName).copy(
                    hub = hub,
                    capabilities = listOf("feature.automations.v1"),
                )

            override suspend fun fetchStatus(): HubStatusResult =
                base.fetchStatus().copy(hub = hub)

            override suspend fun listWorkspaces(): List<Workspace> = workspaces

            override suspend fun listSessions(engineId: String?): List<SessionMeta> = sessions

            override suspend fun listAutomations(): AutomationListResult =
                AutomationListResult(
                    automations = automations.toList(),
                    inboxCount = runs.count { it.needsReview && it.reviewedAt == null },
                    runningCount = 0,
                    hostTimezone = hostTimezone,
                )

            override suspend fun listAutomationRuns(
                automationId: String?,
                onlyInbox: Boolean?,
                limit: Int?,
            ): AutomationRunsResult =
                AutomationRunsResult(
                    runs = runs.toList(),
                    inboxCount = runs.count { it.needsReview && it.reviewedAt == null },
                )

            override suspend fun upsertAutomation(input: AutomationInput): AutomationUpsertResult {
                val id = input.id ?: "auto_${hub.id}_${nextAutoSeq++}"
                val def = AutomationDefinition(
                    id = id,
                    name = input.name,
                    prompt = input.prompt,
                    enabled = input.enabled ?: true,
                    schedule = input.schedule,
                    cwd = input.cwd,
                    mode = input.mode ?: SessionMode.AUTO,
                    workspaceStrategy = input.workspaceStrategy ?: AutomationWorkspaceStrategy.WORKTREE,
                )
                automations.removeAll { it.id == id }
                automations.add(def)
                return AutomationUpsertResult(automation = def, automations = automations.toList())
            }

            override suspend fun deleteAutomation(automationId: String): AutomationDeleteResult {
                automations.removeAll { it.id == automationId }
                return AutomationDeleteResult(ok = true, automations = automations.toList())
            }

            override suspend fun toggleAutomation(automationId: String, enabled: Boolean): AutomationToggleResult {
                val idx = automations.indexOfFirst { it.id == automationId }
                val updated = automations[idx].copy(enabled = enabled)
                automations[idx] = updated
                return AutomationToggleResult(automation = updated)
            }

            override suspend fun markAutomationRunReviewed(
                runId: String?,
                all: Boolean?,
            ): AutomationMarkReviewedResult {
                val updatedIds = mutableListOf<String>()
                for (i in runs.indices) {
                    val r = runs[i]
                    if (r.needsReview && (all == true || r.id == runId)) {
                        runs[i] = r.copy(needsReview = false, reviewedAt = fixedNowMs)
                        updatedIds.add(r.id)
                    }
                }
                return AutomationMarkReviewedResult(
                    ok = true,
                    inboxCount = runs.count { it.needsReview && it.reviewedAt == null },
                    updatedRunIds = updatedIds,
                )
            }
        }
    }
}
