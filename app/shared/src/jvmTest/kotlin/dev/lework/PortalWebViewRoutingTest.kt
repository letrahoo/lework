package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetStatus
import dev.lework.platform.PortalProxyRulePayload
import dev.lework.protocol.PortalChannel
import dev.lework.protocol.PortalItem
import dev.lework.store.ConsoleStore
import dev.lework.store.EmbeddedPortalNavigation
import dev.lework.store.buildInAppPortalRequest
import dev.lework.store.buildPortalProxyRules
import dev.lework.store.parseHttpsAuthority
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PortalWebViewRoutingTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun protectedLedgerOnlyPermitsSameOriginLoginTicketsAndOwnProxyRule() {
        val origin = "https://ledger.example"
        val entry = "$origin/?portal=lework"
        val ticket = "x".repeat(43)
        val path = "/auth/begin?ticket=$ticket"
        assertTrue(EmbeddedPortalNavigation.isAuthentication(entry, origin + path))
        for (bad in listOf(
            "$origin.evil$path", "$origin@evil$path", "http://ledger.example$path",
            "$origin:444$path", origin + path + "#x", origin + path + "&next=evil",
            origin + path.dropLast(1), "$origin/auth/result", "mailto:test", entry,
        )) assertFalse(EmbeddedPortalNavigation.isAuthentication(entry, bad))
        val ledger = PortalItem(
            id = "ledger", title = "Ledger", url = entry, channel = PortalChannel.TAILNET,
            embeddedOnly = true, companionHosts = listOf("ignore.example"),
        )
        val sibling = ledger.copy(id = "other", url = "https://other.example", embeddedOnly = false, companionHosts = emptyList())
        val request = assertNotNull(buildInAppPortalRequest(ledger, listOf(sibling)))
        assertTrue(request.embeddedOnly)
        assertEquals(listOf("ledger.example"), request.proxyRules.map { it.host })
        assertEquals(listOf("other.example"), buildPortalProxyRules(sibling, listOf(ledger)).map { it.host })
    }

    @Test
    fun parseHttpsAuthorityRejectsUnsafeInputsAndNormalizesHostPort() {
        val explicitPort = parseHttpsAuthority("https://Mac-Mini.Tail5462c0.ts.net:8449/chat?x=1")
        assertNotNull(explicitPort)
        assertEquals("mac-mini.tail5462c0.ts.net", explicitPort.host)
        assertEquals(8449, explicitPort.port)

        val defaultPort = parseHttpsAuthority("https://lesume.example.internal/")
        assertNotNull(defaultPort)
        assertEquals("lesume.example.internal", defaultPort.host)
        assertEquals(443, defaultPort.port)

        assertNull(parseHttpsAuthority("http://insecure.example.internal"))
        assertNull(parseHttpsAuthority("https://user:pass@evil.example.internal"))
        assertNull(parseHttpsAuthority("https://127.0.0.1:8317/"))
        assertNull(parseHttpsAuthority("https://localhost:3300/"))
        assertNull(parseHttpsAuthority("javascript:alert(1)"))
    }

    @Test
    fun buildPortalProxyRulesIncludesCompanionHostsDialHostAndSiblingTailnetPortals() {
        val lesume = PortalItem(
            id = "lesume",
            title = "Lesume",
            url = "https://lesume.example.internal",
            channel = PortalChannel.TAILNET,
            companionHosts = listOf("auth.example.internal", "127.0.0.1"),
            tailnetDialHost = "100.80.10.35",
        )
        val harness = PortalItem(
            id = "pi-harness",
            title = "Pi Harness",
            url = "https://host.example.ts.net:8449/",
            channel = PortalChannel.TAILNET,
        )
        val cloudApp = PortalItem(
            id = "cloud",
            title = "Cloud",
            url = "https://public.example.com",
            channel = PortalChannel.CUSTOMTAB,
        )

        val rules = buildPortalProxyRules(lesume, listOf(lesume, harness, cloudApp))
        assertEquals(
            listOf(
                PortalProxyRulePayload(host = "lesume.example.internal", port = 443, dialHost = "100.80.10.35"),
                PortalProxyRulePayload(host = "auth.example.internal", port = 443, dialHost = "100.80.10.35"),
                PortalProxyRulePayload(host = "host.example.ts.net", port = 8449, dialHost = null),
            ),
            rules,
        )

        val req = buildInAppPortalRequest(lesume, listOf(lesume, harness, cloudApp))
        assertNotNull(req)
        assertTrue(req.useTailnetProxy)
        assertEquals("lesume", req.portalId)
        assertEquals(3, req.proxyRules.size)
    }

    @Test
    fun mobileTailnetPortalOpensInAppWhenTsnetRunningAndBlocksWhenStarting() = runTest {
        JvmPlatformTestHooks.inAppPortalBrowserSupported = true
        JvmPlatformTestHooks.tsnetAvailable = true
        JvmPlatformTestHooks.tsnetEnabled = true
        JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(
            available = true,
            backendState = "Running",
        )

        val transport = FakeHubTransport()
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope = storeScope, rpc = transport)
            store.searchAndConnectViaTsnet()
            runCurrent()

            val portal = PortalItem(
                id = "thoughts",
                title = "思考流",
                url = "https://host.example.ts.net:8452/",
                channel = PortalChannel.TAILNET,
            )
            store.openPortalItem(portal)
            assertEquals(1, JvmPlatformTestHooks.openedInAppPortals.size)
            assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
            val req = JvmPlatformTestHooks.openedInAppPortals.first()
            assertEquals("https://host.example.ts.net:8452/", req.url)
            assertTrue(req.useTailnetProxy)
            assertEquals(
                listOf(PortalProxyRulePayload(host = "host.example.ts.net", port = 8452, dialHost = null)),
                req.proxyRules,
            )

            // When embedded tsnet is enabled but still Starting, surface clear notice instead of broken external launch.
            JvmPlatformTestHooks.openedInAppPortals.clear()
            JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(available = true, backendState = "Starting")
            val startingStore = ConsoleStore(scope = storeScope, rpc = transport)
            startingStore.searchAndConnectViaTsnet()
            runCurrent()

            startingStore.openPortalItem(portal)
            assertTrue(JvmPlatformTestHooks.openedInAppPortals.isEmpty())
            assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
            assertTrue(startingStore.state.value.promptNoticeText?.contains("正在连接") == true)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun desktopCustomTabAndBiometricGuardsBehaveAsExpected() = runTest {
        // 1. Desktop (inAppPortalBrowserSupported = false) always opens external browser.
        JvmPlatformTestHooks.inAppPortalBrowserSupported = false
        val store = ConsoleStore(scope = backgroundScope, rpc = FakeHubTransport())
        val tailnetPortal = PortalItem(
            id = "sub-bar",
            title = "SubBar",
            url = "https://host.example.ts.net:8448/",
            channel = PortalChannel.TAILNET,
            requireBiometric = true,
        )

        JvmPlatformTestHooks.nextBiometricResult = false
        store.openPortalItem(tailnetPortal)
        assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
        assertTrue(JvmPlatformTestHooks.openedInAppPortals.isEmpty())
        assertTrue(store.state.value.promptNoticeText?.contains("未通过身份验证") == true)

        JvmPlatformTestHooks.nextBiometricResult = true
        store.openPortalItem(tailnetPortal)
        assertEquals(listOf("https://host.example.ts.net:8448/"), JvmPlatformTestHooks.openedUrls)
        assertTrue(JvmPlatformTestHooks.openedInAppPortals.isEmpty())

        // 2. Mobile CUSTOMTAB portal still routes to external browser (e.g. Google OAuth apps).
        JvmPlatformTestHooks.openedUrls.clear()
        JvmPlatformTestHooks.inAppPortalBrowserSupported = true
        val customTabPortal = PortalItem(
            id = "monee",
            title = "Monee",
            url = "https://monee.example.com",
            channel = PortalChannel.CUSTOMTAB,
        )
        store.openPortalItem(customTabPortal)
        assertEquals(listOf("https://monee.example.com"), JvmPlatformTestHooks.openedUrls)
        assertFalse(JvmPlatformTestHooks.openedInAppPortals.isNotEmpty())
    }
}
