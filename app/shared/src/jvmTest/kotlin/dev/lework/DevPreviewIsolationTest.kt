package dev.lework

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.lework.platform.JvmDesktopRuntime
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.store.ConsoleStore
import dev.lework.ui.ConsoleApp
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DevPreviewIsolationTest {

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
    fun `resolveDevPreviewMode parses env and system property flags`() {
        assertTrue(JvmDesktopRuntime.resolveDevPreviewMode(envDesktopDev = "1", envMode = null, propDesktopDev = null))
        assertTrue(JvmDesktopRuntime.resolveDevPreviewMode(envDesktopDev = "true", envMode = null, propDesktopDev = null))
        assertTrue(JvmDesktopRuntime.resolveDevPreviewMode(envDesktopDev = null, envMode = "dev", propDesktopDev = null))
        assertTrue(JvmDesktopRuntime.resolveDevPreviewMode(envDesktopDev = null, envMode = "beta", propDesktopDev = null))
        assertTrue(JvmDesktopRuntime.resolveDevPreviewMode(envDesktopDev = null, envMode = null, propDesktopDev = "true"))
        assertFalse(JvmDesktopRuntime.resolveDevPreviewMode(envDesktopDev = "0", envMode = "dev", propDesktopDev = "true"))
        assertFalse(JvmDesktopRuntime.resolveDevPreviewMode(envDesktopDev = null, envMode = "prod", propDesktopDev = null))
    }

    @Test
    fun `buildCandidateUrls in dev preview mode blocks production port 64450 bonjour tsnet and relays`() {
        val prodHost = PairedHost(
            hubId = "hub_prod",
            name = "Prod Mac",
            endpoints = listOf("https://127.0.0.1:64450", "https://192.168.1.10:64450"),
        )
        val devHost = PairedHost(
            hubId = "hub_dev",
            name = "Local Mac [DEV]",
            endpoints = listOf("https://127.0.0.1:64451", "https://127.0.0.1:64450", "https://100.64.0.2:64450"),
        )

        val candidates = JvmDesktopRuntime.buildCandidateUrls(
            activeHostId = "hub_prod",
            pairedHosts = listOf(prodHost, devHost),
            localHubId = "hub_dev",
            localLoopbackUrl = "https://127.0.0.1:64451",
            tunnelUrls = listOf("https://127.0.0.1:55111"),
            combinedDiscoveredUrls = listOf("https://192.168.1.99:64450", "https://127.0.0.1:55222"),
            lastGoodUrl = "https://127.0.0.1:64450",
            savedRelayUrls = listOf("https://relay.example.com"),
            isDevPreview = true,
            devHubFallbackUrl = "https://127.0.0.1:64451",
        )

        assertEquals(listOf("https://127.0.0.1:64451"), candidates)
        assertTrue(candidates.none { it.contains(":64450") })
        assertTrue(candidates.none { it.contains("relay.example.com") })
        assertTrue(candidates.none { it.contains("192.168.1.99") })
    }

    @Test
    fun `buildCandidateUrls in production mode retains normal discovery and fallback`() {
        val candidates = JvmDesktopRuntime.buildCandidateUrls(
            activeHostId = null,
            pairedHosts = emptyList(),
            localHubId = null,
            localLoopbackUrl = null,
            tunnelUrls = emptyList(),
            combinedDiscoveredUrls = listOf("https://192.168.1.50:64450"),
            lastGoodUrl = null,
            savedRelayUrls = emptyList(),
            isDevPreview = false,
        )

        assertEquals(listOf("https://192.168.1.50:64450", "https://127.0.0.1:64450"), candidates)
    }

    @Test
    fun `desktop workspace header shows DEV badge only in dev preview mode`() = runDesktopComposeUiTest(
        width = 1280,
        height = 800,
    ) {
        JvmPlatformTestHooks.devPreviewMode = true
        setContent {
            val scope = rememberCoroutineScope()
            val transport = remember { FakeHubTransport() }
            val store = remember { ConsoleStore(scope, transport) }
            ConsoleApp(externalStore = store, autoBootstrap = true)
        }
        waitForIdle()
        onNodeWithTag("desktop_dev_mode_badge").assertIsDisplayed()
    }

    @Test
    fun `desktop workspace header hides DEV badge in production mode`() = runDesktopComposeUiTest(
        width = 1280,
        height = 800,
    ) {
        JvmPlatformTestHooks.devPreviewMode = false
        setContent {
            val scope = rememberCoroutineScope()
            val transport = remember { FakeHubTransport() }
            val store = remember { ConsoleStore(scope, transport) }
            ConsoleApp(externalStore = store, autoBootstrap = true)
        }
        waitForIdle()
        onAllNodesWithTag("desktop_dev_mode_badge").assertCountEquals(0)
    }
}
