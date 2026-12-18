package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.platform.DesktopNotificationDispatcher
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.LocalNotificationPermission
import dev.lework.platform.LocalNotificationRequest
import dev.lework.platform.PairedHost
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.store.parseSessionDeepLink
import dev.lework.transport.HubTransport
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.NotificationSettingsSection
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class NotificationCenterTest {
    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun `decodes notification push JSON-RPC frame cleanly`() {
        val raw = """
            {
              "jsonrpc": "2.0",
              "method": "notification.push",
              "params": {
                "alert": {
                  "id": "ntf_100",
                  "kind": "approval_needed",
                  "urgency": "high",
                  "title": "等待确认 · 重构推送",
                  "body": "Allow bash: pnpm test",
                  "hubId": "hub_1",
                  "hubName": "MacBook-Pro",
                  "sessionId": "host:claude:s1",
                  "sessionTitle": "重构推送",
                  "engineId": "claude",
                  "requestId": "perm_1",
                  "deepLink": "lework://session?id=host%3Aclaude%3As1&hubId=hub_1",
                  "ts": 1700000000000
                }
              }
            }
        """.trimIndent()
        val frame = decodeIncomingRpcFrame(raw)
        val alertFrame = assertIs<IncomingRpcFrame.AlertNotification>(frame)
        assertEquals("ntf_100", alertFrame.alert.id)
        assertEquals(NotificationAlertKind.APPROVAL_NEEDED, alertFrame.alert.kind)
        assertEquals(NotificationUrgency.HIGH, alertFrame.alert.urgency)
        assertEquals("host:claude:s1", alertFrame.alert.sessionId)
    }

    @Test
    fun `DesktopNotificationDispatcher builds safe OS commands for macOS, Linux and Windows`() {
        assertEquals("macOS 系统通知", DesktopNotificationDispatcher.channelLabel("Mac OS X"))
        assertEquals("Linux 桌面通知", DesktopNotificationDispatcher.channelLabel("Linux"))
        assertEquals("Windows 系统通知", DesktopNotificationDispatcher.channelLabel("Windows 11"))

        val req = LocalNotificationRequest(
            id = "ntf_1",
            title = "等待确认 \"Bash\" <test>",
            subtitle = "MacStudio",
            body = "Run pnpm test\n& deploy",
            deepLink = "lework://session?id=s1&hubId=hub1",
            urgent = true,
        )

        val macScript = DesktopNotificationDispatcher.buildMacAppleScript(req)
        assertTrue(macScript.contains("""\"Bash\""""))
        assertTrue(macScript.contains("""sound name "Glass""""))
        assertFalse(macScript.contains("\n"))

        val linuxArgs = DesktopNotificationDispatcher.buildLinuxNotifySendArgs(req)
        assertEquals("notify-send", linuxArgs.first())
        assertTrue("--urgency=critical" in linuxArgs)
        assertTrue("--app-name=Lework" in linuxArgs)

        val winPs = DesktopNotificationDispatcher.buildWindowsToastPowerShell(req)
        assertTrue(winPs.contains("&lt;test&gt;"))
        assertTrue(winPs.contains("&amp; deploy"))
        assertTrue(winPs.contains("ToastNotificationManager"))
    }

    @Test
    fun `ConsoleStore suppresses same-session foreground alerts and delivers unfocused, cross-session and test alerts`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storeScope = TestScope(dispatcher)
        val fake = FakeHubTransport()
        val s1 = SessionMeta(
            id = "host:claude:s1",
            engineId = "claude",
            cwd = "/workspace/lework",
            title = "主会话",
            state = SessionState.IDLE,
            createdAt = 1000L,
            updatedAt = 2000L,
            lastSeq = 1,
        )
        val s2 = SessionMeta(
            id = "host:codex:s2",
            engineId = "codex",
            cwd = "/workspace/lework",
            title = "后台任务",
            state = SessionState.IDLE,
            createdAt = 1000L,
            updatedAt = 1500L,
            lastSeq = 1,
        )
        fake.sessions.addAll(listOf(s1, s2))

        val store = ConsoleStore(storeScope, fake)
        store.bootstrapOrConnect()
        storeScope.advanceUntilIdle()
        store.selectSession("host:claude:s1")
        storeScope.advanceUntilIdle()
        assertEquals("host:claude:s1", store.state.value.activeSessionId)

        // 1. Foreground & viewing s1 -> alert for s1 is suppressed (zero noise)
        JvmPlatformTestHooks.setForeground(true)
        fake.emitAlert(
            NotificationAlert(
                id = "a_same_session",
                kind = NotificationAlertKind.TURN_COMPLETED,
                urgency = NotificationUrgency.NORMAL,
                title = "任务已完成 · 主会话",
                body = "done",
                hubId = fake.hubInfo.id,
                hubName = fake.hubInfo.name,
                sessionId = "host:claude:s1",
                sessionTitle = "主会话",
                deepLink = "lework://session?id=host%3Aclaude%3As1&hubId=hub_fake_1",
                ts = 1000L,
            ),
        )
        storeScope.advanceUntilIdle()
        assertEquals(0, JvmPlatformTestHooks.deliveredLocalNotifications.size)

        // 2. Foreground viewing s1, alert arrives for s2 (other session) -> delivered!
        fake.emitAlert(
            NotificationAlert(
                id = "a_other_session",
                kind = NotificationAlertKind.APPROVAL_NEEDED,
                urgency = NotificationUrgency.HIGH,
                title = "等待确认 · 后台任务",
                body = "Allow bash",
                hubId = fake.hubInfo.id,
                hubName = fake.hubInfo.name,
                sessionId = "host:codex:s2",
                sessionTitle = "后台任务",
                deepLink = "lework://session?id=host%3Acodex%3As2&hubId=hub_fake_1",
                ts = 2000L,
            ),
        )
        storeScope.advanceUntilIdle()
        assertEquals(1, JvmPlatformTestHooks.deliveredLocalNotifications.size)
        assertTrue(JvmPlatformTestHooks.deliveredLocalNotifications.last().urgent)

        // 3. Duplicate alert ID is deduplicated
        fake.emitAlert(
            NotificationAlert(
                id = "a_other_session",
                kind = NotificationAlertKind.APPROVAL_NEEDED,
                urgency = NotificationUrgency.HIGH,
                title = "等待确认 · 后台任务",
                body = "Allow bash",
                hubId = fake.hubInfo.id,
                hubName = fake.hubInfo.name,
                sessionId = "host:codex:s2",
                deepLink = "lework://session?id=host%3Acodex%3As2&hubId=hub_fake_1",
                ts = 2001L,
            ),
        )
        storeScope.advanceUntilIdle()
        assertEquals(1, JvmPlatformTestHooks.deliveredLocalNotifications.size)

        // 4. App goes background/unfocused -> alert for s1 IS delivered!
        JvmPlatformTestHooks.setForeground(false)
        fake.emitAlert(
            NotificationAlert(
                id = "a_bg_same_session",
                kind = NotificationAlertKind.TURN_FAILED,
                urgency = NotificationUrgency.HIGH,
                title = "执行异常 · 主会话",
                body = "failed",
                hubId = fake.hubInfo.id,
                hubName = fake.hubInfo.name,
                sessionId = "host:claude:s1",
                deepLink = "lework://session?id=host%3Aclaude%3As1&hubId=hub_fake_1",
                ts = 3000L,
            ),
        )
        storeScope.advanceUntilIdle()
        assertEquals(2, JvmPlatformTestHooks.deliveredLocalNotifications.size)

        // 5. Disabling local notifications suppresses non-test alerts, but TEST alerts still deliver
        store.setLocalNotificationsEnabled(false)
        fake.emitAlert(
            NotificationAlert(
                id = "a_muted",
                kind = NotificationAlertKind.TURN_COMPLETED,
                urgency = NotificationUrgency.NORMAL,
                title = "muted",
                body = "muted",
                hubId = fake.hubInfo.id,
                hubName = fake.hubInfo.name,
                sessionId = "host:claude:s1",
                deepLink = "lework://session?id=host%3Aclaude%3As1",
                ts = 4000L,
            ),
        )
        storeScope.advanceUntilIdle()
        assertEquals(2, JvmPlatformTestHooks.deliveredLocalNotifications.size)

        JvmPlatformTestHooks.setForeground(true)
        fake.emitAlert(
            NotificationAlert(
                id = "a_test_always",
                kind = NotificationAlertKind.TEST,
                urgency = NotificationUrgency.NORMAL,
                title = "Lework 通知测试",
                body = "ok",
                hubId = fake.hubInfo.id,
                hubName = fake.hubInfo.name,
                deepLink = "lework://session?hubId=hub_fake_1",
                ts = 5000L,
            ),
        )
        storeScope.advanceUntilIdle()
        assertEquals(3, JvmPlatformTestHooks.deliveredLocalNotifications.size)
    }

    @Test
    fun `ConsoleStore manages Hub notification config, channels, tests and older-Hub fallback cleanly`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storeScope = TestScope(dispatcher)
        val fake = FakeHubTransport()
        val store = ConsoleStore(storeScope, fake)
        store.bootstrapOrConnect()
        storeScope.advanceUntilIdle()

        store.refreshNotificationConfig()
        storeScope.advanceUntilIdle()
        assertTrue(store.state.value.notificationCenter.hubSupported)
        assertEquals(true, store.state.value.notificationCenter.snapshot?.settings?.watchHostSessions)

        store.updateHubNotificationSettings(NotificationSettingsPatch(approvalDelayMs = 5_000))
        storeScope.advanceUntilIdle()
        assertEquals(5_000, store.state.value.notificationCenter.snapshot?.settings?.approvalDelayMs)

        var savedCallbackFired = false
        store.upsertHubNotificationChannel(
            NotificationChannelInput(
                name = "企业微信群",
                type = NotificationChannelType.WECOM,
                enabled = true,
                url = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=demo",
            ),
        ) {
            savedCallbackFired = true
        }
        storeScope.advanceUntilIdle()
        assertTrue(savedCallbackFired)
        val channels = store.state.value.notificationCenter.snapshot?.channels.orEmpty()
        assertEquals(1, channels.size)
        assertEquals(NotificationChannelType.WECOM, channels.first().type)

        store.testHubNotification(channelId = channels.first().id, includeClientPush = false)
        storeScope.advanceUntilIdle()
        assertTrue(store.state.value.notificationCenter.noticeText?.contains("已送达") == true)

        store.removeHubNotificationChannel(channels.first().id)
        storeScope.advanceUntilIdle()
        assertTrue(store.state.value.notificationCenter.snapshot?.channels.orEmpty().isEmpty())

        // Older Hub without notifications.v2 degrades gracefully
        fake.notificationSupported = false
        store.refreshNotificationConfig()
        storeScope.advanceUntilIdle()
        assertFalse(store.state.value.notificationCenter.hubSupported)
        assertTrue(store.state.value.notificationCenter.errorText?.contains("升级主机") == true)
    }

    @Test
    fun `a late response and duplicate alerts stay scoped to their originating Hub`() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val first = FakeHubTransport().apply { customHubId = "first" }
        val second = FakeHubTransport().apply {
            customHubId = "second"
            customBaseUrl = "https://192.0.2.4:64450"
            notificationSettings = NotificationSettings(minTurnDurationMs = 1234)
        }
        val response = CompletableDeferred<NotificationConfigSnapshot>()
        val delayed = object : HubTransport by first {
            override suspend fun fetchNotificationConfig() = response.await()
        }
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(hubId = "first", name = "First", endpoints = listOf("https://127.0.0.1:64450")),
            PairedHost(hubId = "second", name = "Second", endpoints = listOf(second.customBaseUrl!!)),
        )
        JvmPlatformTestHooks.activeHostId = "first"
        JvmPlatformTestHooks.hostTokens.putAll(mapOf("first" to "a", "second" to "b"))
        val store = ConsoleStore(scope, delayed, transportFactory = { second })
        store.bootstrapOrConnect()
        scope.advanceUntilIdle()
        store.refreshNotificationConfig()
        scope.advanceUntilIdle()
        assertTrue(store.state.value.notificationCenter.loading)
        store.switchPairedHost("second")
        scope.advanceUntilIdle()
        assertEquals("second", store.state.value.hub?.id)
        store.refreshNotificationConfig()
        scope.advanceUntilIdle()
        response.complete(NotificationConfigSnapshot())
        scope.advanceUntilIdle()
        assertEquals(1234, store.state.value.notificationCenter.snapshot?.settings?.minTurnDurationMs)

        JvmPlatformTestHooks.setForeground(false)
        val alert = NotificationAlert(
            id = "same", kind = NotificationAlertKind.TURN_FAILED, urgency = NotificationUrgency.HIGH,
            title = "任务失败", body = "失败", hubId = "first", hubName = "First",
            sessionId = "s&1", deepLink = "lework://session?hubId=second", ts = 10L,
        )
        first.emitAlert(alert)
        first.emitAlert(alert)
        second.emitAlert(alert.copy(hubId = "second"))
        second.emitAlert(alert.copy(id = "wrong-host"))
        scope.advanceUntilIdle()
        val targets = JvmPlatformTestHooks.deliveredLocalNotifications.map { parseSessionDeepLink(it.deepLink!!) }
        assertEquals(2, targets.size)
        assertEquals(setOf("s&1" to "first", "s&1" to "second"), targets.toSet())
    }

    @Test
    fun `local notification test respects a denied permission`() = runTest {
        JvmPlatformTestHooks.localNotificationPermission = LocalNotificationPermission.DENIED
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val store = ConsoleStore(scope, FakeHubTransport())
        store.sendLocalNotificationTest()
        scope.advanceUntilIdle()
        assertTrue(JvmPlatformTestHooks.deliveredLocalNotifications.isEmpty())
        assertTrue(store.state.value.notificationCenter.errorText?.contains("系统设置") == true)
        assertEquals(null, store.state.value.notificationCenter.testingTargetId)
    }

    @Test
    fun `NotificationSettingsSection UI supports local test, channel creation, validation and confirmed removal`() = runComposeUiTest {
        val dispatcher = StandardTestDispatcher()
        val storeScope = TestScope(dispatcher)
        val fake = FakeHubTransport()
        JvmPlatformTestHooks.localNotificationLabel = "macOS 系统通知"
        JvmPlatformTestHooks.localNotificationPermission = LocalNotificationPermission.GRANTED

        val store = ConsoleStore(storeScope, fake)
        store.bootstrapOrConnect()
        storeScope.advanceUntilIdle()
        store.refreshNotificationConfig()
        storeScope.advanceUntilIdle()

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                val st by store.state.collectAsState()
                NotificationSettingsSection(
                    state = st.notificationCenter,
                    hostDisplayName = st.activeHostDisplayName,
                    isConnected = true,
                    onRefresh = store::refreshNotificationConfig,
                    onSetLocalEnabled = store::setLocalNotificationsEnabled,
                    onSetNotifyFocusedOther = store::setNotifyWhenFocusedOtherSession,
                    onRequestLocalPermission = store::requestLocalNotificationAccess,
                    onTestLocalNotification = store::sendLocalNotificationTest,
                    onUpdateHubSettings = store::updateHubNotificationSettings,
                    onUpsertChannel = store::upsertHubNotificationChannel,
                    onRemoveChannel = store::removeHubNotificationChannel,
                    onTestHubNotification = store::testHubNotification,
                )
            }
        }

        // 1. Local platform label & test button work
        onNodeWithText("macOS 系统通知").assertIsDisplayed()
        onNodeWithTag("notif_btn_test_local").performClick()
        storeScope.advanceUntilIdle()
        waitForIdle()
        assertEquals(1, JvmPlatformTestHooks.deliveredLocalNotifications.size)

        // 2. Open add channel dialog, switch to WeCom, validate empty URL error, then fill valid URL and save
        onNodeWithTag("notif_btn_add_channel").performClick()
        waitForIdle()
        onNodeWithTag("notif_channel_editor_dialog").assertIsDisplayed()
        onNodeWithTag("notif_type_chip_wecom").performClick()
        waitForIdle()

        // Try saving without URL -> inline validation error shown
        onNodeWithTag("notif_btn_save_channel").performClick()
        waitForIdle()
        onNodeWithTag("notif_channel_validation_error").assertIsDisplayed()

        // Fill valid WeCom webhook URL & custom name -> saves and closes dialog
        onNodeWithTag("notif_input_channel_name").performTextClearance()
        onNodeWithTag("notif_input_channel_name").performTextInput("研发值班微信群")
        onNodeWithTag("notif_input_channel_url").performTextInput("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abc")
        onNodeWithTag("notif_btn_save_channel").performClick()
        storeScope.advanceUntilIdle()
        waitForIdle()

        val savedId = fake.notificationChannels.first().id
        onNodeWithTag("notif_channel_row_$savedId").assertIsDisplayed()

        // 3. Remove channel requires secondary confirmation dialog
        onNodeWithTag("notif_channel_remove_$savedId").performClick()
        waitForIdle()
        onNodeWithTag("notif_confirm_remove_channel_btn").assertIsDisplayed()
        onNodeWithTag("notif_confirm_remove_channel_btn").performClick()
        storeScope.advanceUntilIdle()
        waitForIdle()

        assertTrue(fake.notificationChannels.isEmpty())
    }
}
