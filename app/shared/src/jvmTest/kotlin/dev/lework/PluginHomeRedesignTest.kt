package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.QueryStats
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import dev.lework.ui.Everforest
import dev.lework.ui.portalIcon
import dev.lework.ui.portalIconTint
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PluginHomeRedesignTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private class SamplePluginTransport(
        private val portals: List<PortalItem>,
        private val actions: List<QuickActionSpec> = emptyList(),
        private val sessions: List<SessionMeta> = emptyList(),
        private val base: FakeHubTransport = FakeHubTransport().apply {
            customHubId = "hub_home_ui"
            customHubName = "Home Box"
        },
    ) : HubTransport by base {
        init {
            base.sessions.addAll(sessions)
        }

        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            val res = base.connectAndHello(wsUrl, token, platformName)
            return res.copy(
                capabilities = (res.capabilities + HUB_PLUGINS_CAPABILITY).distinct(),
                brand = HubBrand(title = "Acme"),
                viewerRole = ViewerRole.OWNER,
            )
        }

        override suspend fun fetchStatus(): HubStatusResult = base.fetchStatus().copy(
            engines = listOf(
                EngineInfo(
                    id = "acme-bot",
                    displayName = "Acme",
                    kind = EngineKind.EMBEDDED,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = EngineCapabilities(
                        permissions = false,
                        images = true,
                        modelSwitch = true,
                        modes = false,
                        history = true,
                        cancel = true,
                        requiresWorkspace = false,
                    ),
                    isPlugin = true,
                ),
            ),
            brand = HubBrand(title = "Acme"),
            viewerRole = ViewerRole.OWNER,
            portals = portals,
            quickActions = actions,
        )
    }

    private val richPortals = listOf(
        PortalItem(
            id = "p-ledger",
            title = "家庭账本",
            subtitle = "日常记账与预算",
            url = "https://ledger.example/",
            category = "日常应用",
            icon = "wallet",
            health = PortalHealthState.ONLINE,
        ),
        PortalItem(
            id = "p-health",
            title = "健康看板",
            subtitle = "身体指标与训练趋势",
            url = "https://health.example/",
            category = "日常应用",
            icon = "heart",
            health = PortalHealthState.ONLINE,
        ),
        PortalItem(
            id = "p-ideas",
            title = "想法笔记",
            subtitle = "灵光与问题整理",
            url = "https://ideas.example/",
            category = "日常应用",
            icon = "idea",
            health = PortalHealthState.ONLINE,
        ),
        PortalItem(
            id = "p-photos",
            title = "相册审片",
            subtitle = "按行程筛选照片",
            url = "https://photos.example/",
            category = "日常应用",
            icon = "photo",
            requireBiometric = true,
            health = PortalHealthState.OFFLINE,
        ),
        PortalItem(
            id = "p-quota",
            title = "订阅额度",
            subtitle = "配额与余额监控",
            url = "https://quota.example/",
            category = "效率与模型",
            icon = "chart",
            health = PortalHealthState.ONLINE,
        ),
        PortalItem(
            id = "p-gateway",
            title = "网关管理",
            subtitle = "模型路由与限流",
            url = "https://gateway.example/",
            category = "效率与模型",
            icon = "tune",
            health = PortalHealthState.ONLINE,
        ),
        PortalItem(
            id = "p-router",
            title = "家庭路由",
            subtitle = "代理规则控制台",
            url = "https://router.example/",
            category = "家庭网络",
            icon = "router",
            health = PortalHealthState.ONLINE,
        ),
    )

    private val sampleActions = listOf(
        QuickActionSpec(
            id = "acme.capture",
            title = "随手记",
            description = "快速记录灵感",
            icon = "edit",
            fields = listOf(QuickActionField(id = "text", label = "内容", kind = QuickActionFieldKind.TEXT, required = true)),
        ),
        QuickActionSpec(
            id = "acme.sync",
            title = "数据同步",
            description = "拉取最新统计",
            icon = "sync",
            fields = listOf(QuickActionField(id = "days", label = "天数", kind = QuickActionFieldKind.TEXT)),
        ),
    )

    @Test
    fun portalIconAndTintMapGenericTokensWithSafeFallback() {
        assertEquals(Icons.Rounded.TableChart, portalIcon("wallet"))
        assertEquals(Icons.Rounded.Favorite, portalIcon("heart"))
        assertEquals(Icons.Rounded.Lightbulb, portalIcon("idea"))
        assertEquals(Icons.Rounded.PhotoLibrary, portalIcon("photo"))
        assertEquals(Icons.Rounded.QueryStats, portalIcon("chart"))
        assertEquals(Icons.Rounded.Tune, portalIcon("tune"))
        assertEquals(Icons.Rounded.Hub, portalIcon("router"))
        assertEquals(Icons.Rounded.AccountTree, portalIcon("map"))
        assertEquals(Icons.Rounded.Language, portalIcon("unknown-future-icon"))
        assertEquals(Icons.Rounded.Language, portalIcon(null))

        assertEquals(Everforest.Green, portalIconTint("wallet"))
        assertEquals(Everforest.Red, portalIconTint("heart"))
        assertEquals(Everforest.Aqua, portalIconTint("unknown-future-icon"))
    }

    @Test
    fun desktopPluginHomeUsesTwoColumnGridShowsOfflineBadgeAndSupportsSearchReset() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        val transport = SamplePluginTransport(portals = richPortals, actions = sampleActions)
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            Box(Modifier.size(1280.dp, 820.dp)) {
                ConsoleApp(externalStore = store, autoBootstrap = true)
            }
        }
        waitForIdle()

        // No duplicate bottom plugin block in sidebar.
        onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()
        onNodeWithTag("plugin_home_button").assertIsDisplayed()
        onNodeWithText("7 个服务 · 2 项快捷操作").assertIsDisplayed()

        onNodeWithTag("plugin_home_button").performClick()
        waitForIdle()
        onNodeWithTag("plugin_home").assertIsDisplayed()
        assertTrue(onAllNodesWithTag("plugin_home_grid_2col").fetchSemanticsNodes().isNotEmpty())
        onNodeWithText("7 个服务 · 6 在线 · 1 离线 · 2 项快捷操作").assertIsDisplayed()
        onNodeWithText("离线").assertIsDisplayed()
        onNodeWithText("日常应用").assertIsDisplayed()
        onNodeWithText("效率与模型").assertIsDisplayed()
        onNodeWithText("家庭网络").assertIsDisplayed()

        // Search filters portals and shows an empty state with reset action when nothing matches.
        onNodeWithTag("home_search").performTextInput("不存在的服务xyz")
        waitForIdle()
        onNodeWithText("没有匹配「不存在的服务xyz」的服务").assertIsDisplayed()
        onNodeWithTag("home_search_reset").performClick()
        waitForIdle()
        onNodeWithTag("home_portal_p-ledger").assertIsDisplayed()
    }

    @Test
    fun singleCategoryWithoutExtraSectionsHidesRedundantCategoryHeading() = runDesktopComposeUiTest(
        width = 412,
        height = 860,
    ) {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val soleGroup = richPortals.take(2)
        val transport = SamplePluginTransport(portals = soleGroup, actions = emptyList(), sessions = emptyList())
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            Box(Modifier.size(412.dp, 860.dp)) {
                ConsoleApp(externalStore = store, autoBootstrap = true)
            }
        }
        waitForIdle()

        onNodeWithTag("topbar_btn_menu").performClick()
        waitForIdle()
        onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()
        onNodeWithTag("plugin_home_button").performClick()
        waitForIdle()

        onNodeWithTag("plugin_home").assertIsDisplayed()
        assertTrue(onAllNodesWithTag("plugin_home_grid_2col").fetchSemanticsNodes().isEmpty())
        onNodeWithTag("home_portal_p-ledger").assertIsDisplayed()
        onNodeWithTag("home_portal_p-health").assertIsDisplayed()
        onNodeWithText("日常应用").assertDoesNotExist()
    }
}
