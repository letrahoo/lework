package dev.lework

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import dev.lework.platform.JvmPlatformTestHooks as hooks
import dev.lework.platform.MobileTsnetStatus
import dev.lework.protocol.OAuthPollResponse
import dev.lework.protocol.OAuthUser
import dev.lework.security.HubTrust
import dev.lework.store.*
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MobileAccountSettingsTest {
    private val fingerprint = "c".repeat(64)
    private val host = FakeHubTransport()
    private var valid = true
    private var offline = false
    private var polls = 0
    private var status = "ok"
    private val transport = object : HubTransport by host {
        override suspend fun startOAuthDeviceFlow(baseUrl: String) =
            host.startOAuthDeviceFlow(baseUrl).copy(interval = 2)

        override suspend fun pollOAuthDeviceFlow(baseUrl: String, sid: String): OAuthPollResponse {
            polls++
            return OAuthPollResponse(status, OAuthUser(name = "小林"), "lework_oa.test-office")
        }

        override suspend fun checkOAuthSession(baseUrl: String, hubId: String, fingerprint: String, token: String): Boolean {
            assertEquals(host.hubInfo.id, hubId)
            assertEquals("lework_oa.test-office", token)
            check(!offline)
            return valid
        }
    }

    @BeforeTest
    fun setup() {
        hooks.reset()
        hooks.tsnetAvailable = true
        hooks.tsnetEnabled = true
        hooks.tsnetStatus = MobileTsnetStatus(available = true, backendState = "Running", loginName = "demo@example.com")
        hooks.savedToken = "lework_dt.test-device"
        hooks.savedUserName = "Demo"
        HubTrust.resetForTests(setOf(fingerprint))
        HubTrust.recordObserved("127.0.0.1", 64450, fingerprint)
    }

    @AfterTest
    fun reset() {
        hooks.reset()
        HubTrust.resetForTests()
    }

    @Test
    fun settingsCanSignInAndSignOutOfFeishuWithoutDisconnectingTailscale() = runDesktopComposeUiTest(width = 390, height = 844) {
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            ConsoleApp(externalStore = store)
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle { store.updateSessionDraft("未发送") }
        val disconnects = host.disconnectCallCount
        onNodeWithTag("topbar_btn_menu").performClick()
        onNodeWithTag("drawer_btn_settings").performClick()
        onNodeWithText("已登录 · demo@example.com").assertIsDisplayed()
        assertTrue(hooks.openedUrls.isEmpty())
        onNodeWithTag("settings_login_oauth").assertIsDisplayed().performClick()
        onNodeWithTag("settings_oauth_browser").assertExists()
        mainClock.advanceTimeBy(2_200L)
        onNodeWithText("已登录 · 小林").assertIsDisplayed()
        onNodeWithText("已登录 · demo@example.com").assertIsDisplayed()
        System.getenv("LEWORK_CAPTURE_DIR")?.let { dir ->
            val image = Image.makeFromBitmap(captureToImage().asSkiaBitmap())
            File(dir, "mobile-accounts.png").writeBytes(requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes)
        }
        onNodeWithTag("mobile_settings_close_btn").performClick()
        onNodeWithTag("drawer_btn_settings").performClick()
        onNodeWithText("已登录 · 小林").assertIsDisplayed()
        onNodeWithTag("settings_logout_oauth").performClick()
        assertTrue(hooks.mobileOAuthSessions.isNotEmpty())
        onNodeWithTag("settings_confirm_logout").performClick()
        onNodeWithTag("settings_login_oauth").assertIsDisplayed()
        onNodeWithText("已登录 · demo@example.com").assertIsDisplayed()
        runOnIdle {
            assertTrue(hooks.mobileOAuthSessions.isEmpty())
            assertTrue(hooks.tsnetEnabled)
            assertEquals("lework_dt.test-device", hooks.savedToken)
            assertEquals(hooks.savedToken, hooks.hostTokens[host.hubInfo.id])
            assertEquals("未发送", store.state.value.activeDraftText)
            assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
            assertEquals(disconnects, host.disconnectCallCount)
            assertEquals(1, polls)
        }
    }

    @Test
    fun restartChecksTheStoredSessionAndOnlyRejectionClearsIt() = runTest {
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        val target = assertNotNull(store.state.value.accountHost)
        val accounts = store.mobileAccounts
        accounts.signIn(target, assertNotNull(accounts.inspect(target))) {}
        val restarted = ConsoleStore(backgroundScope, transport)
        restarted.bootstrapOrConnect()
        runCurrent()
        val restored = restarted.mobileAccounts
        assertEquals("小林", restored.inspect(target)?.name)
        offline = true
        assertFailsWith<IllegalStateException> { restored.inspect(target) }
        assertTrue(hooks.mobileOAuthSessions.isNotEmpty())
        offline = false
        valid = false
        assertNull(restored.inspect(target)?.name)
        assertTrue(hooks.mobileOAuthSessions.isEmpty())
        assertEquals("lework_dt.test-device", hooks.hostTokens[target.id])
    }

    @Test
    fun changingHostOrCertificatePreventsLateAuthorization() = runTest {
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        val target = assertNotNull(store.state.value.accountHost)
        val accounts = store.mobileAccounts
        val provider = assertNotNull(accounts.inspect(target))
        HubTrust.recordObserved("127.0.0.1", 64450, "d".repeat(64))
        assertFailsWith<IllegalStateException> { accounts.signIn(target, provider) {} }
        assertTrue(hooks.openedUrls.isEmpty())
        HubTrust.recordObserved("127.0.0.1", 64450, fingerprint)
        val result = async {
            assertFailsWith<IllegalStateException> { accounts.signIn(target, provider) {} }
        }
        runCurrent()
        store.preparePairAnotherHost()
        result.await()
        assertEquals(0, polls)
        assertTrue(hooks.mobileOAuthSessions.isEmpty())
    }

    @Test
    fun tailscaleLoginDoesNotSearchOrReplaceExistingOAuthConnection() = runTest {
        hooks.savedToken = "lework_oa.test-office"
        hooks.savedUserName = "小林"
        hooks.tsnetEnabled = false
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        val target = assertNotNull(store.state.value.accountHost)
        val accounts = store.mobileAccounts
        assertTrue(assertNotNull(accounts.inspect(target)).usedForConnection)
        accounts.signInTailscale()
        assertEquals("小林", accounts.inspect(target)?.name)
        assertEquals("demo@example.com", store.state.value.tsnetStatus.loginName)
        assertEquals("lework_oa.test-office", hooks.hostTokens[target.id])
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
        assertTrue(hooks.tsnetEnabled)
    }

    @Test
    fun cancelStopsPollingAndTailscaleLogoutPreservesTheIndependentAccount() = runTest {
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        val target = assertNotNull(store.state.value.accountHost)
        val accounts = store.mobileAccounts
        val account = assertNotNull(accounts.inspect(target))
        val login = async { accounts.signIn(target, account) {} }
        runCurrent()
        login.cancel()
        login.join()
        assertEquals(0, polls)
        assertTrue(hooks.mobileOAuthSessions.isEmpty())
        accounts.signIn(target, account) {}
        store.logoutMobileTsnetAccount()
        runCurrent()
        assertFalse(hooks.tsnetEnabled)
        assertEquals("小林", accounts.inspect(target)?.name)
        store.resetCredentialsAndReconnect()
        runCurrent()
        assertTrue(hooks.mobileOAuthSessions.isEmpty())
    }

    @Test
    fun deniedLoginDoesNotCreateASessionAndForgettingAHostClearsIt() = runTest {
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        val target = assertNotNull(store.state.value.accountHost)
        val accounts = store.mobileAccounts
        val provider = assertNotNull(accounts.inspect(target))
        status = "forbidden"
        assertNull(accounts.signIn(target, provider) {}.name)
        assertTrue(hooks.mobileOAuthSessions.isEmpty())
        status = "ok"
        accounts.signIn(target, provider) {}
        assertTrue(hooks.mobileOAuthSessions.isNotEmpty())
        store.removePairedHost(target.id)
        assertTrue(hooks.mobileOAuthSessions.isEmpty())
    }
}
