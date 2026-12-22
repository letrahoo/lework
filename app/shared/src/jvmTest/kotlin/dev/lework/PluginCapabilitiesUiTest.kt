package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetStatus
import dev.lework.platform.PairedHost
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CoroutineScope
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PluginCapabilitiesUiTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private data class RecordedGrantPrompt(
        val sessionId: String,
        val text: String,
        val grants: List<String>?,
        val grantSelections: Map<String, List<String>>?,
    )

    private class LeviPluginFakeTransport(
        private val base: FakeHubTransport = FakeHubTransport(),
        var brand: HubBrand? = HubBrand(title = "Levi"),
        var viewerRole: ViewerRole = ViewerRole.OWNER,
        var engines: List<EngineInfo> = emptyList(),
        var workspaceList: List<Workspace> = emptyList(),
        var portalsList: List<PortalItem> = emptyList(),
        var quickActionsList: List<QuickActionSpec> = emptyList(),
    ) : HubTransport by base {
        val createdSessions = mutableListOf<SessionMeta>()
        val recordedGrantPrompts = mutableListOf<RecordedGrantPrompt>()
        val invokedQuickActions = mutableListOf<Pair<String, Map<String, String>>>()
        var portalRefreshCalls: Int = 0
        var actionResult: QuickActionInvokeResult? = null

        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            val baseHello = base.connectAndHello(wsUrl, token, platformName)
            return baseHello.copy(
                capabilities = (baseHello.capabilities + HUB_PLUGINS_CAPABILITY).distinct(),
                brand = brand,
                viewerRole = viewerRole,
            )
        }

        override suspend fun fetchStatus(): HubStatusResult {
            val baseStatus = base.fetchStatus()
            return baseStatus.copy(
                engines = engines,
                brand = brand,
                viewerRole = viewerRole,
                portals = portalsList,
                quickActions = quickActionsList,
            )
        }

        override suspend fun listWorkspaces(): List<Workspace> = workspaceList

        override suspend fun createSession(
            engineId: String,
            cwd: String,
            workspaces: List<String>?,
            useWorktree: Boolean?,
            worktreeBranch: String?,
            title: String?,
            providerId: String?,
            modelId: String?,
            reasoningEffort: ReasoningEffort?,
            mode: SessionMode?,
        ): SessionMeta {
            val created = SessionMeta(
                id = "sess_levi_${createdSessions.size + 1}",
                engineId = engineId,
                cwd = cwd,
                workspaces = workspaces,
                title = title ?: "Levi",
                state = SessionState.IDLE,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                lastSeq = 0,
                providerId = providerId,
                model = modelId,
                reasoningEffort = reasoningEffort,
                mode = mode,
            )
            createdSessions.add(created)
            base.sessions.add(created)
            return created
        }

        override suspend fun sendPromptWithGrants(
            sessionId: String,
            text: String,
            images: List<PromptImageAttachment>?,
            files: List<PromptFileAttachment>?,
            providerId: String?,
            modelId: String?,
            reasoningEffort: ReasoningEffort?,
            mode: SessionMode?,
            engineId: String?,
            grants: List<String>?,
            grantSelections: Map<String, List<String>>?,
        ): String {
            recordedGrantPrompts.add(
                RecordedGrantPrompt(
                    sessionId = sessionId,
                    text = text,
                    grants = grants,
                    grantSelections = grantSelections,
                ),
            )
            return "turn_levi_${recordedGrantPrompts.size}"
        }

        override suspend fun listPortals(refreshHealth: Boolean): List<PortalItem> {
            portalRefreshCalls++
            if (refreshHealth) {
                portalsList = portalsList.map { it.copy(health = PortalHealthState.ONLINE) }
            }
            return portalsList
        }

        override suspend fun invokeQuickAction(
            actionId: String,
            values: Map<String, String>,
            timeoutMs: Long,
        ): QuickActionInvokeResult {
            invokedQuickActions.add(actionId to values)
            return actionResult ?: QuickActionInvokeResult(
                ok = true,
                message = "已私密记入思考流：${values["content"].orEmpty()}",
            )
        }
    }

    private fun buildLeviEngine(includeOwnerOnlyGrants: Boolean = true): EngineInfo {
        val grants = buildList {
            add(
                GrantSpec(
                    id = "sandbox",
                    label = "Docker 沙盒",
                    defaultEnabled = true,
                ),
            )
            add(
                GrantSpec(
                    id = "thoughts",
                    label = "私密思考",
                    defaultEnabled = false,
                ),
            )
            if (includeOwnerOnlyGrants) {
                add(
                    GrantSpec(
                        id = "gmail_readonly",
                        label = "Gmail 只读",
                        defaultEnabled = false,
                        ownerOnly = true,
                    ),
                )
                add(
                    GrantSpec(
                        id = "notes",
                        label = "引用笔记",
                        description = "显式勾选本轮允许注入的个人笔记（最多 5 篇）",
                        defaultEnabled = false,
                        ownerOnly = true,
                        maxSelections = 5,
                        options = listOf(
                            GrantOption(id = "goals-2026", label = "2026 年度目标"),
                            GrantOption(id = "travel-xinjiang", label = "新疆自驾路线"),
                        ),
                    ),
                )
            }
        }
        return EngineInfo(
            id = "levi",
            displayName = "Levi",
            kind = EngineKind.EMBEDDED,
            status = EngineStatus(installed = true, ready = true),
            capabilities = EngineCapabilities(
                permissions = true,
                images = true,
                modelSwitch = true,
                modes = false,
                history = true,
                cancel = true,
                requiresWorkspace = false,
            ),
            models = listOf(EngineModelSpec(id = "gpt-5.4-mini", name = "GPT-5.4 Mini")),
            defaultModel = "gpt-5.4-mini",
            grantSpecs = grants,
            isPlugin = true,
        )
    }

    @Test
    fun `standard coding Hub without plugins keeps full workspace chrome and zero plugin clutter`() =
        runComposeUiTest {
            JvmPlatformTestHooks.simulateDesktopLayout = true
            val transport = FakeHubTransport()

            lateinit var store: ConsoleStore
            setContent {
                val scope: CoroutineScope = rememberCoroutineScope()
                val created = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 1280.dp, height = 800.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            assertTrue(store.state.value.selectedEngineRequiresWorkspace)
            assertFalse(store.state.value.isFamilyMemberRole)
            onNodeWithTag("composer_workspace_chip").assertExists()
            onNodeWithTag("composer_mention_btn").assertExists()
            onNodeWithTag("topbar_btn_terminal").assertExists()
            onNodeWithTag("drawer_btn_usage").assertExists()
            onNodeWithTag("drawer_btn_automations").assertExists()
            onNodeWithTag("composer_turn_grant_bar").assertDoesNotExist()
            onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()
        }

    private val ownerPortals = listOf(
        PortalItem(
            id = "monee",
            title = "Monee",
            subtitle = "家庭记账",
            url = "https://monee.test.letra.xin",
            channel = PortalChannel.CUSTOMTAB,
            health = PortalHealthState.UNKNOWN,
        ),
        PortalItem(
            id = "cpa-admin",
            title = "CLI Proxy 管理台",
            subtitle = "Tailnet 运维面板",
            url = "https://mac-mini.tail5462c0.ts.net:8446/management.html",
            channel = PortalChannel.TAILNET,
            requireBiometric = true,
            health = PortalHealthState.ONLINE,
        ),
    )

    @Test
    fun `Levi home closes when a portal opens and stays available for retries`() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.inAppPortalBrowserSupported = true
        JvmPlatformTestHooks.tsnetAvailable = true
        JvmPlatformTestHooks.tsnetEnabled = true
        JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(available = true, backendState = "Starting")
        val health = PortalItem(
            id = "health-dashboard", title = "身体健康",
            url = "https://host.example.ts.net:8451/body-dashboard.html", channel = PortalChannel.TAILNET,
        )
        // A catalog of six or more applications enables home search.
        val extras = List(3) { health.copy(id = "extra-$it", title = "App $it") }
        val transport = LeviPluginFakeTransport(
            engines = listOf(buildLeviEngine()), portalsList = ownerPortals + health + extras,
        )
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
            Box(Modifier.size(420.dp, 860.dp)) { ConsoleApp(externalStore = store) }
        }
        waitForIdle()
        onNodeWithTag("topbar_btn_menu").performClick()
        onNodeWithTag("plugin_home_button").performClick()
        onNodeWithTag("home_portal_health-dashboard").performClick()
        waitForIdle()
        onNodeWithTag("plugin_home").assertIsDisplayed()
        assertTrue(JvmPlatformTestHooks.openedInAppPortals.isEmpty())
        assertTrue(store.state.value.promptNoticeText.orEmpty().contains("正在连接"))
        assertTrue(store.state.value.pluginPanel.recent.isEmpty())

        JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(available = true, backendState = "Running")
        onNodeWithTag("home_portal_health-dashboard").performClick()
        waitForIdle()
        assertEquals(health.url, JvmPlatformTestHooks.openedInAppPortals.single().url)
        assertEquals(listOf(health.id), store.state.value.pluginPanel.recent)
        onNodeWithTag("plugin_home").assertDoesNotExist()

        runOnIdle { store.showPluginHome(true) }
        onNodeWithTag("home_search").performTextInput("身体")
        onNodeWithText("最近打开").assertIsDisplayed()
        onNodeWithTag("home_portal_health-dashboard").performClick()
        waitForIdle()
        assertEquals(2, JvmPlatformTestHooks.openedInAppPortals.size)
        onNodeWithTag("plugin_home").assertDoesNotExist()

        runOnIdle { store.showPluginHome(true) }
        JvmPlatformTestHooks.nextBiometricResult = false
        onNodeWithTag("home_portal_cpa-admin").performClick()
        onNodeWithTag("plugin_home").assertIsDisplayed()
        onNodeWithTag("pin_monee").performClick()
        onNodeWithTag("home_portal_monee").performClick()
        waitForIdle()
        assertEquals(ownerPortals.first().url, JvmPlatformTestHooks.openedUrls.single())
        assertEquals(setOf("monee"), store.state.value.pluginPanel.pinned)
        onNodeWithTag("plugin_home").assertDoesNotExist()
    }

    @Test
    fun `embedded portal never falls back to the external browser`() = runComposeUiTest {
        val item = ownerPortals.first().copy(
            url = "https://ledger.example/?portal=lework",
            channel = PortalChannel.TAILNET,
            embeddedOnly = true,
        )
        val transport = LeviPluginFakeTransport(engines = listOf(buildLeviEngine()), portalsList = listOf(item))
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
            ConsoleApp(externalStore = store)
        }
        waitForIdle()
        JvmPlatformTestHooks.inAppPortalBrowserSupported = false
        store.showPluginHome(true)
        store.openPortalItem(item)
        store.openPortalItem(item.copy(embeddedOnly = false, channel = PortalChannel.CUSTOMTAB))
        assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
        assertTrue(store.state.value.pluginPanel.homeOpen)
        assertTrue(store.state.value.pluginPanel.recent.isEmpty())
        JvmPlatformTestHooks.inAppPortalBrowserSupported = true
        store.openPortalItem(item)
        assertFalse(store.state.value.pluginPanel.homeOpen)
        assertTrue(JvmPlatformTestHooks.openedInAppPortals.single().embeddedOnly)
        assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
    }

    @Test
    fun `mobile drawer consolidates portals, health refresh and biometric gate inside plugin home`() =
        runComposeUiTest {
            JvmPlatformTestHooks.simulateDesktopLayout = false
            val transport = LeviPluginFakeTransport(
                engines = listOf(buildLeviEngine()),
                portalsList = ownerPortals,
            )
            lateinit var store: ConsoleStore
            setContent {
                val scope = rememberCoroutineScope()
                store = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                Box(modifier = Modifier.size(width = 420.dp, height = 860.dp)) {
                    ConsoleApp(externalStore = store)
                }
            }
            waitForIdle()
            onNodeWithTag("topbar_btn_menu").performClick()
            waitForIdle()
            onNodeWithTag("plugin_home_button").assertIsDisplayed()
            onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_header").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_item_monee").assertDoesNotExist()

            onNodeWithTag("plugin_home_button").performClick()
            waitForIdle()
            onNodeWithTag("plugin_home").assertIsDisplayed()
            onNodeWithTag("plugin_home_refresh").performClick()
            waitForIdle()
            assertEquals(1, transport.portalRefreshCalls)
            onNodeWithTag("home_portal_monee").performClick()
            waitForIdle()
            assertEquals(listOf("https://monee.test.letra.xin"), JvmPlatformTestHooks.openedUrls.toList())
            onNodeWithTag("plugin_home").assertDoesNotExist()

            JvmPlatformTestHooks.nextBiometricResult = false
            onNodeWithTag("topbar_btn_menu").performClick()
            waitForIdle()
            onNodeWithTag("plugin_home_button").performClick()
            waitForIdle()
            onNodeWithTag("home_portal_cpa-admin").performClick()
            waitForIdle()
            assertEquals(1, JvmPlatformTestHooks.biometricAuthRequests.size)
            assertEquals(listOf("https://monee.test.letra.xin"), JvmPlatformTestHooks.openedUrls.toList())
            assertTrue(store.state.value.promptNoticeText.orEmpty().contains("未通过身份验证"))
            onNodeWithTag("plugin_home").assertIsDisplayed()

            JvmPlatformTestHooks.nextBiometricResult = true
            onNodeWithTag("home_portal_cpa-admin").performClick()
            waitForIdle()
            assertEquals(
                listOf(
                    "https://monee.test.letra.xin",
                    "https://mac-mini.tail5462c0.ts.net:8446/management.html",
                ),
                JvmPlatformTestHooks.openedUrls.toList(),
            )
            onNodeWithTag("plugin_home").assertDoesNotExist()
        }

    @Test
    fun `desktop owner keeps workspace-free Levi, TurnGrant picker and QuickAction without portals`() =
        runComposeUiTest {
            JvmPlatformTestHooks.simulateDesktopLayout = true
            val transport = LeviPluginFakeTransport(
                brand = HubBrand(title = "Levi"),
                viewerRole = ViewerRole.OWNER,
                engines = listOf(buildLeviEngine(includeOwnerOnlyGrants = true)),
                workspaceList = emptyList(),
                portalsList = ownerPortals,
                quickActionsList = listOf(
                    QuickActionSpec(
                        id = "levi.thoughts.capture",
                        title = "随手记",
                        description = "以私密草稿记入思考流",
                        submitLabel = "记下",
                        fields = listOf(
                            QuickActionField(
                                id = "content",
                                label = "想法内容",
                                kind = QuickActionFieldKind.TEXTAREA,
                                placeholder = "写下此刻的灵感…",
                                required = true,
                            ),
                        ),
                    ),
                ),
            )

            lateinit var store: ConsoleStore
            setContent {
                val scope: CoroutineScope = rememberCoroutineScope()
                val created = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 1280.dp, height = 800.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            // 1. Clean `Levi` inner brand (and user customName still takes precedence if set)
            assertEquals("Levi", store.state.value.activeHostDisplayName)
            assertFalse(store.state.value.selectedEngineRequiresWorkspace)

            // 2. Workspace-free folding: no workspace folder chip, no @file button, no host terminal/inspector buttons
            onNodeWithTag("composer_workspace_chip").assertDoesNotExist()
            onNodeWithTag("composer_mention_btn").assertDoesNotExist()
            onNodeWithTag("topbar_btn_terminal").assertDoesNotExist()
            // Owner still has Usage & Automations access on their home Hub
            onNodeWithTag("drawer_btn_usage").assertExists()

            // 3. TurnGrant bar: toggle `gmail_readonly` on, pick `goals-2026` in `notes`, and send workspace-free prompt
            onNodeWithTag("composer_turn_grant_bar").assertIsDisplayed()
            onNodeWithTag("turn_grant_chip_gmail_readonly").performClick()
            waitForIdle()

            onNodeWithTag("turn_grant_chip_notes").performClick()
            waitForIdle()
            onNodeWithTag("grant_options_dialog_notes").assertIsDisplayed()
            onNodeWithTag("grant_option_notes_goals-2026").performClick()
            onNodeWithTag("grant_options_confirm_btn").performClick()
            waitForIdle()

            runOnIdle {
                store.sendPrompt("帮我结合年度目标整理下周计划")
            }
            waitForIdle()

            assertEquals(1, transport.createdSessions.size)
            assertEquals("", transport.createdSessions.single().cwd)
            assertEquals(emptyList(), transport.createdSessions.single().workspaces)
            assertEquals(1, transport.recordedGrantPrompts.size)
            val sent = transport.recordedGrantPrompts.single()
            assertEquals(listOf("sandbox", "gmail_readonly", "notes"), sent.grants)
            assertEquals(mapOf("notes" to listOf("goals-2026")), sent.grantSelections)

            assertTrue(store.state.value.enabledTurnGrantsByDraft.isEmpty())
            assertTrue(store.state.value.turnGrantSelectionsByDraft.isEmpty())
            runOnIdle {
                store.toggleTurnGrant("gmail_readonly")
                store.sendPrompt("测试本轮授权")
            }
            waitForIdle()
            assertTrue("gmail_readonly" in transport.recordedGrantPrompts.last().grants.orEmpty())
            assertFalse("gmail_readonly" in store.state.value.effectiveEnabledTurnGrants)
            runOnIdle { store.sendPrompt("下一条消息") }
            waitForIdle()
            assertFalse("gmail_readonly" in transport.recordedGrantPrompts.last().grants.orEmpty())

            // 4. Desktop sidebar consolidates portals & quick actions inside PluginHome (no duplicate footer block).
            assertEquals(ownerPortals, store.state.value.portals)
            onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_header").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_refresh_btn").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_item_monee").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_item_cpa-admin").assertDoesNotExist()
            onNodeWithTag("sidebar_quick_action_levi.thoughts.capture").assertDoesNotExist()
            runOnIdle { store.setDrawerSearchQuery("Monee") }
            waitForIdle()
            onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()
            runOnIdle { store.setDrawerSearchQuery("") }
            waitForIdle()

            // 5. QuickAction (`随手记`) via unified PluginHome: opens modal, submits form, and displays notice
            onNodeWithTag("plugin_home_button").performClick()
            waitForIdle()
            onNodeWithTag("plugin_home").assertIsDisplayed()
            onNodeWithTag("home_action_levi.thoughts.capture").performClick()
            waitForIdle()
            onNodeWithTag("quick_action_modal_levi.thoughts.capture").assertIsDisplayed()
            onNodeWithTag("quick_action_input_content").performTextInput("周六带布布和年年洗澡")
            onNodeWithTag("quick_action_submit_btn").performClick()
            waitForIdle()

            assertEquals(1, transport.invokedQuickActions.size)
            assertEquals(
                "levi.thoughts.capture" to mapOf("content" to "周六带布布和年年洗澡"),
                transport.invokedQuickActions.single(),
            )
            onNodeWithTag("quick_action_modal_levi.thoughts.capture").assertDoesNotExist()
            assertTrue(store.state.value.promptNoticeText.orEmpty().contains("周六带布布和年年洗澡"))
            onNodeWithTag("plugin_home_close").performClick()
            waitForIdle()

            // Explicit home entry, scoped portal resolution and a reversible trip back to the draft.
            runOnIdle {
                store.updateSessionDraft("尚未发送")
                transport.actionResult = QuickActionInvokeResult(
                    ok = true, message = "已记录", portalId = "cpa-admin", portalPath = "/t/abc123",
                )
            }
            onNodeWithTag("plugin_home_button").performClick()
            waitForIdle()
            onNodeWithTag("plugin_home").assertIsDisplayed()
            onNodeWithTag("pin_monee").performClick()
            waitForIdle()
            assertEquals(setOf("monee"), store.state.value.pluginPanel.pinned)
            onNodeWithTag("home_action_levi.thoughts.capture").performClick()
            onNodeWithTag("quick_action_input_content").performTextInput("一条私密内容")
            onNodeWithTag("quick_action_submit_btn").performClick()
            waitForIdle()
            onNodeWithTag("action_receipt").assertIsDisplayed()
            assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
            JvmPlatformTestHooks.nextBiometricResult = false
            onNodeWithTag("receipt_open").performClick()
            waitForIdle()
            assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
            JvmPlatformTestHooks.nextBiometricResult = true
            onNodeWithTag("receipt_open").performClick()
            waitForIdle()
            assertEquals("https://mac-mini.tail5462c0.ts.net:8446/t/abc123", JvmPlatformTestHooks.openedUrls.single())
            assertFalse(store.state.value.pluginPanel.homeOpen)
            onNodeWithTag("receipt_to_draft").performClick()
            waitForIdle()
            assertEquals("尚未发送\n【随手记】已记录", store.state.value.activeDraftText)
            assertFalse(store.state.value.pluginPanel.homeOpen)
            assertEquals(3, transport.recordedGrantPrompts.size)

            // Custom host rename still overrides brand title if user explicitly renames the host
            val hubId = store.state.value.hub!!.id
            runOnIdle {
                JvmPlatformTestHooks.pairedHosts = listOf(
                    PairedHost(hubId = hubId, name = "Mac-mini", customName = "Home Mac Mini"),
                )
                store.renamePairedHost(hubId, "Home Mac Mini")
            }
            waitForIdle()
            assertEquals("Home Mac Mini", store.state.value.activeHostDisplayName)
        }

    @Test
    fun `desktop family member has quick actions without portals, developer chrome or owner-only grants`() =
        runComposeUiTest {
            JvmPlatformTestHooks.simulateDesktopLayout = true
            val transport = LeviPluginFakeTransport(
                brand = HubBrand(title = "Levi"),
                viewerRole = ViewerRole.FAMILY_MEMBER,
                engines = listOf(buildLeviEngine(includeOwnerOnlyGrants = true)),
                workspaceList = emptyList(),
                portalsList = listOf(
                    PortalItem(
                        id = "monee",
                        title = "Monee",
                        url = "https://monee.test.letra.xin",
                        channel = PortalChannel.CUSTOMTAB,
                    ),
                ),
                quickActionsList = listOf(
                    QuickActionSpec(
                        id = "levi.thoughts.capture",
                        title = "随手记",
                        submitLabel = "记下",
                        fields = listOf(
                            QuickActionField(
                                id = "content",
                                label = "想法内容",
                                kind = QuickActionFieldKind.TEXTAREA,
                                required = true,
                            ),
                        ),
                    ),
                ),
            )

            lateinit var store: ConsoleStore
            setContent {
                val scope: CoroutineScope = rememberCoroutineScope()
                val created = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 1280.dp, height = 800.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            assertEquals("Levi", store.state.value.activeHostDisplayName)
            assertTrue(store.state.value.isFamilyMemberRole)
            // Owner-only grants are filtered out even if present in EngineInfo
            assertEquals(listOf("sandbox", "thoughts"), store.state.value.activeGrantSpecs.map { it.id })
            onNodeWithTag("turn_grant_chip_sandbox").assertExists()
            onNodeWithTag("turn_grant_chip_gmail_readonly").assertDoesNotExist()
            onNodeWithTag("turn_grant_chip_notes").assertDoesNotExist()

            // Developer chrome (Usage, Automations, Workspace chip, Terminal, Inspector) is completely hidden
            onNodeWithTag("drawer_btn_usage").assertDoesNotExist()
            onNodeWithTag("drawer_btn_automations").assertDoesNotExist()
            onNodeWithTag("composer_workspace_chip").assertDoesNotExist()
            onNodeWithTag("topbar_btn_terminal").assertDoesNotExist()
            onNodeWithTag("topbar_btn_inspector").assertDoesNotExist()

            onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_header").assertDoesNotExist()
            onNodeWithTag("sidebar_portal_item_monee").assertDoesNotExist()
            onNodeWithTag("sidebar_quick_action_levi.thoughts.capture").assertDoesNotExist()
            onNodeWithTag("plugin_home_button").assertIsDisplayed()
            onNodeWithTag("plugin_home_button").performClick()
            waitForIdle()
            onNodeWithTag("home_action_levi.thoughts.capture").assertIsDisplayed()
            onNodeWithTag("home_portal_monee").assertIsDisplayed()
        }
}
