package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.ArtifactSource
import dev.lework.protocol.BROWSER_CAPABILITY
import dev.lework.protocol.BrowserCustomProviderInput
import dev.lework.protocol.BrowserCustomProviderKind
import dev.lework.protocol.BrowserProviderInfo
import dev.lework.protocol.BrowserProviderKind
import dev.lework.protocol.BrowserStateResult
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.IncomingRpcFrame
import dev.lework.protocol.PlatformType
import dev.lework.protocol.ProtocolJson
import dev.lework.protocol.decodeIncomingRpcFrame
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.ConnectionStatus
import dev.lework.ui.BrowserSettingsSection
import dev.lework.ui.EverforestColorScheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class BrowserCapabilityUiTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun `decodeIncomingRpcFrame parses browser updated notification and browser capture artifact source`() {
        val raw = """
            {
              "jsonrpc": "2.0",
              "method": "browser.updated",
              "params": {
                "enabled": true,
                "activeProviderId": "ego",
                "mcpEndpointReady": true,
                "providers": [
                  {
                    "id": "ego",
                    "name": "Ego Lite",
                    "kind": "ego",
                    "builtIn": true,
                    "installed": true,
                    "ready": true,
                    "version": "0.5.1",
                    "description": "Isolated Task Spaces"
                  }
                ]
              }
            }
        """.trimIndent()
        val frame = decodeIncomingRpcFrame(raw)
        val updated = assertIs<IncomingRpcFrame.BrowserUpdated>(frame)
        assertTrue(updated.state.enabled)
        assertEquals("ego", updated.state.activeProviderId)
        assertEquals(BrowserProviderKind.EGO, updated.state.providers.single().kind)

        val decodedSource = ProtocolJson.decodeFromString(ArtifactSource.serializer(), "\"browser_capture\"")
        assertEquals(ArtifactSource.BROWSER_CAPTURE, decodedSource)
    }

    @Test
    fun `ConsoleStore hydrates browser state, switches providers, manages custom MCP, and reacts to push updates`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val storeScope = CoroutineScope(SupervisorJob() + dispatcher)
            val fake = FakeHubTransport().apply {
                customCapabilities = listOf("stream", "approvals", BROWSER_CAPABILITY)
                browserState = BrowserStateResult(
                    enabled = true,
                    activeProviderId = "ego",
                    mcpEndpointReady = true,
                    providers = listOf(
                        BrowserProviderInfo(
                            id = "ego",
                            name = "Ego Lite",
                            kind = BrowserProviderKind.EGO,
                            builtIn = true,
                            installed = true,
                            ready = true,
                            version = "0.5.1",
                            description = "独立后台进程",
                        ),
                        BrowserProviderInfo(
                            id = "browser_use",
                            name = "Browser-Use",
                            kind = BrowserProviderKind.BROWSER_USE,
                            builtIn = true,
                            installed = true,
                            ready = true,
                            version = "0.9.3",
                            description = "自主多步浏览",
                        ),
                    ),
                )
            }
            JvmPlatformTestHooks.savedToken = "test-token-12345678"
            JvmPlatformTestHooks.lastGoodUrl = "https://127.0.0.1:64450"
            JvmPlatformTestHooks.pairedHosts = mutableListOf(
                PairedHost(
                    hubId = fake.hubInfo.id,
                    name = fake.hubInfo.name,
                    endpoints = listOf("https://127.0.0.1:64450"),
                ),
            )
            val store = ConsoleStore(scope = storeScope, rpc = fake)
            try {
                store.bootstrapOrConnect()
                runCurrent()

                assertTrue(store.state.value.activeHubSupportsBrowser)
                assertEquals("ego", store.state.value.activeBrowserState?.activeProviderId)
                assertTrue(store.state.value.hasReadyBrowserProvider)

                // Switch to Browser-Use
                store.selectBrowserProvider(enabled = true, providerId = "browser_use")
                runCurrent()
                assertEquals("browser_use", store.state.value.activeBrowserState?.activeProviderId)
                assertEquals(true to "browser_use", fake.selectBrowserCalls.last())

                // Disable browser capability
                store.selectBrowserProvider(enabled = false, providerId = "browser_use")
                runCurrent()
                assertFalse(store.state.value.activeBrowserState?.enabled == true)

                // Upsert a custom MCP provider
                var savedCallbackCalled = false
                store.upsertCustomBrowserProvider(
                    BrowserCustomProviderInput(
                        name = "Playwright MCP",
                        kind = BrowserCustomProviderKind.MCP_STDIO,
                        command = "npx",
                        args = listOf("-y", "@playwright/mcp@latest"),
                    ),
                ) {
                    savedCallbackCalled = true
                }
                runCurrent()
                assertTrue(savedCallbackCalled)
                val custom = store.state.value.activeBrowserState?.providers?.firstOrNull { !it.builtIn }
                assertNotNull(custom)
                assertEquals("Playwright MCP", custom.name)

                // Push notification from Hub updates active state immediately
                fake.emitBrowserUpdate(
                    store.state.value.activeBrowserState!!.copy(
                        enabled = true,
                        activeProviderId = custom.id,
                    ),
                )
                runCurrent()
                assertEquals(custom.id, store.state.value.activeBrowserState?.activeProviderId)

                // Remove custom provider
                store.removeCustomBrowserProvider(custom.id)
                runCurrent()
                assertTrue(store.state.value.activeBrowserState?.providers?.none { it.id == custom.id } == true)
            } finally {
                storeScope.cancel()
                runCurrent()
            }
        }

    @Test
    fun `BrowserSettingsSection renders empty discovery state and allows adding custom MCP provider`() =
        runDesktopComposeUiTest {
            var savedInput: BrowserCustomProviderInput? = null
            val emptyState = ConsoleUiState(
                connectionStatus = ConnectionStatus.CONNECTED,
                hub = HubInfo("h1", "MacBook Pro", HubRole.STANDALONE, PlatformType.DARWIN, "0.10.14"),
                hubCapabilities = setOf(BROWSER_CAPABILITY),
                browserState = BrowserStateResult(
                    enabled = false,
                    mcpEndpointReady = true,
                    providers = listOf(
                        BrowserProviderInfo(
                            id = "ego",
                            name = "Ego Lite",
                            kind = BrowserProviderKind.EGO,
                            builtIn = true,
                            installed = false,
                            ready = false,
                            description = "独立后台 Task Space",
                            installHint = "安装 Ego Lite",
                        ),
                    ),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    BrowserSettingsSection(
                        state = emptyState,
                        onRefresh = {},
                        onSelect = { _, _ -> },
                        onUpsertCustom = { input, onSuccess ->
                            savedInput = input
                            onSuccess()
                        },
                        onRemoveCustom = {},
                        onClearFeedback = {},
                    )
                }
            }

            onNodeWithTag("browser_empty_state").assertIsDisplayed()
            onNodeWithTag("browser_add_custom_btn").performClick()
            onNodeWithTag("browser_custom_dialog").assertIsDisplayed()
            onNodeWithTag("browser_custom_name_input").performTextInput("My Custom MCP")
            onNodeWithTag("browser_custom_command_input").performTextInput("npx")
            onNodeWithTag("browser_custom_args_input").performTextInput("-y @playwright/mcp")
            onNodeWithTag("browser_custom_save_btn").performScrollTo().performClick()

            assertNotNull(savedInput)
            assertEquals("My Custom MCP", savedInput!!.name)
            assertEquals("npx", savedInput!!.command)
            assertEquals(listOf("-y", "@playwright/mcp"), savedInput!!.args)
        }

    @Test
    fun `BrowserSettingsSection lets user toggle browser capability and switch discovered providers`() =
        runDesktopComposeUiTest {
            val selectCalls = mutableListOf<Pair<Boolean, String?>>()
            var removedId: String? = null
            val readyState = ConsoleUiState(
                connectionStatus = ConnectionStatus.CONNECTED,
                hub = HubInfo("h1", "MacBook Pro", HubRole.STANDALONE, PlatformType.DARWIN, "0.10.14"),
                hubCapabilities = setOf(BROWSER_CAPABILITY),
                browserState = BrowserStateResult(
                    enabled = true,
                    activeProviderId = "ego",
                    mcpEndpointReady = true,
                    providers = listOf(
                        BrowserProviderInfo(
                            id = "ego",
                            name = "Ego Lite",
                            kind = BrowserProviderKind.EGO,
                            builtIn = true,
                            installed = true,
                            ready = true,
                            version = "0.5.1",
                            description = "独立后台 Task Space",
                        ),
                        BrowserProviderInfo(
                            id = "browser_use",
                            name = "Browser-Use",
                            kind = BrowserProviderKind.BROWSER_USE,
                            builtIn = true,
                            installed = true,
                            ready = true,
                            version = "0.9.3",
                            description = "自主浏览",
                        ),
                        BrowserProviderInfo(
                            id = "custom_1",
                            name = "Local HTTP Browser",
                            kind = BrowserProviderKind.MCP_HTTP,
                            builtIn = false,
                            installed = true,
                            ready = true,
                            url = "http://127.0.0.1:8931/mcp",
                            description = "自定义 HTTP",
                        ),
                    ),
                ),
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    BrowserSettingsSection(
                        state = readyState,
                        onRefresh = {},
                        onSelect = { en, id -> selectCalls.add(en to id) },
                        onUpsertCustom = { _, _ -> },
                        onRemoveCustom = { removedId = it },
                        onClearFeedback = {},
                    )
                }
            }

            onNodeWithTag("browser_status_badge").assertIsDisplayed()
            onNodeWithTag("browser_provider_browser_use").performClick()
            assertEquals(true to "browser_use", selectCalls.last())

            onNodeWithTag("browser_enable_switch").performClick()
            assertEquals(false to "ego", selectCalls.last())

            // Removing a custom provider requires confirmation dialog
            onNodeWithTag("browser_remove_custom_1").performClick()
            onNodeWithText("移除自定义浏览器工具？").assertIsDisplayed()
            onNodeWithTag("browser_confirm_remove_btn").performClick()
            assertEquals("custom_1", removedId)
        }
}
